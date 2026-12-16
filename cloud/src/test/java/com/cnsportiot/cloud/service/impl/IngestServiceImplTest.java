package com.cnsportiot.cloud.service.impl;

import com.cnsportiot.cloud.harness.memory.StudentMemoryService;
import com.cnsportiot.cloud.schedule.OccurrenceService;

import com.cnsportiot.cloud.domain.entity.ActionClip;
import com.cnsportiot.cloud.domain.entity.FaceIdentityBinding;
import com.cnsportiot.cloud.domain.entity.InstantFeedback;
import com.cnsportiot.cloud.domain.entity.Lesson;
import com.cnsportiot.cloud.domain.entity.LessonOccurrence;
import com.cnsportiot.cloud.domain.entity.ReidGallery;
import com.cnsportiot.cloud.domain.enums.LessonStatus;
import com.cnsportiot.cloud.domain.enums.OccurrenceOrigin;
import com.cnsportiot.cloud.domain.enums.OccurrenceStatus;
import com.cnsportiot.contracts.id.OccurrenceIds;
import com.cnsportiot.cloud.domain.entity.SessionAggregate;
import com.cnsportiot.cloud.domain.entity.Student;
import com.cnsportiot.cloud.domain.entity.TrainingSession;
import com.cnsportiot.cloud.dto.request.IngestRequests.*;
import com.cnsportiot.cloud.dto.response.IngestDtos.*;
import com.cnsportiot.cloud.repository.*;
import com.cnsportiot.contracts.enums.GalleryStatus;
import com.cnsportiot.contracts.enums.SessionStatus;
import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.contracts.error.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import com.cnsportiot.contracts.enums.FeedbackSeverity;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.anyInt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** IngestServiceImpl 单测:会话状态只进不退、批量入库幂等/去重/拒绝、gallery 换代、名单拉取。 */
class IngestServiceImplTest {

    private static final UUID SESSION = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001");
    private static final UUID STU_A = UUID.fromString("bbbbbbbb-0000-0000-0000-00000000000a");
    private static final UUID STU_B = UUID.fromString("bbbbbbbb-0000-0000-0000-00000000000b");
    private static final UUID LESSON = UUID.fromString("cccccccc-0000-0000-0000-000000000001");
    private static final LocalDate DAY = LocalDate.of(2026, 10, 14);
    private static final UUID OCCURRENCE = OccurrenceIds.of(LESSON, DAY);

    private TrainingSessionRepository sessionRepo;
    private ActionClipRepository clipRepo;
    private InstantFeedbackRepository feedbackRepo;
    private ReidGalleryRepository galleryRepo;
    private FaceIdentityBindingRepository faceBindingRepo;
    private StudentRepository studentRepo;
    private LessonEnrollmentRepository enrollmentRepo;
    private SessionAggregateRepository aggRepo;
    private StudentMemoryService memoryService;
    private LessonRepository lessonRepo;
    private OccurrenceService occurrenceService;
    private IngestServiceImpl ingest;

    @BeforeEach
    void setup() {
        sessionRepo = mock(TrainingSessionRepository.class);
        clipRepo = mock(ActionClipRepository.class);
        feedbackRepo = mock(InstantFeedbackRepository.class);
        galleryRepo = mock(ReidGalleryRepository.class);
        faceBindingRepo = mock(FaceIdentityBindingRepository.class);
        studentRepo = mock(StudentRepository.class);
        enrollmentRepo = mock(LessonEnrollmentRepository.class);
        aggRepo = mock(SessionAggregateRepository.class);
        memoryService = mock(StudentMemoryService.class);
        lessonRepo = mock(LessonRepository.class);
        occurrenceService = mock(OccurrenceService.class);
        ingest = new IngestServiceImpl(sessionRepo, clipRepo, feedbackRepo, galleryRepo, faceBindingRepo,
                studentRepo, enrollmentRepo, aggRepo, memoryService, lessonRepo, occurrenceService);
    }

    // ================= upsertSession(状态只进不退)=================

