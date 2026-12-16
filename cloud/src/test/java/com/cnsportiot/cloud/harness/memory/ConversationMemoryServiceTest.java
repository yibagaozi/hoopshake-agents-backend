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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 会话窗口、滚动摘要与压缩。仓储用内存列表模拟,LLM 用 mock */
class ConversationMemoryServiceTest {

    private static final UUID SESSION = UUID.fromString("cccccccc-0000-0000-0000-000000000001");
    private static final UUID ACCOUNT = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001");
    private static final OffsetDateTime T0 = OffsetDateTime.parse("2026-11-01T08:00:00Z");

    private final List<ChatMessage> messages = new ArrayList<>();
    private ChatMessageRepository messageRepo;
    private ConversationSummaryRepository summaryRepo;
    private ConversationSummary stored;
    private LlmGateway llm;
    private TokenUsageService usage;
    private AgentProperties props;
    private MemoryCompactionWorker worker;
    private ConversationMemoryService memory;

    @BeforeEach
    void setUp() {
        messages.clear();
        stored = null;
        messageRepo = mock(ChatMessageRepository.class);
        summaryRepo = mock(ConversationSummaryRepository.class);
        llm = mock(LlmGateway.class);
        usage = mock(TokenUsageService.class);
        props = new AgentProperties();
        props.getMemory().setWindowMessages(4);
        props.getMemory().setCompactThreshold(4);
        when(llm.isEnabled()).thenReturn(true);

        when(messageRepo.findByChatSessionIdOrderByCreatedAtDesc(eq(SESSION), any(Pageable.class))).thenAnswer(i -> {
            Pageable p = i.getArgument(1);
            return messages.stream().sorted(Comparator.comparing(ChatMessage::getCreatedAt).reversed())
                    .limit(p.getPageSize()).toList();
        });
        when(messageRepo.findAllByChatSessionIdOrderByCreatedAtAsc(SESSION)).thenAnswer(i -> List.copyOf(messages));
        when(messageRepo.findByChatSessionIdAndCreatedAtAfterOrderByCreatedAtAsc(eq(SESSION), any())).thenAnswer(i -> {
            OffsetDateTime after = i.getArgument(1);
            return messages.stream().filter(m -> m.getCreatedAt().isAfter(after)).toList();
        });
        when(messageRepo.findById(any())).thenAnswer(i ->
                messages.stream().filter(m -> m.getId().equals(i.getArgument(0))).findFirst());
        when(summaryRepo.findBySessionId(SESSION)).thenAnswer(i -> Optional.ofNullable(stored));
        when(summaryRepo.save(any())).thenAnswer(i -> stored = i.getArgument(0));

        Executor direct = Runnable::run;
        worker = spy(new MemoryCompactionWorker(messageRepo, summaryRepo, llm, usage, props, direct));
        memory = new ConversationMemoryService(messageRepo, summaryRepo, props, worker);
    }

    /** 追加 n 轮问答 */
    private void rounds(int n) {
        int base = messages.size();
        for (int i = 0; i < n * 2; i++) {
            int k = base + i;
            ChatMessage m = ChatMessage.builder().chatSessionId(SESSION)
                    .role(k % 2 == 0 ? MessageRole.USER : MessageRole.ASSISTANT)
                    .content((k % 2 == 0 ? "问" : "答") + k).build();
            ReflectionTestUtils.setField(m, "id", UUID.randomUUID());
            ReflectionTestUtils.setField(m, "createdAt", T0.plusMinutes(k));
            messages.add(m);
        }
    }

    private void summarizerReturns(String text) {
        when(llm.completeWithUsage(any())).thenReturn(Optional.of(new LlmGateway.CompletionResult(text,
                new LlmGateway.Usage(500, 80, "glm-5.2", false))));
    }

    private ConversationMemoryService.Context load() {
        return memory.load(SESSION, ChatSurface.STUDENT, ACCOUNT, Role.STUDENT);
    }

    @Test
    void shortConversation_allInWindow_noSummary_noCompaction() {
        rounds(2);
        var ctx = load();
        assertThat(ctx.summary()).isNull();
        assertThat(ctx.recent()).extracting(LlmGateway.Turn::content).containsExactly("问0", "答1", "问2", "答3");
        assertThat(ctx.recent().get(0).role()).isEqualTo("user");
        verify(worker, never()).request(any(), any(), any(), any());
    }

    @Test
    void belowThreshold_olderMessagesStillVerbatim() {
        rounds(3);   // 6 条:窗口 4,溢出 2,未到阈值 4
        var ctx = load();
        assertThat(ctx.recent()).hasSize(6);
        verify(worker, never()).request(any(), any(), any(), any());
    }

    @Test
    void reachingThreshold_compactsAllButWindow() {
        summarizerReturns("学生想练罚篮,右膝旧伤。");
        rounds(4);   // 8 条 = 窗口 4 + 阈值 4
        load();

        assertThat(stored).isNotNull();
        assertThat(stored.getSummary()).isEqualTo("学生想练罚篮,右膝旧伤。");
        assertThat(stored.getUptoMessageId()).isEqualTo(messages.get(3).getId());
        assertThat(stored.getCompactionCount()).isEqualTo(1);
        assertThat(stored.getSurface()).isEqualTo(ChatSurface.STUDENT);

        var after = load();
        assertThat(after.summary()).contains("右膝旧伤");
        assertThat(after.recent()).extracting(LlmGateway.Turn::content).containsExactly("问4", "答5", "问6", "答7");
    }

