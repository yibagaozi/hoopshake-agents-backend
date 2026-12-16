package com.cnsportiot.edge.service.impl;

import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.contracts.error.ErrorCode;
import com.cnsportiot.edge.camera.CameraRegistry;
import com.cnsportiot.edge.capture.CaptureManager;
import com.cnsportiot.edge.capture.RecordingManager;
import com.cnsportiot.contracts.id.OccurrenceIds;
import com.cnsportiot.edge.cloudsync.CloudOutbox;
import com.cnsportiot.edge.cloudsync.SessionBatchOrchestrator;
import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.calibration.CalibrationService;
import com.cnsportiot.edge.cv.CvLaunch;
import com.cnsportiot.edge.cv.CvProcessManager;
import com.cnsportiot.edge.domain.SessionMeta;
import com.cnsportiot.edge.domain.enums.SessionState;
import com.cnsportiot.edge.dto.SessionDtos.SessionResponse;
import com.cnsportiot.edge.dto.SessionDtos.StartSessionRequest;
import com.cnsportiot.edge.exception.EdgeErrorCode;
import com.cnsportiot.edge.service.LessonContextService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SessionServiceImpl:状态机 + CV 生命周期。重点回归:上课按课程(人脸库、标定)与课次(直播产物)拉起 CV,
 * 下课停 CV;无课程的纯录制不带课程与课次(用默认 session)。开录与下课向云端登记录制,带上课次。
 */
class SessionServiceImplTest {

    private static final UUID LESSON = UUID.fromString("22222222-0000-0000-0000-000000000001");

    private EdgeProperties props;
    private CameraRegistry registry;
    private CaptureManager captureManager;
    private RecordingManager recordingManager;
    private LessonContextService lessonContextService;
    private SessionBatchOrchestrator batchOrchestrator;
    private CvProcessManager cvProcessManager;
    private CloudOutbox outbox;
    private SessionServiceImpl svc;

    @BeforeEach
    void setup(@TempDir Path root) {
        props = new EdgeProperties();
        props.setDataRoot(root.toString());
        registry = mock(CameraRegistry.class);
        captureManager = mock(CaptureManager.class);
        recordingManager = mock(RecordingManager.class);
        lessonContextService = mock(LessonContextService.class);
        batchOrchestrator = mock(SessionBatchOrchestrator.class);
        cvProcessManager = mock(CvProcessManager.class);
        outbox = mock(CloudOutbox.class);

        when(captureManager.anyRunning()).thenReturn(true);
        when(registry.onlineCamIds()).thenReturn(List.of("cam_01"));
        when(registry.offlineCamIds()).thenReturn(List.of());
        when(registry.all()).thenReturn(List.of());
        when(recordingManager.startSegment(any(), any())).thenReturn(List.of());
        when(recordingManager.aliveByCam()).thenReturn(Map.of());
        when(lessonContextService.context()).thenReturn(Optional.empty());

        // 标定闸:默认放行(mock 的 ensureReady 返回 false 会挡住 CV 启动,
        // 这里显式给 true 以保持既有断言的语义不变)
        CalibrationService calibrationService = mock(CalibrationService.class);
        lenient().when(calibrationService.ensureReady(any())).thenReturn(true);
        svc = new SessionServiceImpl(props, registry, captureManager, recordingManager,
                lessonContextService, JsonMapper.builder().build(), batchOrchestrator, cvProcessManager,
                calibrationService, outbox);
    }

    private StartSessionRequest req() {
        return new StartSessionRequest(LESSON);
    }

    // ---- 录像盘空间 ----