    @Test void upsertSession_new_insertsWithGivenIdAsPrimaryKey() {
        TrainingSession shell = TrainingSession.builder().lessonId(LESSON).occurrenceId(OCCURRENCE)
                .status(SessionStatus.CREATED).build();
        when(sessionRepo.findById(SESSION)).thenReturn(Optional.empty(), Optional.of(shell));
        when(sessionRepo.insertShell(SESSION, LESSON, OCCURRENCE, "CREATED")).thenReturn(1);
        Lesson lesson = lesson(LessonStatus.PLANNED);
        when(lessonRepo.findById(LESSON)).thenReturn(Optional.of(lesson));
        when(occurrenceService.recordingDate(any(), any())).thenReturn(DAY);
        when(occurrenceService.resolveForRecording(lesson, null, DAY, null)).thenReturn(occurrence());
        var req = new UpsertSessionRequest(LESSON, SessionStatus.CREATED, null, null, "D:/sessions/x", null,
                null, null, null, null, null);

        IngestAckResponse ack = ingest.upsertSession(SESSION, req);

        assertThat(ack.applied()).isTrue();
        assertThat(ack.duplicated()).isFalse();
        assertThat(ack.currentStatus()).isEqualTo(SessionStatus.CREATED);
        // 主键用边缘端给的录制 id,先原生插入再补字段
        verify(sessionRepo).insertShell(SESSION, LESSON, OCCURRENCE, "CREATED");
        verify(sessionRepo).save(shell);
        assertThat(shell.getDataDir()).isEqualTo("D:/sessions/x");
        verify(occurrenceService).onRecordingStatus(OCCURRENCE, SessionStatus.CREATED);
        verify(lessonRepo).updateLessonStatus(LESSON, LessonStatus.ONGOING);   // 第一段录制让课程进入进行中
    }

    // 同一录制的两条首报并发:插入冲突的一方按已存在处理,状态只进不退
    @Test void upsertSession_concurrentFirstReport_fallsBackToUpdate() {
        TrainingSession other = TrainingSession.builder().lessonId(null).status(SessionStatus.CREATED).build();
        when(sessionRepo.findById(SESSION)).thenReturn(Optional.empty(), Optional.of(other));
        when(sessionRepo.insertShell(any(), any(), any(), any())).thenReturn(0);
        var req = new UpsertSessionRequest(null, SessionStatus.RECORDED, null, null, null, null,
                null, null, null, null, null);

        IngestAckResponse ack = ingest.upsertSession(SESSION, req);

        assertThat(ack.applied()).isTrue();
        assertThat(other.getStatus()).isEqualTo(SessionStatus.RECORDED);
    }

    // ================= upsertSession:三类 id 不得串用 =================

