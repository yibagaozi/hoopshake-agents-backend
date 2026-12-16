package com.cnsportiot.cloud.harness.memory;

import com.cnsportiot.cloud.config.AgentProperties;
import com.cnsportiot.cloud.domain.entity.InstantFeedback;
import com.cnsportiot.cloud.domain.entity.StudentMemory;
import com.cnsportiot.cloud.domain.enums.MemoryKind;
import com.cnsportiot.cloud.domain.enums.MemorySource;
import com.cnsportiot.cloud.domain.enums.MemoryStatus;
import com.cnsportiot.cloud.harness.memory.MemoryDtos.RecalledMemory;
import com.cnsportiot.cloud.harness.memory.MemoryDtos.RememberCommand;
import com.cnsportiot.cloud.repository.InstantFeedbackRepository;
import com.cnsportiot.cloud.repository.StudentMemoryRepository;
import com.cnsportiot.contracts.enums.FeedbackSeverity;
import com.cnsportiot.contracts.error.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 学情记忆:写入去重、衰减召回、弱点的客观归纳与推翻 */
class StudentMemoryServiceTest {

    private static final UUID STU = UUID.fromString("bbbbbbbb-0000-0000-0000-000000000001");
    private static final String CP = "ft.release.elbow";
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-11-04T08:00:00Z");

    private final List<StudentMemory> store = new ArrayList<>();
    private StudentMemoryRepository memoryRepo;
    private InstantFeedbackRepository feedbackRepo;
    private AgentProperties props;
    private StudentMemoryService service;

    @BeforeEach
    void setUp() {
        store.clear();
        memoryRepo = mock(StudentMemoryRepository.class);
        feedbackRepo = mock(InstantFeedbackRepository.class);
        props = new AgentProperties();
        when(memoryRepo.save(any())).thenAnswer(i -> {
            StudentMemory m = i.getArgument(0);
            if (m.getId() == null) {
                ReflectionTestUtils.setField(m, "id", UUID.randomUUID());
                store.add(m);
            }
            return m;
        });
        when(memoryRepo.findByStudentIdAndStatusOrderByLastConfirmedAtDesc(any(), any())).thenAnswer(i ->
                store.stream().filter(m -> m.getStudentId().equals(i.getArgument(0))
                        && m.getStatus() == i.getArgument(1)).toList());
        when(memoryRepo.findByStudentIdAndCheckpointIdAndKindAndStatus(any(), any(), any(), any())).thenAnswer(i ->
                store.stream().filter(m -> m.getStudentId().equals(i.getArgument(0))
                        && i.getArgument(1).equals(m.getCheckpointId()) && m.getKind() == i.getArgument(2)
                        && m.getStatus() == i.getArgument(3)).toList());
        when(memoryRepo.findById(any())).thenAnswer(i ->
                store.stream().filter(m -> m.getId().equals(i.getArgument(0))).findFirst());
        service = new StudentMemoryService(memoryRepo, feedbackRepo, props,
                Clock.fixed(NOW.toInstant(), ZoneOffset.UTC));
    }

    private StudentMemory seed(MemoryKind kind, MemorySource source, double importance, int daysAgo, String checkpoint) {
        StudentMemory m = StudentMemory.builder().studentId(STU).kind(kind).source(source)
                .content(kind + "-" + daysAgo).checkpointId(checkpoint)
                .importance(BigDecimal.valueOf(importance)).status(MemoryStatus.ACTIVE)
                .occurredAt(NOW.minusDays(daysAgo)).lastConfirmedAt(NOW.minusDays(daysAgo)).build();
        return memoryRepo.save(m);
    }

    private static InstantFeedback fb(FeedbackSeverity s, int minutesAgo, String cue) {
        return InstantFeedback.builder().studentId(STU).checkpointId(CP).severity(s).cueText(cue)
                .sessionId(UUID.randomUUID()).occurredAt(NOW.minusMinutes(minutesAgo)).build();
    }

