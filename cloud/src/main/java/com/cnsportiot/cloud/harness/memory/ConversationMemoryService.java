package com.cnsportiot.cloud.harness.memory;

import com.cnsportiot.cloud.config.AgentProperties;
import com.cnsportiot.cloud.domain.entity.ChatMessage;
import com.cnsportiot.cloud.domain.entity.ConversationSummary;
import com.cnsportiot.cloud.domain.enums.ChatSurface;
import com.cnsportiot.cloud.domain.enums.MessageRole;
import com.cnsportiot.cloud.domain.enums.Role;
import com.cnsportiot.cloud.harness.llm.LlmGateway;
import com.cnsportiot.cloud.repository.ChatMessageRepository;
import com.cnsportiot.cloud.repository.ConversationSummaryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 短期记忆:会话窗口加滚动摘要。学生、教师、运维三条对话链路共用。
 *
 * <p>每次提问前组装上下文:
 * <ol>
 *   <li>已有摘要放进系统提示词,覆盖到游标消息为止的全部较早对话;</li>
 *   <li>游标之后的消息原样带入,最多 {@code windowMessages + compactThreshold} 条;</li>
 *   <li>游标之后的消息一旦超过这个数,提交一次异步压缩:把除最近 {@code windowMessages} 条以外的部分
 *       与旧摘要合并成新摘要,并把游标推进到被合并的最后一条。</li>
 * </ol>
 *
 * <p>压缩在后台线程完成,本轮提问不等待;压缩完成之前,较早的消息仍按原文带入,不会出现"忘掉一段"的空档。
 * 记忆关闭时退回改造前的做法:只带最近 {@link #LEGACY_WINDOW} 条消息。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConversationMemoryService {

    /** 记忆关闭时的窗口,与改造前一致 */
    static final int LEGACY_WINDOW = 10;

    /** 多取几条:空壳消息(生成中断留下的空回答)不算数 */
    private static final int FETCH_SLACK = 4;

    private final ChatMessageRepository messageRepo;
    private final ConversationSummaryRepository summaryRepo;
    private final AgentProperties props;
    private final MemoryCompactionWorker compactionWorker;

    /**
     * 本轮上下文。
     *
     * @param summary 较早对话的摘要,没有时为空
     * @param recent  原样带入的消息,正序
     */
    public record Context(String summary, List<LlmGateway.Turn> recent) {

        /** 把摘要并入系统提示词;没有摘要时原样返回 */
        public String applyTo(String system) {
            if (summary == null || summary.isBlank()) {
                return system;
            }
            return system + "\n\n【此前对话摘要】以下是本会话较早部分的摘要,供理解上下文;"
                    + "与之后的原文冲突时以原文为准。\n" + summary.strip() + "\n";
        }
    }

    /**
     * 组装本轮上下文,必要时提交一次后台压缩。须在写入本轮用户消息之前调用。
     *
     * @param accountId 压缩用量记在谁名下
     * @param role      该账号角色,记账时留档
     */
    public Context load(UUID sessionId, ChatSurface surface, UUID accountId, Role role) {
        AgentProperties.Memory cfg = props.getMemory();
        if (!cfg.isEnabled()) {
            return new Context(null, toTurns(nonBlankDesc(messageRepo.findByChatSessionIdOrderByCreatedAtDesc(
                    sessionId, PageRequest.of(0, LEGACY_WINDOW)))));
        }
        int window = Math.max(2, cfg.getWindowMessages());
        int limit = window + Math.max(1, cfg.getCompactThreshold());

        Optional<ConversationSummary> summary = summaryRepo.findBySessionId(sessionId);
        OffsetDateTime cursorAt = summary.flatMap(s -> messageRepo.findById(s.getUptoMessageId()))
                .map(ChatMessage::getCreatedAt).orElse(null);

        List<ChatMessage> unsummarized = new ArrayList<>();
        for (ChatMessage m : nonBlankDesc(messageRepo.findByChatSessionIdOrderByCreatedAtDesc(
                sessionId, PageRequest.of(0, limit + FETCH_SLACK)))) {
            if (cursorAt != null && m.getCreatedAt() != null && !m.getCreatedAt().isAfter(cursorAt)) {
                break;   // 倒序遍历,到游标为止
            }
            unsummarized.add(m);
        }
        if (unsummarized.size() >= limit) {
            compactionWorker.request(sessionId, surface, accountId, role);
            unsummarized = unsummarized.subList(0, limit);
        }
        return new Context(summary.map(ConversationSummary::getSummary).orElse(null), toTurns(unsummarized));
    }

    private static List<ChatMessage> nonBlankDesc(List<ChatMessage> desc) {
        List<ChatMessage> out = new ArrayList<>(desc.size());
        for (ChatMessage m : desc) {
            if (m.getContent() != null && !m.getContent().isBlank()) {
                out.add(m);
            }
        }
        return out;
    }

    /** 倒序消息翻成正序的对话轮次 */
    private static List<LlmGateway.Turn> toTurns(List<ChatMessage> desc) {
        List<LlmGateway.Turn> turns = new ArrayList<>(desc.size());
        for (int i = desc.size() - 1; i >= 0; i--) {
            ChatMessage m = desc.get(i);
            turns.add(new LlmGateway.Turn(m.getRole() == MessageRole.ASSISTANT ? "assistant" : "user", m.getContent()));
        }
        return turns;
    }
}