    @Test void upsertSession_lessonIdEqualsSessionId_rejected() {
        when(sessionRepo.findById(LESSON)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> ingest.upsertSession(LESSON, upsertReq(SessionStatus.CREATED)))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.PARAM_INVALID);
                    assertThat(ex.getMessage()).contains("录制 id 与课程 id 相同");
                });
        verify(sessionRepo, never()).save(any());
    }

    @Test void upsertSession_occurrenceIdEqualsSessionId_rejected() {
        when(sessionRepo.findById(SESSION)).thenReturn(Optional.empty());
        var req = new UpsertSessionRequest(LESSON, SessionStatus.CREATED, null, null, null, null, null, null, null,
                SESSION, null);

        assertThatThrownBy(() -> ingest.upsertSession(SESSION, req))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getMessage()).contains("录制 id 填进了课次字段"));
        verify(sessionRepo, never()).save(any());
    }

    @Test void upsertSession_lessonIdIsActuallyARecording_rejectedWithHint() {
        UUID otherRecording = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000099");
        when(sessionRepo.findById(SESSION)).thenReturn(Optional.empty());
        when(lessonRepo.findById(otherRecording)).thenReturn(Optional.empty());
        when(sessionRepo.existsById(otherRecording)).thenReturn(true);
        var req = new UpsertSessionRequest(otherRecording, SessionStatus.CREATED, null, null, null, null, null,
                null, null, null, null);

        assertThatThrownBy(() -> ingest.upsertSession(SESSION, req))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getMessage()).contains("是一段录制的 id,不是课程 id"));
        verify(sessionRepo, never()).save(any());
    }

    @Test void upsertSession_unknownLesson_notFound() {
        when(sessionRepo.findById(SESSION)).thenReturn(Optional.empty());
        when(lessonRepo.findById(LESSON)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> ingest.upsertSession(SESSION, upsertReq(SessionStatus.CREATED)))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    @Test void upsertSession_mismatchedOccurrence_rejectedBeforeAnyWrite() {
        UUID wrong = UUID.fromString("dddddddd-0000-0000-0000-000000000001");
        when(sessionRepo.findById(SESSION)).thenReturn(Optional.empty());
        when(lessonRepo.findById(LESSON)).thenReturn(Optional.of(lesson(LessonStatus.ONGOING)));
        when(occurrenceService.recordingDate(any(), any())).thenReturn(DAY);
        when(occurrenceService.verifyClaimedOccurrence(LESSON, wrong, DAY))
                .thenThrow(new BusinessException(ErrorCode.PARAM_INVALID, "课次 id 与课程、日期不匹配"));
        var req = new UpsertSessionRequest(LESSON, SessionStatus.CREATED, null, null, null, null, null, null, null,
                wrong, DAY);

        assertThatThrownBy(() -> ingest.upsertSession(SESSION, req)).isInstanceOf(BusinessException.class);
        verify(occurrenceService, never()).resolveForRecording(any(), any(), any(), any());
        verify(sessionRepo, never()).save(any());
    }

    @Test void upsertSession_legacyRecording_linkedEvenWhenStatusDoesNotAdvance() {
        TrainingSession existing = TrainingSession.builder().lessonId(LESSON).status(SessionStatus.SCORED).build();
        when(sessionRepo.findById(SESSION)).thenReturn(Optional.of(existing));
        Lesson lesson = lesson(LessonStatus.ONGOING);
        when(lessonRepo.findById(LESSON)).thenReturn(Optional.of(lesson));
        when(occurrenceService.recordingDate(any(), any())).thenReturn(DAY);
        when(occurrenceService.resolveForRecording(lesson, null, DAY, null)).thenReturn(occurrence());

        IngestAckResponse ack = ingest.upsertSession(SESSION, upsertReq(SessionStatus.RECORDED));

        assertThat(ack.duplicated()).isTrue();
        assertThat(existing.getOccurrenceId()).isEqualTo(OCCURRENCE);
        verify(sessionRepo).save(existing);
    }

    @Test void upsertSession_laterReportWithDifferentLesson_keepsFirstOwner() {
        UUID otherLesson = UUID.fromString("cccccccc-0000-0000-0000-000000000002");
        TrainingSession existing = TrainingSession.builder().lessonId(LESSON).occurrenceId(OCCURRENCE)
                .status(SessionStatus.RECORDED).build();
        when(sessionRepo.findById(SESSION)).thenReturn(Optional.of(existing));
        var req = new UpsertSessionRequest(otherLesson, SessionStatus.SCORED, null, null, null, null, null, null,
                null, null, null);

        ingest.upsertSession(SESSION, req);

        assertThat(existing.getLessonId()).isEqualTo(LESSON);
        assertThat(existing.getStatus()).isEqualTo(SessionStatus.SCORED);
        verify(occurrenceService).onRecordingStatus(OCCURRENCE, SessionStatus.SCORED);
    }

    @Test void upsertSession_advance_updatesStatus() {
        TrainingSession existing = mock(TrainingSession.class);
        when(existing.getStatus()).thenReturn(SessionStatus.RECORDED);
        when(sessionRepo.findById(SESSION)).thenReturn(Optional.of(existing));

        IngestAckResponse ack = ingest.upsertSession(SESSION, upsertReq(SessionStatus.SCORED));

        assertThat(ack.applied()).isTrue();
        assertThat(ack.duplicated()).isFalse();
        assertThat(ack.currentStatus()).isEqualTo(SessionStatus.SCORED);
        verify(existing).setStatus(SessionStatus.SCORED);
        verify(sessionRepo).save(existing);
    }

    @Test void upsertSession_sameStatus_ignoredIdempotent() {
        TrainingSession existing = mock(TrainingSession.class);
        when(existing.getStatus()).thenReturn(SessionStatus.SCORED);
        when(sessionRepo.findById(SESSION)).thenReturn(Optional.of(existing));

        IngestAckResponse ack = ingest.upsertSession(SESSION, upsertReq(SessionStatus.SCORED));

        assertThat(ack.applied()).isFalse();
        assertThat(ack.duplicated()).isTrue();
        assertThat(ack.currentStatus()).isEqualTo(SessionStatus.SCORED);
        verify(existing, never()).setStatus(any());
        verify(sessionRepo, never()).save(any());
    }

    @Test void upsertSession_regression_ignored() {
        TrainingSession existing = mock(TrainingSession.class);
        when(existing.getStatus()).thenReturn(SessionStatus.SCORED);
        when(sessionRepo.findById(SESSION)).thenReturn(Optional.of(existing));

        IngestAckResponse ack = ingest.upsertSession(SESSION, upsertReq(SessionStatus.RECORDED));   // 回退

        assertThat(ack.applied()).isFalse();
        assertThat(ack.duplicated()).isTrue();
        assertThat(ack.currentStatus()).isEqualTo(SessionStatus.SCORED);   // 保持较高状态
        verify(sessionRepo, never()).save(any());
    }

    // ================= ingestActionClips =================

    @Test void ingestActionClips_mixOfDuplicateAcceptDivRejected() {
        // item0 已存在→duplicated;item1 save ok→accepted;item2 save 抛 DIV→duplicated;item3 save 抛其它→rejected
        when(clipRepo.existsBySessionIdAndStudentIdAndClipIndex(SESSION, STU_A, 0)).thenReturn(true);
        when(clipRepo.existsBySessionIdAndStudentIdAndClipIndex(eq(SESSION), any(), eq(1))).thenReturn(false);
        when(clipRepo.existsBySessionIdAndStudentIdAndClipIndex(eq(SESSION), any(), eq(2))).thenReturn(false);
        when(clipRepo.existsBySessionIdAndStudentIdAndClipIndex(eq(SESSION), any(), eq(3))).thenReturn(false);
        when(clipRepo.save(any()))
                .thenAnswer(i -> i.getArgument(0))                              // item1 ok
                .thenThrow(new DataIntegrityViolationException("dup"))          // item2
                .thenThrow(new RuntimeException("bad json"));                   // item3

        ActionClipBatchRequest req = new ActionClipBatchRequest(SESSION, List.of(
                clip(STU_A, 0), clip(STU_A, 1), clip(STU_A, 2), clip(STU_A, 3)));

        BatchAckResponse ack = ingest.ingestActionClips(req);
        assertThat(ack.accepted()).isEqualTo(1);
        assertThat(ack.duplicated()).isEqualTo(2);   // 预检命中 1 + DIV 1
        assertThat(ack.rejected()).hasSize(1);
        assertThat(ack.rejected().get(0).eventId()).isEqualTo(STU_A + "#3");
    }

    @Test void ingestActionClips_derivesSessionAggregate_meanAnglesAndFgPct() {
        when(clipRepo.existsBySessionIdAndStudentIdAndClipIndex(any(), any(), anyInt())).thenReturn(false);
        when(clipRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        // 派生阶段读回:两条 free_throw,右肘 150/170,一中一不中,同源 triangulated_3d
        ActionClip c0 = clipEntity(0, "free_throw", 150.0, true);
        ActionClip c1 = clipEntity(1, "free_throw", 170.0, false);
        when(clipRepo.findBySessionIdAndStudentIdOrderByClipIndex(SESSION, STU_A)).thenReturn(List.of(c0, c1));
        when(aggRepo.findBySessionIdAndStudentIdAndActionType(SESSION, STU_A, "free_throw"))
                .thenReturn(Optional.empty());
        ArgumentCaptor<SessionAggregate> cap = ArgumentCaptor.forClass(SessionAggregate.class);
        when(aggRepo.save(cap.capture())).thenAnswer(i -> i.getArgument(0));

        ingest.ingestActionClips(new ActionClipBatchRequest(SESSION, List.of(
                clipItem(STU_A, 0, "free_throw"), clipItem(STU_A, 1, "free_throw"))));

        Map<String, Object> stats = cap.getValue().getStats();
        assertThat(stats.get("fg_pct")).isEqualTo(0.5);
        assertThat(stats.get("release_sample_count")).isEqualTo(2);
        assertThat(stats.get("angles_source")).isEqualTo("triangulated_3d");
        @SuppressWarnings("unchecked")
        Map<String, Object> mra = (Map<String, Object>) stats.get("mean_release_angles");
        assertThat(((Number) mra.get("right_elbow")).doubleValue()).isEqualTo(160.0);
    }

    @Test void ingestActionClips_resolvesByStudentNo_savesWithResolvedId() {
        Student s = mock(Student.class);
        when(s.getId()).thenReturn(STU_A);
        when(studentRepo.findByStudentNo("2021001")).thenReturn(Optional.of(s));
        when(clipRepo.existsBySessionIdAndStudentIdAndClipIndex(SESSION, STU_A, 0)).thenReturn(false);
        ArgumentCaptor<ActionClip> cap = ArgumentCaptor.forClass(ActionClip.class);
        when(clipRepo.save(cap.capture())).thenAnswer(i -> i.getArgument(0));

        BatchAckResponse ack = ingest.ingestActionClips(new ActionClipBatchRequest(
                SESSION, List.of(clipByNo("2021001", 0, "layup"))));

        assertThat(ack.accepted()).isEqualTo(1);
        assertThat(cap.getValue().getStudentId()).isEqualTo(STU_A);   // 学号→UUID 已解析
    }

    @Test void ingestActionClips_unresolvableStudentNo_rejectedNotSaved() {
        when(studentRepo.findByStudentNo("nope")).thenReturn(Optional.empty());

        BatchAckResponse ack = ingest.ingestActionClips(new ActionClipBatchRequest(
                SESSION, List.of(clipByNo("nope", 0, "layup"))));

        assertThat(ack.accepted()).isZero();
        assertThat(ack.rejected()).extracting(RejectedItem::eventId).containsExactly("nope#0");
        verify(clipRepo, never()).save(any());
    }

    @Test void ingestActionClips_studentIdTakesPrecedence_noStudentNoLookup() {
        when(clipRepo.existsBySessionIdAndStudentIdAndClipIndex(SESSION, STU_A, 0)).thenReturn(false);
        when(clipRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        // 同时给 studentId 和 studentNo:studentId 优先,不应查学号
        var item = new ActionClipBatchRequest.ClipItem(
                STU_A, 0, "layup", BigDecimal.ZERO, BigDecimal.TEN,
                null, null, null, null, null, null, null, null, "2021001");

        BatchAckResponse ack = ingest.ingestActionClips(new ActionClipBatchRequest(SESSION, List.of(item)));

        assertThat(ack.accepted()).isEqualTo(1);
        verify(studentRepo, never()).findByStudentNo(any());
    }

    // ================= ingestFeedback =================

    @Test void ingestFeedback_dedupByEventId_andDivDuplicated() {
        when(feedbackRepo.existsByEventId("e0")).thenReturn(true);          // 预检重复
        when(feedbackRepo.existsByEventId("e1")).thenReturn(false);
        when(feedbackRepo.existsByEventId("e2")).thenReturn(false);
        when(feedbackRepo.save(any()))
                .thenAnswer(i -> i.getArgument(0))                          // e1 ok
                .thenThrow(new DataIntegrityViolationException("dup"));     // e2

        InstantFeedbackBatchRequest req = new InstantFeedbackBatchRequest(SESSION, List.of(
                fb("e0"), fb("e1"), fb("e2")));

        BatchAckResponse ack = ingest.ingestFeedback(req);
        assertThat(ack.accepted()).isEqualTo(1);
        assertThat(ack.duplicated()).isEqualTo(2);
        assertThat(ack.rejected()).isEmpty();
    }

    @Test void ingestFeedback_resolvesByStudentNo_savesWithResolvedId() {
        Student s = mock(Student.class);
        when(s.getId()).thenReturn(STU_A);
        when(studentRepo.findByStudentNo("2021001")).thenReturn(Optional.of(s));
        when(feedbackRepo.existsByEventId("e1")).thenReturn(false);
        ArgumentCaptor<InstantFeedback> cap = ArgumentCaptor.forClass(InstantFeedback.class);
        when(feedbackRepo.save(cap.capture())).thenAnswer(i -> i.getArgument(0));

        BatchAckResponse ack = ingest.ingestFeedback(new InstantFeedbackBatchRequest(
                SESSION, List.of(fbByNo("e1", "2021001"))));

        assertThat(ack.accepted()).isEqualTo(1);
        assertThat(cap.getValue().getStudentId()).isEqualTo(STU_A);
    }

    @Test void ingestFeedback_genericError_rejectedWithEventId() {
        when(feedbackRepo.existsByEventId(any())).thenReturn(false);
        when(feedbackRepo.save(any())).thenThrow(new RuntimeException("boom"));

        BatchAckResponse ack = ingest.ingestFeedback(
                new InstantFeedbackBatchRequest(SESSION, List.of(fb("e9"))));
        assertThat(ack.accepted()).isZero();
        assertThat(ack.rejected()).extracting(RejectedItem::eventId).containsExactly("e9");
    }

    @Test void ingestFeedback_revalidatesMemory_oncePerStudentCheckpoint_andNeverFailsTheBatch() {
        when(feedbackRepo.existsByEventId(any())).thenReturn(false);
        when(feedbackRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(memoryService.noteRecurringIssue(any(), any(), any())).thenThrow(new IllegalStateException("db down"));

        BatchAckResponse ack = ingest.ingestFeedback(new InstantFeedbackBatchRequest(SESSION, List.of(
                fbSev("p1", FeedbackSeverity.POSITIVE), fbSev("p2", FeedbackSeverity.POSITIVE),
                fbSev("m1", FeedbackSeverity.MAJOR), fbSev("m2", FeedbackSeverity.MINOR),
                fbSev("n1", null))));

        assertThat(ack.accepted()).isEqualTo(5);
        assertThat(ack.rejected()).isEmpty();
        // 无事务上下文时立即执行;同一(学生, 检查点)每类只查一次
        verify(memoryService, times(1)).supersedeIfResolved(STU_A, "cp1");
        verify(memoryService, times(1)).noteRecurringIssue(STU_A, "cp1", "layup");
    }

    // ================= registerGallery =================

    @Test void registerGallery_supersedesOldActive_andDefaultsVersionTo1() {
        ReidGallery old = mock(ReidGallery.class);
        when(galleryRepo.findByStudentIdAndStatus(STU_A, GalleryStatus.ACTIVE)).thenReturn(Optional.of(old));
        when(galleryRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        Student s = mock(Student.class);
        when(studentRepo.findById(STU_A)).thenReturn(Optional.of(s));

        RegisterGalleryRequest req = new RegisterGalleryRequest(
                STU_A, null, "s3://g", null, null, null, null, 10, null, null, null);

        GalleryRegisteredResponse r = ingest.registerGallery(req);
        assertThat(r.studentId()).isEqualTo(STU_A);
        assertThat(r.version()).isEqualTo(1);                 // null → 1
        verify(old).setStatus(GalleryStatus.SUPERSEDED);
        verify(galleryRepo).save(old);                        // 旧的换代落库
        verify(s).setActiveGalleryId(any());                  // student 指向新 gallery
    }

    @Test void registerGallery_noOldActive_stillRegisters() {
        when(galleryRepo.findByStudentIdAndStatus(STU_A, GalleryStatus.ACTIVE)).thenReturn(Optional.empty());
        when(galleryRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        when(studentRepo.findById(STU_A)).thenReturn(Optional.empty());   // student 不存在也不炸

        GalleryRegisteredResponse r = ingest.registerGallery(new RegisterGalleryRequest(
                STU_A, 3, "s3://g", null, null, null, null, null, null, null, null));
        assertThat(r.version()).isEqualTo(3);
    }

    @Test void syncFaceBinding_createsGlobalIdToStudentMapping() {
        Student student = mock(Student.class);
        when(student.getId()).thenReturn(STU_A);
        when(student.getStudentNo()).thenReturn("2021001");
        when(studentRepo.findById(STU_A)).thenReturn(Optional.of(student));
        when(faceBindingRepo.findByGlobalId("stu_global_01")).thenReturn(Optional.empty());
        when(faceBindingRepo.findByStudentId(STU_A)).thenReturn(Optional.empty());
        ArgumentCaptor<FaceIdentityBinding> cap = ArgumentCaptor.forClass(FaceIdentityBinding.class);
        when(faceBindingRepo.save(cap.capture())).thenAnswer(i -> i.getArgument(0));

        FaceBindingSyncedResponse r = ingest.syncFaceBinding(new SyncFaceBindingRequest(
                STU_A, "2021001", "stu_global_01", "stu_00", LESSON, "edge-01", null));

        assertThat(r.studentId()).isEqualTo(STU_A);
        assertThat(r.globalId()).isEqualTo("stu_global_01");
        assertThat(cap.getValue().getStudentNo()).isEqualTo("2021001");
        assertThat(cap.getValue().getLocalId()).isEqualTo("stu_00");
    }

    @Test void syncFaceBinding_rebindsSameStudentToNewGlobalId() {
        Student student = mock(Student.class);
        when(student.getId()).thenReturn(STU_A);
        when(student.getStudentNo()).thenReturn("2021001");
        when(studentRepo.findById(STU_A)).thenReturn(Optional.of(student));
        FaceIdentityBinding old = mock(FaceIdentityBinding.class);
        when(faceBindingRepo.findByGlobalId("stu_global_02")).thenReturn(Optional.empty());
        when(faceBindingRepo.findByStudentId(STU_A)).thenReturn(Optional.of(old));
        when(faceBindingRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        ingest.syncFaceBinding(new SyncFaceBindingRequest(
                STU_A, "2021001", "stu_global_02", "stu_00", LESSON, "edge-01", null));

        verify(old).setGlobalId("stu_global_02");
        verify(old).setLocalId("stu_00");
    }

    @Test void syncFaceBinding_rejectsGlobalIdOwnedByAnotherStudent() {
        Student student = mock(Student.class);
        when(student.getId()).thenReturn(STU_A);
        when(student.getStudentNo()).thenReturn("2021001");
        when(studentRepo.findById(STU_A)).thenReturn(Optional.of(student));
        FaceIdentityBinding other = mock(FaceIdentityBinding.class);
        when(other.getStudentId()).thenReturn(STU_B);
        when(faceBindingRepo.findByGlobalId("stu_global_03")).thenReturn(Optional.of(other));

        assertThatThrownBy(() -> ingest.syncFaceBinding(new SyncFaceBindingRequest(
                STU_A, "2021001", "stu_global_03", "stu_00", LESSON, "edge-01", null)))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).errorCode()).isEqualTo(ErrorCode.STATE_CONFLICT));
    }

    // ================= pullGallery =================

    @Test void pullGallery_nullLessonId_paramInvalid() {
        assertThatThrownBy(() -> ingest.pullGallery(null))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).errorCode()).isEqualTo(ErrorCode.PARAM_INVALID));
    }

    @Test void pullGallery_noEnrollment_emptyStudents() {
        when(enrollmentRepo.findStudentIdsByLessonId(LESSON)).thenReturn(List.of());
        GalleryPullResponse r = ingest.pullGallery(LESSON);
        assertThat(r.lessonId()).isEqualTo(LESSON);
        assertThat(r.students()).isEmpty();
    }

    @Test void pullGallery_mapsGalleryRefWhenPresent_nullWhenAbsent() {
        when(enrollmentRepo.findStudentIdsByLessonId(LESSON)).thenReturn(List.of(STU_A, STU_B));
        when(studentRepo.findRosterRefsByStudentIdIn(any())).thenReturn(List.of(
                rosterRef(STU_A, "2021001", "张三"),
                rosterRef(STU_B, "2021002", "李四")));
        ReidGallery ga = mock(ReidGallery.class);
        when(ga.getStudentId()).thenReturn(STU_A);
        when(galleryRepo.findByStudentIdInAndStatus(any(), eq(GalleryStatus.ACTIVE))).thenReturn(List.of(ga));
        FaceIdentityBinding bound = mock(FaceIdentityBinding.class);
        when(bound.getStudentId()).thenReturn(STU_B);
        when(faceBindingRepo.findByStudentIdIn(any())).thenReturn(List.of(bound));

        GalleryPullResponse r = ingest.pullGallery(LESSON);
        assertThat(r.students()).hasSize(2);
        assertThat(r.students().get(0).gallery()).isNotNull();   // STU_A 有 active gallery
        assertThat(r.students().get(1).gallery()).isNull();      // STU_B 无
        assertThat(r.students().get(0).displayName()).isEqualTo("张三");  // 不再回落学号
        assertThat(r.students().get(1).faceBound()).isTrue();    // 绑定状态可下发
    }

    @Test void pullGallery_skipsMissingStudent() {
        when(enrollmentRepo.findStudentIdsByLessonId(LESSON)).thenReturn(List.of(STU_A));
        when(studentRepo.findRosterRefsByStudentIdIn(any())).thenReturn(List.of());   // 名单里但档案缺失
        when(galleryRepo.findByStudentIdInAndStatus(any(), any())).thenReturn(List.of());
        when(faceBindingRepo.findByStudentIdIn(any())).thenReturn(List.of());

        GalleryPullResponse r = ingest.pullGallery(LESSON);
        assertThat(r.students()).isEmpty();
    }

    // ================= helpers =================

    private static StudentRepository.RosterRef rosterRef(UUID id, String no, String name) {
        return new StudentRepository.RosterRef() {
            @Override public UUID getStudentId() { return id; }
            @Override public String getStudentNo() { return no; }
            @Override public String getDisplayName() { return name; }
            @Override public com.cnsportiot.contracts.enums.DominantHand getDominantHand() { return null; }
        };
    }

    private static Lesson lesson(LessonStatus status) {
        Lesson l = Lesson.builder().teacherId(UUID.randomUUID()).title("周三篮球").status(status).build();
        org.springframework.test.util.ReflectionTestUtils.setField(l, "id", LESSON);
        return l;
    }

    private static LessonOccurrence occurrence() {
        return LessonOccurrence.builder().id(OCCURRENCE).lessonId(LESSON).occurrenceDate(DAY)
                .status(OccurrenceStatus.SCHEDULED).origin(OccurrenceOrigin.RULE).build();
    }

    private UpsertSessionRequest upsertReq(SessionStatus status) {
        return new UpsertSessionRequest(LESSON, status, null, null, null, null, null, null, null, null, null);
    }

    @Test void ingestActionClips_replaceExisting_dropsLiveClipsAndAggregates_thenInserts() {
        when(clipRepo.deleteBySessionId(SESSION)).thenReturn(4);
        when(clipRepo.save(any())).thenAnswer(i -> i.getArgument(0));

        BatchAckResponse ack = ingest.ingestActionClips(new ActionClipBatchRequest(SESSION,
                List.of(clip(STU_A, 0), clip(STU_A, 1)), true));

        assertThat(ack.accepted()).isEqualTo(2);
        // 只删一次,且在写入之前
        org.mockito.InOrder order = inOrder(clipRepo, aggRepo);
        order.verify(clipRepo).deleteBySessionId(SESSION);
        order.verify(aggRepo).deleteBySessionId(SESSION);
        order.verify(clipRepo, times(2)).save(any());
    }

    @Test void ingestActionClips_replaceExisting_keepsOldData_whenNothingInBatchIsAttributable() {
        // 一批全是无法归属的片段:不能把直播期间落的数据清空却什么也没写进去
        BatchAckResponse ack = ingest.ingestActionClips(new ActionClipBatchRequest(SESSION,
                List.of(clip(null, 0)), true));

        assertThat(ack.rejected()).hasSize(1);
        verify(clipRepo, never()).deleteBySessionId(any());
        verify(aggRepo, never()).deleteBySessionId(any());
    }

    @Test void ingestActionClips_withoutReplace_neverDeletes() {
        when(clipRepo.save(any())).thenAnswer(i -> i.getArgument(0));
        ingest.ingestActionClips(new ActionClipBatchRequest(SESSION, List.of(clip(STU_A, 0))));
        verify(clipRepo, never()).deleteBySessionId(any());
    }

    private ActionClipBatchRequest.ClipItem clip(UUID studentId, int idx) {
        return new ActionClipBatchRequest.ClipItem(
                studentId, idx, "layup", BigDecimal.ZERO, BigDecimal.TEN,
                null, null, null, null, null, null, null, null);
    }

    private ActionClipBatchRequest.ClipItem clipItem(UUID studentId, int idx, String action) {
        return new ActionClipBatchRequest.ClipItem(
                studentId, idx, action, BigDecimal.ZERO, BigDecimal.TEN,
                null, null, null, null, null, null, null, null);
    }

    private ActionClip clipEntity(int idx, String action, double rightElbow, boolean made) {
        return ActionClip.builder()
                .sessionId(SESSION).studentId(STU_A).clipIndex(idx).actionType(action)
                .startMs(BigDecimal.ZERO).endMs(BigDecimal.TEN).shotMade(made)
                .score(Map.of("release_angles", Map.of("right_elbow", rightElbow),
                        "angles_source", "triangulated_3d"))
                .build();
    }

    private InstantFeedbackBatchRequest.Item fb(String eventId) {
        return new InstantFeedbackBatchRequest.Item(
                eventId, STU_A, OffsetDateTime.now(), null, "layup", "cp1",
                null, "抬肘", null, null, null);
    }

    /** 仅学号、无 studentId 的片段(走服务端学号解析)。 */
    private ActionClipBatchRequest.ClipItem clipByNo(String studentNo, int idx, String action) {
        return new ActionClipBatchRequest.ClipItem(
                null, idx, action, BigDecimal.ZERO, BigDecimal.TEN,
                null, null, null, null, null, null, null, null, studentNo);
    }

    /** 仅学号、无 studentId 的反馈(走服务端学号解析)。 */
    private InstantFeedbackBatchRequest.Item fbSev(String eventId, FeedbackSeverity severity) {
        return new InstantFeedbackBatchRequest.Item(
                eventId, STU_A, OffsetDateTime.now(), null, "layup", "cp1",
                severity, "抬肘", null, null, null);
    }

    private InstantFeedbackBatchRequest.Item fbByNo(String eventId, String studentNo) {
        return new InstantFeedbackBatchRequest.Item(
                eventId, null, OffsetDateTime.now(), null, "layup", "cp1",
                null, "抬肘", null, null, null, studentNo);
    }
}