    private void recentFeedback(FeedbackSeverity... latestFirst) {
        List<InstantFeedback> list = new ArrayList<>();
        for (int i = 0; i < latestFirst.length; i++) {
            list.add(fb(latestFirst[i], i, latestFirst[i] == FeedbackSeverity.POSITIVE ? null : "手肘再伸直一点"));
        }
        when(feedbackRepo.findByStudentIdAndCheckpointIdOrderByOccurredAtDesc(eq(STU), eq(CP), any(Pageable.class)))
                .thenAnswer(i -> list.stream().limit(((Pageable) i.getArgument(2)).getPageSize()).toList());
    }

    @Test
    void remember_createsActiveMemory_withDefaults() {
        StudentMemory m = service.remember(new RememberCommand(STU, MemoryKind.INJURY, "  右膝旧伤,避免连续起跳  ",
                null, null, null, MemorySource.TEACHER, UUID.randomUUID()));
        assertThat(m.getContent()).isEqualTo("右膝旧伤,避免连续起跳");
        assertThat(m.getStatus()).isEqualTo(MemoryStatus.ACTIVE);
        assertThat(m.getImportance()).isEqualByComparingTo("0.500");
        assertThat(m.getLastConfirmedAt()).isEqualTo(NOW);
    }

    @Test
    void remember_sameCheckpointWeakness_refreshesInsteadOfDuplicating() {
        StudentMemory old = seed(MemoryKind.WEAKNESS, MemorySource.SYSTEM, 0.4, 20, CP);
        StudentMemory again = service.remember(new RememberCommand(STU, MemoryKind.WEAKNESS, "出手肘伸展不足",
                "free_throw", CP, 0.7, MemorySource.TEACHER, null));
        assertThat(again.getId()).isEqualTo(old.getId());
        assertThat(store).hasSize(1);
        assertThat(again.getLastConfirmedAt()).isEqualTo(NOW);
        assertThat(again.getImportance()).isEqualByComparingTo("0.700");
    }

    @Test
    void remember_rejectsBlankContent() {
        assertThatThrownBy(() -> service.remember(new RememberCommand(STU, MemoryKind.NOTE, "  ",
                null, null, null, MemorySource.STUDENT, null))).isInstanceOf(BusinessException.class);
    }

    @Test
    void recall_ranksByDecayedScore_andDropsBelowThreshold() {
        seed(MemoryKind.NOTE, MemorySource.STUDENT, 0.5, 120, null);       // 早已衰减到阈值以下
        seed(MemoryKind.INJURY, MemorySource.TEACHER, 0.9, 10, null);
        seed(MemoryKind.WEAKNESS, MemorySource.SYSTEM, 0.6, 2, CP);
        List<RecalledMemory> got = service.recall(STU, 5);
        assertThat(got).extracting(RecalledMemory::kind).containsExactly(MemoryKind.INJURY, MemoryKind.WEAKNESS);
        assertThat(got.get(0).score()).isGreaterThan(got.get(1).score());
    }

    @Test
    void recall_respectsLimit_andDisabledSwitch() {
        for (int i = 0; i < 4; i++) {
            seed(MemoryKind.GOAL, MemorySource.TEACHER, 0.8, i, null);
        }
        assertThat(service.recall(STU, 2)).hasSize(2);
        props.getMemory().getLongTerm().setEnabled(false);
        assertThat(service.recall(STU, 2)).isEmpty();
        assertThat(service.promptBlock(STU)).isEmpty();
        assertThat(service.view(STU).note()).contains("未开启");
    }

    @Test
    void promptBlock_listsMemoriesWithSourceAndDate() {
        seed(MemoryKind.INJURY, MemorySource.TEACHER, 0.9, 3, null);
        String block = service.promptBlock(STU);
        assertThat(block).contains("【关于这位学生的已知情况】").contains("[伤病]").contains("教师记录")
                .contains("2026-11-01 确认");
    }

    @Test
    void recurringIssue_acrossSessions_inducesSystemWeakness() {
        when(feedbackRepo.countByStudentIdAndCheckpointIdAndSeverityInAndOccurredAtGreaterThanEqual(
                eq(STU), eq(CP), any(), any())).thenReturn(4L);
        when(feedbackRepo.countDistinctSessionsWithIssue(eq(STU), eq(CP), any(), any())).thenReturn(2L);
        recentFeedback(FeedbackSeverity.MAJOR, FeedbackSeverity.MINOR);

        StudentMemory m = service.noteRecurringIssue(STU, CP, "free_throw").orElseThrow();
        assertThat(m.getKind()).isEqualTo(MemoryKind.WEAKNESS);
        assertThat(m.getSource()).isEqualTo(MemorySource.SYSTEM);
        assertThat(m.getContent()).contains(CP).contains("2 次课").contains("4 次").contains("手肘再伸直一点");
        assertThat(m.getEvidence()).containsKey("induced");

        // 再次出现:只刷新确认时间,不重复建
        service.noteRecurringIssue(STU, CP, "free_throw");
        assertThat(store).hasSize(1);
        assertThat(store.get(0).getEvidence()).containsKey("latest");
    }