    @Test void start_blockedWhenDiskBelowConfiguredFloor() {
        props.getStorage().setBlockStartFreeGb(1_000_000);   // 远大于任何真实磁盘
        assertThatThrownBy(() -> svc.start(req()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(EdgeErrorCode.DISK_SPACE_LOW);
        verify(recordingManager, never()).startSegment(any(), any());
        verify(cvProcessManager, never()).start(any(CvLaunch.class));
    }

    @Test void start_defaultOnlyWarnsOnLowDisk() {
        props.getStorage().setMinFreeGb(1_000_000);           // 低于告警线:只告警
        svc.start(req());
        verify(recordingManager).startSegment(any(), any());
    }

    // ---- CV 生命周期 ----

    private static LocalDate today() {
        return LocalDate.now(ZoneId.of("Asia/Shanghai"));
    }

    @Test void start_withLesson_launchesCvWithLessonAndTodaysOccurrence() {
        SessionResponse r = svc.start(req());
        ArgumentCaptor<CvLaunch> cap = ArgumentCaptor.forClass(CvLaunch.class);
        verify(cvProcessManager).start(cap.capture());
        assertThat(cap.getValue().lessonId()).isEqualTo(LESSON);                    // 人脸库、标定按课程
        assertThat(cap.getValue().occurrenceId()).isEqualTo(OccurrenceIds.of(LESSON, today()));
        assertThat(cap.getValue().recordingId()).isEqualTo(r.sessionId());
        assertThat(cap.getValue().occurrenceKey("live")).startsWith("occ_");
    }

    @Test void start_noLesson_launchesCvWithoutScope() {
        when(lessonContextService.context()).thenReturn(Optional.empty());
        svc.start(new StartSessionRequest(null));            // 纯录制,无课程
        ArgumentCaptor<CvLaunch> cap = ArgumentCaptor.forClass(CvLaunch.class);
        verify(cvProcessManager).start(cap.capture());
        assertThat(cap.getValue().lessonId()).isNull();
        assertThat(cap.getValue().occurrenceKey("live")).isEqualTo("live");   // → CV 用默认 session
    }

    // ---- 课次与云端登记 ----

    @Test void start_derivesOccurrence_writesMeta_andRegistersWithCloud() {
        SessionResponse r = svc.start(req());

        UUID expected = OccurrenceIds.of(LESSON, today());
        assertThat(r.occurrenceId()).isEqualTo(expected);
        assertThat(r.occurrenceDate()).isEqualTo(today());
        SessionMeta meta = SessionMeta.read(Path.of(r.dataDir())).orElseThrow();
        assertThat(meta.recordingId()).isEqualTo(r.sessionId());
        assertThat(meta.lessonId()).isEqualTo(LESSON);
        assertThat(meta.occurrenceId()).isEqualTo(expected);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> body = ArgumentCaptor.forClass(Map.class);
        verify(outbox).submit(eq(CloudOutbox.Kind.SESSION), eq(r.sessionId()), body.capture());
        assertThat(body.getValue()).containsEntry("status", "CREATED")
                .containsEntry("lessonId", LESSON.toString())
                .containsEntry("occurrenceId", expected.toString())
                .containsEntry("occurrenceDate", today().toString());
    }

    @Test void stop_registersRecordedStatus() {
        SessionResponse r = svc.start(req());
        svc.stop();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> body = ArgumentCaptor.forClass(Map.class);
        verify(outbox, org.mockito.Mockito.times(2)).submit(eq(CloudOutbox.Kind.SESSION), eq(r.sessionId()), body.capture());
        assertThat(body.getAllValues().get(1)).containsEntry("status", "RECORDED");
    }

    @Test void outboxFailure_doesNotBlockRecording() {
        // 登记走待发队列,不做网络调用;即便队列本身出错,也不能挡住开录与下课
        org.mockito.Mockito.doThrow(new RuntimeException("disk full")).when(outbox).submit(any(), any(), any());
        assertThat(svc.start(req()).state()).isEqualTo(SessionState.RECORDING);
        assertThat(svc.stop().state()).isEqualTo(SessionState.ENDED);
    }

    @Test void stop_stopsCv() {
        svc.start(req());
        svc.stop();
        verify(cvProcessManager).stop();
    }

    @Test void start_captureNotRunning_doesNotLaunchCv() {
        when(captureManager.anyRunning()).thenReturn(false);
        assertBusiness(() -> svc.start(req()), EdgeErrorCode.FFMPEG_UNAVAILABLE);
        verify(cvProcessManager, never()).start(any(CvLaunch.class));
    }

    // ---- 状态机 ----

    @Test void start_happyPath_recording() {
        SessionResponse r = svc.start(req());
        assertThat(r.state()).isEqualTo(SessionState.RECORDING);
        assertThat(r.lessonId()).isEqualTo(LESSON);
    }

    @Test void start_whenAlreadyRecording_stateConflict() {
        svc.start(req());
        assertBusiness(() -> svc.start(req()), ErrorCode.STATE_CONFLICT);
    }

    @Test void stop_whenNoSession_stateConflict() {
        assertBusiness(() -> svc.stop(), ErrorCode.STATE_CONFLICT);
    }

    @Test void fullCycle_start_pause_resume_stop() {
        assertThat(svc.start(req()).state()).isEqualTo(SessionState.RECORDING);
        assertThat(svc.pause().state()).isEqualTo(SessionState.PAUSED);
        assertThat(svc.resume().state()).isEqualTo(SessionState.RECORDING);
        assertThat(svc.stop().state()).isEqualTo(SessionState.ENDED);
        verify(cvProcessManager).stop();
    }

    @Test void current_noSessionNoLesson_idle() {
        assertThat(svc.current().state()).isEqualTo(SessionState.IDLE);
    }

    private static void assertBusiness(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, ErrorCode code) {
        assertThatThrownBy(call).isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).errorCode()).isEqualTo(code));
    }

    private static void assertBusiness(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, EdgeErrorCode code) {
        assertThatThrownBy(call).isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).errorCode()).isEqualTo(code));
    }
}