    @Test
    void secondCompaction_mergesPreviousSummary_andAdvancesCursor() {
        summarizerReturns("第一版摘要");
        rounds(4);
        load();
        summarizerReturns("第二版摘要");
        rounds(2);   // 游标后 4 + 4 = 8 条
        load();

        ArgumentCaptor<LlmGateway.CompletionRequest> req = ArgumentCaptor.forClass(LlmGateway.CompletionRequest.class);
        verify(llm, times(2)).completeWithUsage(req.capture());
        String user = req.getAllValues().get(1).user();
        assertThat(user).contains("第一版摘要").contains("问4").doesNotContain("问0").doesNotContain("问8");
        assertThat(stored.getUptoMessageId()).isEqualTo(messages.get(7).getId());
        assertThat(stored.getCompactionCount()).isEqualTo(2);
    }

    @Test
    void contextApplyTo_appendsSummaryOnlyWhenPresent() {
        var none = new ConversationMemoryService.Context(null, List.of());
        assertThat(none.applyTo("SYS")).isEqualTo("SYS");
        var some = new ConversationMemoryService.Context("要点", List.of());
        assertThat(some.applyTo("SYS")).startsWith("SYS").contains("【此前对话摘要】").contains("要点");
    }

    @Test
    void blankShells_areIgnored() {
        rounds(1);
        ChatMessage shell = ChatMessage.builder().chatSessionId(SESSION).role(MessageRole.ASSISTANT).content("").build();
        ReflectionTestUtils.setField(shell, "id", UUID.randomUUID());
        ReflectionTestUtils.setField(shell, "createdAt", T0.plusMinutes(50));
        messages.add(shell);
        assertThat(load().recent()).extracting(LlmGateway.Turn::content).containsExactly("问0", "答1");
    }

    @Test
    void compactionUsage_recordedAsMemorySummary_andNotCountedTowardQuota() {
        summarizerReturns("摘要");
        rounds(4);
        load();
        verify(usage).record(eq(ACCOUNT), eq(Role.STUDENT), eq(UsageSource.MEMORY_SUMMARY), any(),
                eq(Tier.FAST), eq(SESSION), eq("stop"));
        assertThat(UsageSource.countsTowardQuota(UsageSource.MEMORY_SUMMARY)).isFalse();
        assertThat(UsageSource.countsTowardQuota(UsageSource.STUDENT_CHAT)).isTrue();
    }

    @Test
    void emptyLlmResult_keepsOldState() {
        when(llm.completeWithUsage(any())).thenReturn(Optional.empty());
        rounds(4);
        var ctx = load();
        assertThat(stored).isNull();
        assertThat(ctx.recent()).hasSize(8);
        verify(usage, never()).record(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void llmFailure_isSwallowed() {
        when(llm.completeWithUsage(any())).thenThrow(new IllegalStateException("boom"));
        rounds(4);
        assertThat(load().recent()).hasSize(8);
        assertThat(worker.compactNow(SESSION, ChatSurface.STUDENT, ACCOUNT, Role.STUDENT)).isFalse();
    }

    @Test
    void llmDisabled_noCompactionRequested() {
        when(llm.isEnabled()).thenReturn(false);
        rounds(6);
        load();
        verify(llm, never()).completeWithUsage(any());
    }

    @Test
    void longBacklog_contextCappedAtWindowPlusThreshold() {
        when(llm.completeWithUsage(any())).thenReturn(Optional.empty());
        rounds(10);   // 20 条
        assertThat(load().recent()).hasSize(8)
                .extracting(LlmGateway.Turn::content).endsWith("答19");
    }

    @Test
    void memoryDisabled_fallsBackToLastTenMessages() {
        props.getMemory().setEnabled(false);
        rounds(8);
        var ctx = load();
        assertThat(ctx.summary()).isNull();
        assertThat(ctx.recent()).hasSize(10).extracting(LlmGateway.Turn::content).startsWith("问6");
        verify(worker, never()).request(any(), any(), any(), any());
    }

    @Test
    void rejectedByExecutor_releasesInflightFlag() {
        Executor rejecting = r -> { throw new RejectedExecutionException("full"); };
        MemoryCompactionWorker w = new MemoryCompactionWorker(messageRepo, summaryRepo, llm, usage, props, rejecting);
        w.request(SESSION, ChatSurface.OPS, ACCOUNT, Role.ADMIN);
        // 标记已释放:换成可执行的线程池后同一会话还能再提交
        ReflectionTestUtils.setField(w, "executor", (Executor) Runnable::run);
        summarizerReturns("运维摘要");
        rounds(4);
        w.request(SESSION, ChatSurface.OPS, ACCOUNT, Role.ADMIN);
        assertThat(stored.getSummary()).isEqualTo("运维摘要");
        assertThat(stored.getSurface()).isEqualTo(ChatSurface.OPS);
    }

    @Test
    void promptInput_truncatesEarliestWhenTooLong() {
        List<ChatMessage> list = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ChatMessage m = ChatMessage.builder().role(MessageRole.USER).content("x".repeat(100) + i).build();
            list.add(m);
        }
        String prompt = MemoryCompactionWorker.buildUserPrompt("旧", list, 250);
        assertThat(prompt).contains("因篇幅省略").contains("x4").doesNotContain("x0\n");
    }

    @Test
    void summaryTruncatedToMaxChars() {
        props.getMemory().setSummaryMaxChars(10);
        summarizerReturns("一二三四五六七八九十十一十二");
        rounds(4);
        load();
        assertThat(stored.getSummary()).hasSize(10);
    }
}