    @Test
    void issuesInSingleSession_orTooFew_doNotInduce() {
        when(feedbackRepo.countByStudentIdAndCheckpointIdAndSeverityInAndOccurredAtGreaterThanEqual(
                eq(STU), eq(CP), any(), any())).thenReturn(6L);
        when(feedbackRepo.countDistinctSessionsWithIssue(eq(STU), eq(CP), any(), any())).thenReturn(1L);
        assertThat(service.noteRecurringIssue(STU, CP, null)).isEmpty();

        when(feedbackRepo.countByStudentIdAndCheckpointIdAndSeverityInAndOccurredAtGreaterThanEqual(
                eq(STU), eq(CP), any(), any())).thenReturn(2L);
        assertThat(service.noteRecurringIssue(STU, CP, null)).isEmpty();
        assertThat(store).isEmpty();
    }

    @Test
    void sustainedPositive_supersedesWeakness_withEvidence() {
        StudentMemory w = seed(MemoryKind.WEAKNESS, MemorySource.SYSTEM, 0.6, 5, CP);
        recentFeedback(FeedbackSeverity.POSITIVE, FeedbackSeverity.POSITIVE, FeedbackSeverity.MINOR,
                FeedbackSeverity.POSITIVE, FeedbackSeverity.POSITIVE);

        assertThat(service.supersedeIfResolved(STU, CP)).isEqualTo(1);
        assertThat(w.getStatus()).isEqualTo(MemoryStatus.SUPERSEDED);
        assertThat(w.getSupersededReason()).isEqualTo("最近 5 次测量中 4 次达标");
        assertThat(w.getEvidence()).containsKey("resolvedBy");
        assertThat(service.recall(STU, 5)).isEmpty();
    }

    @Test
    void notEnoughSamples_orLatestNotPositive_orRatioTooLow_keepsWeakness() {
        StudentMemory w = seed(MemoryKind.WEAKNESS, MemorySource.SYSTEM, 0.6, 5, CP);

        recentFeedback(FeedbackSeverity.POSITIVE, FeedbackSeverity.POSITIVE, FeedbackSeverity.POSITIVE);
        assertThat(service.supersedeIfResolved(STU, CP)).isZero();

        recentFeedback(FeedbackSeverity.MAJOR, FeedbackSeverity.POSITIVE, FeedbackSeverity.POSITIVE,
                FeedbackSeverity.POSITIVE, FeedbackSeverity.POSITIVE);
        assertThat(service.supersedeIfResolved(STU, CP)).isZero();

        recentFeedback(FeedbackSeverity.POSITIVE, FeedbackSeverity.MINOR, FeedbackSeverity.MAJOR,
                FeedbackSeverity.POSITIVE, FeedbackSeverity.POSITIVE);
        assertThat(service.supersedeIfResolved(STU, CP)).isZero();
        assertThat(w.getStatus()).isEqualTo(MemoryStatus.ACTIVE);
    }

    @Test
    void noActiveWeakness_skipsFeedbackQuery_andRevokeIsIdempotent() {
        assertThat(service.supersedeIfResolved(STU, CP)).isZero();
        verify(feedbackRepo, never()).findByStudentIdAndCheckpointIdOrderByOccurredAtDesc(any(), anyString(), any());

        StudentMemory m = seed(MemoryKind.NOTE, MemorySource.STUDENT, 0.5, 0, null);
        service.revoke(m.getId(), "录入错误");
        service.revoke(m.getId(), "再次撤销");
        assertThat(m.getStatus()).isEqualTo(MemoryStatus.REVOKED);
        assertThat(m.getSupersededReason()).isEqualTo("录入错误");
    }
}
