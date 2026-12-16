package com.cnsportiot.cloud.service.impl;

import com.cnsportiot.cloud.common.PageResponses;
import com.cnsportiot.cloud.config.AgentProperties;
import com.cnsportiot.cloud.domain.entity.ChatMessage;
import com.cnsportiot.cloud.domain.entity.ChatSession;
import com.cnsportiot.cloud.domain.enums.ChatSurface;
import com.cnsportiot.cloud.domain.enums.MessageRole;
import com.cnsportiot.cloud.dto.request.ChatRequests.ChatAskRequest;
import com.cnsportiot.cloud.dto.request.ChatRequests.CreateChatSessionRequest;
import com.cnsportiot.cloud.dto.response.ChatDtos.*;
import com.cnsportiot.cloud.harness.llm.LlmGateway;
import com.cnsportiot.cloud.harness.llm.Tier;
import com.cnsportiot.cloud.harness.memory.ConversationMemoryService;
import com.cnsportiot.cloud.harness.memory.StudentMemoryService;
import com.cnsportiot.cloud.harness.rag.RagStore;
import com.cnsportiot.cloud.harness.rag.Snippet;
import com.cnsportiot.cloud.harness.ratelimit.LlmStreamBulkhead;
import com.cnsportiot.cloud.harness.ratelimit.TokenBucketRateLimiter;
import com.cnsportiot.cloud.harness.router.RouteDecision;
import com.cnsportiot.cloud.harness.router.RouterService;
import com.cnsportiot.cloud.harness.tool.AgentTool;
import com.cnsportiot.cloud.harness.tool.ScopeKind;
import com.cnsportiot.cloud.harness.tool.ToolContext;
import com.cnsportiot.cloud.harness.tool.ToolRegistry;
import com.cnsportiot.cloud.harness.usage.TokenUsageService;
import com.cnsportiot.cloud.harness.usage.UsageSource;
import com.cnsportiot.cloud.domain.enums.Role;
import com.cnsportiot.cloud.repository.ChatMessageRepository;
import com.cnsportiot.cloud.repository.ChatSessionRepository;
import com.cnsportiot.cloud.service.ChatService;
import com.cnsportiot.contracts.common.PageResponse;
import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.contracts.error.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 学生对话实现
 * SSE 生命周期参考 LessonLiveStreamServiceImpl:注册 completion/timeout/error 防泄漏、15s 心跳
 * 流式在 LlmGateway 内部线程回调;中断通过 {@link ActiveRun} 句柄取消并收尾。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatServiceImpl implements ChatService {

    private static final long HEARTBEAT_SECONDS = 15L;

    private final ChatSessionRepository sessionRepo;
    private final ChatMessageRepository messageRepo;
    private final LlmGateway llmGateway;
    private final RagStore ragStore;
    private final ToolRegistry toolRegistry;
    private final RouterService routerService;
    private final AgentProperties props;
    private final TokenBucketRateLimiter askRateLimiter;
    private final LlmStreamBulkhead bulkhead;
    private final TokenUsageService tokenUsageService;
    private final ConversationMemoryService conversationMemory;
    private final StudentMemoryService studentMemory;

    private final ScheduledExecutorService heartbeat = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "chat-sse-heartbeat");
        t.setDaemon(true);
        return t;
    });

    /** 每会话最多一个进行中的生成,用于中断/收尾 */
    private final ConcurrentMap<UUID, ActiveRun> activeRuns = new ConcurrentHashMap<>();

    // 会话 CRUD

    @Override
    public ChatSessionResponse createSession(CreateChatSessionRequest request, UUID studentId) {
        requireStudentIdentity(studentId);
        ChatSession session = ChatSession.create(studentId, null,
                request.title() == null || request.title().isBlank() ? null : request.title().strip());
        session = sessionRepo.save(session);
        return toSessionDto(session);
    }

    @Override
    public PageResponse<ChatSessionResponse> listSessions(UUID studentId, int page, int size) {
        requireStudentIdentity(studentId);
        var pageable = PageResponses.toPageable(page, size,
                org.springframework.data.domain.Sort.by("updatedAt").descending());
        return PageResponses.from(sessionRepo.findByStudentIdAndDeletedFalse(studentId, pageable), this::toSessionDto);
    }

    @Override
    public PageResponse<ChatMessageResponse> listMessages(UUID sessionId, UUID studentId, int page, int size) {
        requireOwnedSession(sessionId, studentId);
        var pageable = PageResponses.toPageable(page, size);
        return PageResponses.from(
                messageRepo.findByChatSessionIdOrderByCreatedAtAsc(sessionId, pageable), this::toMessageDto);
    }

    @Override
    public ChatSessionResponse rename(UUID sessionId, UUID studentId, String title) {
        ChatSession session = requireOwnedSession(sessionId, studentId);
        session.setTitle(title.strip());
        return toSessionDto(sessionRepo.save(session));
    }

    @Override
    public void deleteSession(UUID sessionId, UUID studentId) {
        ChatSession session = requireOwnedSession(sessionId, studentId);
        session.setDeleted(true);
        sessionRepo.save(session);   // 软删,不物理删消息
    }

    // 提问(SSE)

    @Override
    public SseEmitter ask(UUID sessionId, ChatAskRequest request, UUID studentId, UUID accountId) {
        requireOwnedSession(sessionId, studentId);
        if (!llmGateway.isEnabled()) {
            throw new BusinessException(ErrorCode.LLM_UNAVAILABLE);
        }

        // 按账号限流:对话是最贵端点,拒绝在建任何 DB 记录之前
        if (props.getResilience().getRateLimit().isEnabled() && !askRateLimiter.tryAcquire(accountId)) {
            throw new BusinessException(ErrorCode.RATE_LIMITED, "提问过于频繁,请稍后再试。");
        }

        // 周用量配额:与限流同属"入口闸",同样拒绝在建任何 DB 记录之前(超限抛 42911)
        tokenUsageService.ensureWithinWeeklyQuota(accountId, Role.STUDENT);

        // 已有进行中的生成 → 先收尾旧的(中断)
        ActiveRun previous = activeRuns.remove(sessionId);
        if (previous != null) {
            cancelAndFinalize(previous, "interrupted", null);
        }

        // 全局 LLM 流并发舱壁:满载快速失败(42900),防一次尖峰把内存/提供方打爆
        if (!bulkhead.tryAcquire()) {
            throw new BusinessException(ErrorCode.RATE_LIMITED, "当前对话并发已满,请稍后再试。");
        }
        ActiveRun run = null;
        boolean started = false;

        try {
            // 短期记忆:最近消息原样带入,更早的部分以滚动摘要形式进系统提示词(取本轮新消息之前的历史)
            ConversationMemoryService.Context memory =
                    conversationMemory.load(sessionId, ChatSurface.STUDENT, accountId, Role.STUDENT);
            List<LlmGateway.Turn> history = memory.recent();

            // 落 USER + ASSISTANT 空壳
            messageRepo.save(newMessage(sessionId, MessageRole.USER, request.content()));
            ChatMessage shell = messageRepo.save(newMessage(sessionId, MessageRole.ASSISTANT, ""));
            touchTitleIfBlank(sessionId, request.content());

            // SSE 硬上限超时:防僵尸流;到点走 onTimeout 收尾
            SseEmitter emitter = new SseEmitter(props.getResilience().getSse().getHardTimeoutMillis());
            send(emitter, "meta", new ChatMetaEvent(shell.getId(), sessionId));

            // 路由:规则优先,疑难时 FAST 档意图分类。锚定训练的存在性校验属算法侧,
            // 本里程碑隔离,仅用其存在与否影响路由(anchored → TRAINING_REVIEW)
            boolean anchored = request.trainingSessionId() != null;
            RouteDecision decision = routerService.route(request.content(), anchored);
            Tier tier = decision.tier();

            // RAG 检索:向量库故障不打断对话,降级为无检索
            boolean ragDegraded = false;
            List<Snippet> ragHits;
            if (decision.useRag()) {
                try {
                    ragHits = retrieve(request.content(), decision.maxInjected());
                } catch (RuntimeException e) {
                    log.warn("RAG 检索失败,降级为无检索 sessionId={}: {}", sessionId, e.toString());
                    ragHits = List.of();
                    ragDegraded = true;
                }
            } else {
                ragHits = List.of();
            }

            // 调试可视:把本轮注入的召回片段推给前端(生产前端可忽略此事件)
            send(emitter, "rag", new ChatRagEvent(ragHits.stream()
                    .map(s -> new RagHit(s.docId(), s.sectionTitle(), s.score())).toList()));
            String system = memory.applyTo(buildSystemPrompt(ragHits, decision)) + longTermBlock(studentId);

            run = new ActiveRun(sessionId, shell.getId(), emitter);
            run.decision = decision;
            run.ragHits = ragHits;
            run.ragDegraded = ragDegraded;
            run.userQuestion = request.content();
            run.accountId = accountId;
            run.tier = tier;
            run.release = bulkhead::release;   // 舱壁许可随本次 run 收尾时释放(finishRun 内幂等)
            final ActiveRun r = run;
            activeRuns.put(sessionId, run);

            emitter.onCompletion(() -> activeRuns.remove(sessionId, r));
            emitter.onTimeout(() -> cancelAndFinalize(r, "stop", null));
            emitter.onError(t -> cancelAndFinalize(r, "stop", t));

            // 工具:全局开关 + 本轮路由都允许才开放;权威身份从 token 而来,不由模型选择
            List<AgentTool> tools = (props.getTools().isExposeInChat() && decision.exposeTools())
                    ? toolRegistry.byScope(ScopeKind.STUDENT) : List.of();
            ToolContext toolContext = ToolContext.student(accountId, studentId, sessionId, tier);

            LlmGateway.StreamRequest llmReq =
                    new LlmGateway.StreamRequest(system, history, request.content(), tier, null, tools, toolContext);
            r.handle = llmGateway.stream(llmReq, new LlmGateway.StreamSink() {
                @Override public void onDelta(String text) {
                    if (r.finished.get()) return;
                    r.buffer.append(text);
                    send(emitter, "delta", new ChatDeltaEvent(text));
                }
                @Override public void onToolEvent(String name, String status, String label) {
                    if (r.finished.get()) return;
                    if (!"running".equals(status)) {   // 只记终态,避免 running+ok 重复
                        r.toolTrace.add(Map.of("name", name, "status", status));
                    }
                    send(emitter, "tool", new ChatToolEvent(name, status, label));
                }
                @Override public void onUsage(LlmGateway.Usage usage) {
                    r.usage = usage;   // 网关在 onComplete/onError 之前回调,finishRun 时已就位
                }
                @Override public void onComplete(String finishReason) {
                    finishRun(r, finishReason, null);
                }
                @Override public void onError(Throwable error) {
                    finishRun(r, "stop", error);
                }
            });
            started = true;   // 已交给 gateway:此后收尾(含舱壁释放)由 finishRun 负责

            ScheduledFuture<?> hb = heartbeat.scheduleAtFixedRate(
                    () -> send(emitter, "ping", "ping"), HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
            r.heartbeat = hb;
            if (r.finished.get()) {   // 同步收尾(如禁用/立即失败)已发生
                hb.cancel(true);
            }
            return emitter;
        } catch (RuntimeException e) {
            // 交给 gateway 之前的同步失败:释放舱壁许可并摘除,避免许可/句柄泄漏
            if (!started) {
                if (run != null) {
                    activeRuns.remove(sessionId, run);
                    run.releaseBulkhead();
                } else {
                    bulkhead.release();
                }
            }
            throw e;
        }
    }

    @Override
    public void interrupt(UUID sessionId, UUID studentId) {
        requireOwnedSession(sessionId, studentId);
        ActiveRun run = activeRuns.get(sessionId);
        if (run != null) {
            cancelAndFinalize(run, "interrupted", null);
        }
        // 无进行中的生成 → 幂等成功
    }

    // 收尾

    private void cancelAndFinalize(ActiveRun run, String reason, Throwable error) {
        if (run.handle != null) {
            try { run.handle.cancel(); } catch (RuntimeException ignore) { }
        }
        finishRun(run, reason, error);
    }

    /** 收尾:落 assistant 正文 + 发 done/error + 关流。幂等(AtomicBoolean 守卫) */
    private void finishRun(ActiveRun run, String reason, Throwable error) {
        if (!run.finished.compareAndSet(false, true)) {
            return;
        }
        if (run.heartbeat != null) {
            run.heartbeat.cancel(true);
        }
        activeRuns.remove(run.sessionId, run);
        run.releaseBulkhead();   // 归还全局并发许可(幂等,只放一次)

        // 用量记账:中断/出错也要记——已经烧掉的 token 不因失败而免单
        tokenUsageService.record(run.accountId, Role.STUDENT, UsageSource.STUDENT_CHAT,
                run.usage, run.tier, run.sessionId, error != null ? "error" : reason);

        // 空回答兜底:正常结束但模型没产出任何正文,给一句兜底话术,前端不空白
        if (error == null && run.buffer.length() == 0 && !"interrupted".equals(reason)) {
            String fb = "抱歉,这次没能生成有效回答。请换个说法再问,或稍后重试。";
            run.buffer.append(fb);
            run.emptyFallback = true;
            send(run.emitter, "delta", new ChatDeltaEvent(fb));
        }

        try {
            messageRepo.findById(run.assistantMessageId).ifPresent(m -> {
                m.setContent(run.buffer.toString());
                m.setDetail(buildDetail(run, reason, error));
                messageRepo.save(m);
            });
        } catch (RuntimeException e) {
            log.error("落 assistant 消息失败 sessionId={}", run.sessionId, e);
        }

        if (error != null) {
            log.warn("对话流出错 sessionId={}: {}", run.sessionId, error.toString());
            send(run.emitter, "error", Map.of(
                    "code", ErrorCode.LLM_UNAVAILABLE.code(),
                    "message", "AI 服务暂不可用,请稍后重试"));
        } else {
            maybeSuggestTeacherAssist(run);   // 多轮未解决推 assist 事件(best-effort,先于 done)
            send(run.emitter, "done",
                    new ChatDoneEvent(run.assistantMessageId, reason, null, List.of()));
        }
        try { run.emitter.complete(); } catch (RuntimeException ignore) { }
    }

    /**
     * 「请求教师协助」触发判定(混合:硬门槛轮次 + FAST 档 LLM 确认)。
     * 达到 {@code assist.minRounds} 轮学生提问后,用 FAST 档判定「疑惑是否仍未解决」;
     * 判定为未解决则 SSE 推 {@code assist} 事件。best-effort:任何异常都不影响主流程
     */
    private void maybeSuggestTeacherAssist(ActiveRun run) {
        try {
            var cfg = props.getAssist();
            if (!cfg.isEnabled() || !llmGateway.isEnabled()) {
                return;
            }
            long userTurns = messageRepo.countByChatSessionIdAndRole(run.sessionId, MessageRole.USER);
            if (userTurns < cfg.getMinRounds()) {
                return;
            }
            String question = run.userQuestion == null ? "" : run.userQuestion.strip();
            String answer = run.buffer.toString().strip();
            if (question.isBlank()) {
                return;
            }
            String system = "你是对话质量判定器。学生已就同一主题连续多轮提问。"
                    + "结合最新问题与助教回答,判断学生的疑惑是否仍未得到解决、需要真人教师介入。"
                    + "只输出一个词:YES(仍未解决,建议找教师)或 NO(已解决或无需教师)。";
            String user = "【学生最新问题】\n" + truncate(question, 500)
                    + "\n\n【助教回答】\n" + truncate(answer, 800)
                    + "\n\n仍未解决吗?只回 YES 或 NO。";
            boolean unresolved = llmGateway
                    .complete(new LlmGateway.CompletionRequest(system, user, Tier.FAST, 8))
                    .map(s -> s.toUpperCase().contains("YES"))
                    .orElse(false);
            if (unresolved) {
                send(run.emitter, "assist",
                        new ChatAssistEvent(true, question, "多轮未解决,建议请求教师协助"));
            }
        } catch (RuntimeException e) {
            log.debug("协助触发判定失败(忽略) sessionId={}: {}", run.sessionId, e.toString());
        }
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    // 辅助

    private List<Snippet> retrieve(String query, int maxInjected) {
        if (maxInjected <= 0 || !ragStore.isEnabled()) {
            return List.of();
        }
        List<Snippet> hits = ragStore.search(query, props.getRag().getTopK(), props.getRag().getSimilarityThreshold());
        List<Snippet> injected = hits.size() > maxInjected ? hits.subList(0, maxInjected) : hits;
        log.info("RAG 召回 query=\"{}\" 命中{}条,注入{}条: {}", query, hits.size(), injected.size(),
                injected.stream().map(s -> s.docId() + "#" + s.sectionTitle()
                        + "(" + String.format("%.2f", s.score() == null ? 0.0 : s.score()) + ")").toList());
        return injected;
    }

    private String buildSystemPrompt(List<Snippet> snippets, RouteDecision decision) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是 HOOPSHAKE 篮球训练助手(Skill Coach)。只做动作要点讲解与训练原理问答,")
          .append("谈进步只跟他自己比。回答简洁、可执行、面向青少年球员。\n");
        // 意图相关口吻
        switch (decision.intent()) {
            case OUT_OF_SCOPE -> sb.append("如果问题与篮球训练无关,礼貌说明你只能帮训练相关的问题,并邀请他问训练。\n");
            case SMALLTALK -> sb.append("这是一句寒暄,简短友好回应即可,顺势引导到训练话题。\n");
            case TRAINING_REVIEW -> sb.append("学生想复盘训练,优先用工具查他自己的训练数据后再点评。\n");
            default -> { }
        }
        if (snippets.isEmpty()) {
            sb.append("\n(本次未检索到专门参考资料,请基于篮球常识谨慎回答,不要编造具体测量数据。)\n");
        } else {
            sb.append("\n下面是从知识库检索到的参考资料,请优先据此回答;资料不足处基于常识谨慎补充,不要编造数据:\n");
            int i = 1;
            for (Snippet s : snippets) {
                sb.append("\n【参考").append(i++).append("】\n").append(s.toContext()).append('\n');
            }
        }
        return sb.toString();
    }

    /** 组装 chat_message.detail(路由/命中 RAG/工具轨迹/收尾原因),供复盘 */
    private Map<String, Object> buildDetail(ActiveRun run, String reason, Throwable error) {
        Map<String, Object> detail = new LinkedHashMap<>();
        if (run.decision != null) {
            detail.put("route", run.decision.toDetail());
        }
        List<Map<String, Object>> rag = new ArrayList<>();
        for (Snippet s : run.ragHits) {
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("docId", s.docId());
            h.put("section", s.sectionTitle());
            h.put("score", s.score());
            rag.add(h);
        }
        detail.put("rag", rag);
        detail.put("tools", new ArrayList<>(run.toolTrace));
        // 出错时 reason 形参仍是 "stop",这里按真实终态落 error,前端历史才分得清
        detail.put("finishReason", error != null ? "error" : reason);
        if (error != null) {
            detail.put("error", true);
        }

        // 在线质量信号(供生产采样 / 异步 LLM 评审 / 仪表盘,见 docs/agent/agent-eval-and-resilience.md)
        Map<String, Object> quality = new LinkedHashMap<>();
        quality.put("ragHitCount", run.ragHits.size());
        double maxScore = 0.0;
        for (Snippet s : run.ragHits) {
            if (s.score() != null && s.score() > maxScore) {
                maxScore = s.score();
            }
        }
        quality.put("ragMaxScore", run.ragHits.isEmpty() ? null : Math.round(maxScore * 1000.0) / 1000.0);
        int toolOk = 0, toolDeny = 0, toolError = 0;
        for (Map<String, Object> t : run.toolTrace) {
            String st = String.valueOf(t.get("status")).toLowerCase();
            if (st.contains("deny")) {
                toolDeny++;
            } else if (st.contains("error")) {
                toolError++;
            } else {
                toolOk++;
            }
        }
        quality.put("toolOk", toolOk);
        quality.put("toolDeny", toolDeny);
        quality.put("toolError", toolError);
        quality.put("finishReason", reason);
        quality.put("answerChars", run.buffer.length());
        quality.put("degraded", run.ragDegraded || run.emptyFallback || error != null);
        detail.put("quality", quality);

        return detail;
    }

    /** 长期学情记忆片段;失败不影响对话 */
    private String longTermBlock(UUID studentId) {
        try {
            String block = studentMemory.promptBlock(studentId);
            return block == null ? "" : block;
        } catch (RuntimeException e) {
            log.warn("学情记忆召回失败,本轮不注入 studentId={}: {}", studentId, e.toString());
            return "";
        }
    }

    private void touchTitleIfBlank(UUID sessionId, String firstUserText) {
        sessionRepo.findById(sessionId).ifPresent(s -> {
            if (s.getTitle() == null || s.getTitle().isBlank()) {
                String t = firstUserText.strip();
                s.setTitle(t.length() > 20 ? t.substring(0, 20) : t);
                sessionRepo.save(s);
            }
        });
    }

    private ChatMessage newMessage(UUID sessionId, MessageRole role, String content) {
        return ChatMessage.builder()
                .chatSessionId(sessionId)
                .role(role)
                .content(content)
                .build();
    }

    private ChatSession requireOwnedSession(UUID sessionId, UUID studentId) {
        requireStudentIdentity(studentId);
        ChatSession session = sessionRepo.findById(sessionId)
                .orElseThrow(() -> BusinessException.notFound("会话不存在"));
        if (session.isDeleted() || !session.getStudentId().equals(studentId)) {
            throw BusinessException.dataScopeDenied();   // 40301(已删视同不可见)
        }
        return session;
    }

    /** 学生对话端点要求调用者具备 studentId 身份 */
    private void requireStudentIdentity(UUID studentId) {
        if (studentId == null) {
            throw new BusinessException(ErrorCode.FORBIDDEN,
                    "当前账号无 studentId(非学生身份),无法使用学生对话端点。请使用学生账号登录,或为该账号绑定 Student 后重新登录。");
        }
    }

    private ChatSessionResponse toSessionDto(ChatSession s) {
        return new ChatSessionResponse(s.getId(), s.getTitle(), s.getCreatedAt(), s.getUpdatedAt());
    }

    private ChatMessageResponse toMessageDto(ChatMessage m) {
        return new ChatMessageResponse(m.getId(), m.getRole(), m.getContent(), m.getTokenUsage(),
                m.getCreatedAt(), finishReasonOf(m));
    }

    /** 从落库的 detail 里取 finishReason;老数据没有该键时返回 null(前端按 stop 处理)。 */
    private static String finishReasonOf(ChatMessage m) {
        Map<String, Object> d = m.getDetail();
        Object v = d == null ? null : d.get("finishReason");
        return v == null ? null : String.valueOf(v);
    }

    private void send(SseEmitter emitter, String event, Object payload) {
        try {
            emitter.send(SseEmitter.event().name(event).data(payload));
        } catch (IOException | IllegalStateException e) {
            // 客户端已断开;下次 send 或收尾时清理
        }
    }

    @PreDestroy
    public void shutdown() {
        heartbeat.shutdownNow();
    }

    /** 一次进行中的生成的可变状态 */
    private static final class ActiveRun {
        final UUID sessionId;
        final UUID assistantMessageId;
        final SseEmitter emitter;
        final StringBuilder buffer = new StringBuilder();
        final AtomicBoolean finished = new AtomicBoolean(false);
        final List<Map<String, Object>> toolTrace = new CopyOnWriteArrayList<>();
        volatile LlmGateway.StreamHandle handle;
        volatile ScheduledFuture<?> heartbeat;
        volatile RouteDecision decision;
        volatile List<Snippet> ragHits = List.of();
        volatile String userQuestion;
        volatile boolean ragDegraded;
        volatile boolean emptyFallback;
        volatile UUID accountId;                 // 用量归属账号
        volatile Tier tier;                      // 本轮档位,随用量留档
        volatile LlmGateway.Usage usage;         // 网关回传的本轮用量;null = 未回调(如同步失败)
        volatile Runnable release;       // 释放舱壁许可;null 表示未占用
        private final AtomicBoolean released = new AtomicBoolean(false);

        ActiveRun(UUID sessionId, UUID assistantMessageId, SseEmitter emitter) {
            this.sessionId = sessionId;
            this.assistantMessageId = assistantMessageId;
            this.emitter = emitter;
        }

        /** 归还舱壁许可,至多一次(收尾/异常路径均可调用) */
        void releaseBulkhead() {
            Runnable r = release;
            if (r != null && released.compareAndSet(false, true)) {
                r.run();
            }
        }
    }
}
