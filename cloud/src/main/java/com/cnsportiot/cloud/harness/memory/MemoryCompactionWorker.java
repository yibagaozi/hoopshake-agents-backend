package com.cnsportiot.cloud.harness.memory;

import com.cnsportiot.cloud.config.AgentProperties;
import com.cnsportiot.cloud.domain.entity.ChatMessage;
import com.cnsportiot.cloud.domain.entity.ConversationSummary;
import com.cnsportiot.cloud.domain.enums.ChatSurface;
import com.cnsportiot.cloud.domain.enums.MessageRole;
import com.cnsportiot.cloud.domain.enums.Role;
import com.cnsportiot.cloud.harness.llm.LlmGateway;
import com.cnsportiot.cloud.harness.llm.Tier;
import com.cnsportiot.cloud.harness.usage.TokenUsageService;
import com.cnsportiot.cloud.harness.usage.UsageSource;
import com.cnsportiot.cloud.repository.ChatMessageRepository;
import com.cnsportiot.cloud.repository.ConversationSummaryRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * 会话摘要压缩:把滑出窗口的较早消息与旧摘要合并成新摘要。
 *
 * <p>在独立线程池里执行,同一会话同一时刻只跑一个压缩。任何失败都只记日志:
 * 摘要没更新,下次提问会再次触发,对话本身不受影响。
 * 压缩消耗的 token 以 {@link UsageSource#MEMORY_SUMMARY} 记账,留档但不计入周配额。
 */
@Slf4j
@Component
public class MemoryCompactionWorker {

    private static final String SYSTEM_PROMPT = """
            你负责为一段对话维护滚动摘要。给你已有摘要和其后新增的对话原文,输出一份合并后的新摘要。
            要求:
            1. 保留对后续回答有用的事实:用户的身份背景、目标、提到的伤病或身体情况、已经给过的建议与结论、尚未解决的问题。
            2. 保留具体数值、日期、学生姓名、课程名称等可核对的信息,不要改写成模糊说法。
            3. 删去寒暄与重复内容,不要加入原文没有的推测。
            4. 用第三人称陈述句,分条书写,只输出摘要正文。""";

    private final ChatMessageRepository messageRepo;
    private final ConversationSummaryRepository summaryRepo;
    private final LlmGateway llmGateway;
    private final TokenUsageService tokenUsageService;
    private final AgentProperties props;
    private final Executor executor;

    private final Set<UUID> inflight = ConcurrentHashMap.newKeySet();

    public MemoryCompactionWorker(ChatMessageRepository messageRepo, ConversationSummaryRepository summaryRepo,
                                  LlmGateway llmGateway, TokenUsageService tokenUsageService, AgentProperties props,
                                  @Qualifier("memoryCompactionExecutor") Executor executor) {
        this.messageRepo = messageRepo;
        this.summaryRepo = summaryRepo;
        this.llmGateway = llmGateway;
        this.tokenUsageService = tokenUsageService;
        this.props = props;
        this.executor = executor;
    }

    /** 提交一次压缩。同一会话已有压缩在排队或执行时忽略 */
    public void request(UUID sessionId, ChatSurface surface, UUID accountId, Role role) {
        if (!llmGateway.isEnabled() || !inflight.add(sessionId)) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    compactNow(sessionId, surface, accountId, role);
                } finally {
                    inflight.remove(sessionId);
                }
            });
        } catch (RejectedExecutionException e) {
            inflight.remove(sessionId);
            log.debug("摘要压缩队列已满,本次跳过 sessionId={}", sessionId);
        }
    }

    /**
     * 立即压缩(在调用线程上执行)。
     *
     * @return 是否产出了新摘要
     */
    public boolean compactNow(UUID sessionId, ChatSurface surface, UUID accountId, Role role) {
        try {
            return doCompact(sessionId, surface, accountId, role);
        } catch (RuntimeException e) {
            log.warn("会话摘要压缩失败 sessionId={}: {}", sessionId, e.toString());
            return false;
        }
    }

    private boolean doCompact(UUID sessionId, ChatSurface surface, UUID accountId, Role role) {
        AgentProperties.Memory cfg = props.getMemory();
        int window = Math.max(2, cfg.getWindowMessages());

        Optional<ConversationSummary> existing = summaryRepo.findBySessionId(sessionId);
        OffsetDateTime cursorAt = existing.flatMap(s -> messageRepo.findById(s.getUptoMessageId()))
                .map(ChatMessage::getCreatedAt).orElse(null);
        List<ChatMessage> after = cursorAt == null
                ? messageRepo.findAllByChatSessionIdOrderByCreatedAtAsc(sessionId)
                : messageRepo.findByChatSessionIdAndCreatedAtAfterOrderByCreatedAtAsc(sessionId, cursorAt);

        List<ChatMessage> nonBlank = new ArrayList<>();
        for (ChatMessage m : after) {
            if (m.getContent() != null && !m.getContent().isBlank()) {
                nonBlank.add(m);
            }
        }
        if (nonBlank.size() <= window) {
            return false;
        }
        List<ChatMessage> toFold = nonBlank.subList(0, nonBlank.size() - window);

        String previous = existing.map(ConversationSummary::getSummary).orElse(null);
        String user = buildUserPrompt(previous, toFold, cfg.getCompactionInputMaxChars());
        int maxTokens = Math.max(256, cfg.getSummaryMaxChars());
        Optional<LlmGateway.CompletionResult> result = llmGateway.completeWithUsage(
                new LlmGateway.CompletionRequest(SYSTEM_PROMPT, user, Tier.FAST, maxTokens));
        if (result.isEmpty() || result.get().content() == null || result.get().content().isBlank()) {
            log.info("会话摘要压缩未得到结果 sessionId={}", sessionId);
            return false;
        }
        LlmGateway.Usage usage = result.get().usage();
        tokenUsageService.record(accountId, role, UsageSource.MEMORY_SUMMARY, usage, Tier.FAST, sessionId, "stop");

        String text = truncate(result.get().content().strip(), cfg.getSummaryMaxChars());
        UUID upto = toFold.get(toFold.size() - 1).getId();
        ConversationSummary s = existing.orElseGet(() -> ConversationSummary.builder()
                .sessionId(sessionId).surface(surface).build());
        s.setSummary(text);
        s.setUptoMessageId(upto);
        s.setSummaryTokens(usage == null ? null : usage.completionTokens());
        s.setCompactionCount(s.getCompactionCount() + 1);
        summaryRepo.save(s);
        log.info("会话摘要已更新 sessionId={} surface={} 合并消息={} 第{}次 摘要字数={}",
                sessionId, surface, toFold.size(), s.getCompactionCount(), text.length());
        return true;
    }

    static String buildUserPrompt(String previous, List<ChatMessage> messages, int maxChars) {
        List<String> lines = new ArrayList<>(messages.size());
        for (ChatMessage m : messages) {
            lines.add((m.getRole() == MessageRole.ASSISTANT ? "助手:" : "用户:") + m.getContent().strip());
        }
        // 超长时丢最早的几条:它们离当前最远,而且多半已被旧摘要部分覆盖
        int total = lines.stream().mapToInt(l -> l.length() + 1).sum();
        int from = 0;
        while (total > maxChars && from < lines.size() - 1) {
            total -= lines.get(from).length() + 1;
            from++;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("【已有摘要】\n").append(previous == null || previous.isBlank() ? "(无)" : previous.strip()).append("\n\n");
        sb.append("【新增对话】\n");
        if (from > 0) {
            sb.append("(更早的 ").append(from).append(" 条因篇幅省略)\n");
        }
        for (int i = from; i < lines.size(); i++) {
            sb.append(truncate(lines.get(i), maxChars)).append('\n');
        }
        sb.append("\n请输出合并后的新摘要。");
        return sb.toString();
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
