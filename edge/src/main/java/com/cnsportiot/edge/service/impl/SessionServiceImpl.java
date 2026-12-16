package com.cnsportiot.edge.service.impl;

import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.contracts.error.ErrorCode;
import com.cnsportiot.contracts.id.OccurrenceIds;
import com.cnsportiot.contracts.id.TypedKeys;
import com.cnsportiot.edge.service.LessonContextService;
import com.cnsportiot.edge.camera.CameraRegistry;
import com.cnsportiot.edge.capture.CaptureManager;
import com.cnsportiot.edge.capture.RecordingManager;
import com.cnsportiot.edge.cloudsync.CloudIngestClient;
import com.cnsportiot.edge.cloudsync.SessionBatchOrchestrator;
import com.cnsportiot.edge.calibration.CalibrationService;
import com.cnsportiot.edge.cv.CvLaunch;
import com.cnsportiot.edge.cv.CvProcessManager;
import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.domain.CameraDescriptor;
import com.cnsportiot.edge.domain.LessonContext;
import com.cnsportiot.edge.domain.RecordingSegment;
import com.cnsportiot.edge.domain.RecordingSession;
import com.cnsportiot.edge.domain.enums.SessionState;
import com.cnsportiot.edge.exception.EdgeErrorCode;
import com.cnsportiot.edge.dto.SessionDtos.RecordingHealth;
import com.cnsportiot.edge.dto.SessionDtos.SegmentItem;
import com.cnsportiot.edge.dto.SessionDtos.SessionResponse;
import com.cnsportiot.edge.dto.SessionDtos.StartSessionRequest;
import com.cnsportiot.edge.dto.SessionDtos.StopSessionResponse;
import com.cnsportiot.edge.service.SessionService;
import com.cnsportiot.edge.storage.DiskSpace;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** 单机单会话模型:同一时刻只允许一个录制会话 */
@Service
public class SessionServiceImpl implements SessionService {

    private static final Logger log = LoggerFactory.getLogger(SessionServiceImpl.class);
    private static final String META_FILE = "meta.json";

    private final EdgeProperties props;
    private final CameraRegistry registry;
    private final CaptureManager captureManager;
    private final RecordingManager recordingManager;
    private final LessonContextService lessonContextService;
    private final ObjectMapper objectMapper;
    private final SessionBatchOrchestrator batchOrchestrator;
    private final CvProcessManager cvProcessManager;
    private final CalibrationService calibrationService;
    private final CloudIngestClient cloud;
    private final TaskExecutor cloudIoExecutor;

    private final AtomicReference<RecordingSession> current = new AtomicReference<>();

    public SessionServiceImpl(EdgeProperties props,
                              CameraRegistry registry,
                              CaptureManager captureManager,
                              RecordingManager recordingManager,
                              LessonContextService lessonContextService,
                              ObjectMapper objectMapper,
                              SessionBatchOrchestrator batchOrchestrator,
                              CvProcessManager cvProcessManager,
                              CalibrationService calibrationService,
                              CloudIngestClient cloud,
                              @Qualifier("cloudIoExecutor") TaskExecutor cloudIoExecutor) {
        this.props = props;
        this.registry = registry;
        this.captureManager = captureManager;
        this.recordingManager = recordingManager;
        this.lessonContextService = lessonContextService;
        this.objectMapper = objectMapper;
        this.batchOrchestrator = batchOrchestrator;
        this.cvProcessManager = cvProcessManager;
        this.calibrationService = calibrationService;
        this.cloud = cloud;
        this.cloudIoExecutor = cloudIoExecutor;
    }

    @Override
    public synchronized SessionResponse start(StartSessionRequest request) {
        RecordingSession existing = current.get();
        if (existing != null
                && (existing.state() == SessionState.RECORDING || existing.state() == SessionState.PAUSED)) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT);
        }
        if (!captureManager.anyRunning()) {
            throw new BusinessException(EdgeErrorCode.FFMPEG_UNAVAILABLE, "采集未启动,无法录制");
        }
        checkDiskBeforeStart();

        // 优先取请求参数,其次取已选课程;都没有则为开发阶段的纯录制
        UUID lessonId = request.lessonId() != null
                ? request.lessonId()
                : lessonContextService.context().map(LessonContext::lessonId).orElse(null);
        if (lessonId == null) {
            log.warn("无课程的纯录制,云端汇总需开启 allow-orphan-session");
        }

        UUID sessionId = UUID.randomUUID();
        // 课次 = 课程 + 学校时区的今天。云端用同样的算法核对,时区两端必须一致
        LocalDate occurrenceDate = lessonId == null ? null : LocalDate.now(props.getLive().zoneId());
        UUID occurrenceId = lessonId == null ? null : OccurrenceIds.of(lessonId, occurrenceDate);
        Path dataDir = sessionDir(sessionId);
        try {
            Files.createDirectories(dataDir);
        } catch (IOException e) {
            log.error("创建数据目录失败: {}", dataDir, e);
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, dataDir.toString());
        }

        RecordingSession session = new RecordingSession(
                sessionId, lessonId, occurrenceId, occurrenceDate, dataDir.toString(), OffsetDateTime.now());

        List<String> online = requireAnyOnline();
        List<RecordingSegment> segments;
        try {
            segments = recordingManager.startSegment(dataDir, online);
        } catch (RuntimeException e) {
            log.error("录制启动失败,回滚会话 {}", sessionId, e);
            recordingManager.stopSegment();
            throw new BusinessException(EdgeErrorCode.FFMPEG_UNAVAILABLE, e.getMessage());
        }
        session.addSegments(segments);
        current.set(session);

        writeMeta(session);
        reportToCloud(session, "CREATED");

        // 标定闸:没有本课标定产物就跑 CV,三角化不可用、角度不可信,提示只会是噪声。
        // 故上课先查 data/calibration/live_{课程id}/;缺则按配置自动拉一次标定,
        // 并据 block-cv-when-missing 决定这次先不启动 CV(录制照常,不影响留档)。
        boolean calibrated = true;
        if (lessonId != null) {
            calibrated = calibrationService.ensureReady(lessonId.toString());
        }

        // 拉起 CV 推理:人脸库与标定按课程取,直播产物按课次分目录(每周一份)。
        // 无课程的纯录制用 cv.default-session(无注册库=无身份)。cv.enabled=false 时 no-op。
        // 同一节课中途重开一段录制时参数不变,CV 不会重启
        if (calibrated || !props.getCalibration().isBlockCvWhenMissing()) {
            cvProcessManager.start(CvLaunch.forRecording(lessonId, occurrenceId, sessionId));
        } else {
            log.warn("标定未就绪,本次不启动 CV(录制照常) lessonId={};"
                    + "标定完成后可经 POST /local/cv/start?session={} 手动启动", lessonId, lessonId);
        }

        log.info("会话已开始 sessionId={} lessonId={} occurrenceId={} 录制 {} 路 dataDir={}",
                sessionId, lessonId, occurrenceId, online.size(), dataDir);
        return toResponse(session);
    }

    @Override
    public synchronized SessionResponse pause() {
        RecordingSession session = requireState(SessionState.RECORDING);
        recordingManager.stopSegment();
        session.pause(OffsetDateTime.now());
        writeMeta(session);
        log.info("会话已暂停 sessionId={}", session.sessionId());
        return toResponse(session);
    }

    @Override
    public synchronized SessionResponse resume() {
        RecordingSession session = requireState(SessionState.PAUSED);
        if (!captureManager.anyRunning()) {
            throw new BusinessException(EdgeErrorCode.FFMPEG_UNAVAILABLE, "采集未启动,无法继续录制");
        }
        // 新时间戳 → 新一段文件,ffmpeg 无法真正挂起,继续即重新起进程。
        // 期间可能有机位掉线,按当前在线集合重新起,不因少一路而拒绝继续上课
        List<String> online = requireAnyOnline();
        session.addSegments(recordingManager.startSegment(Path.of(session.dataDir()), online));
        session.resume();
        writeMeta(session);
        log.info("会话已继续 sessionId={} 录制 {} 路", session.sessionId(), online.size());
        return toResponse(session);
    }

    @Override
    public synchronized StopSessionResponse stop() {
        RecordingSession session = current.get();
        if (session == null
                || (session.state() != SessionState.RECORDING && session.state() != SessionState.PAUSED)) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT);
        }

        recordingManager.stopSegment();
        session.end(OffsetDateTime.now());
        writeMeta(session);
        reportToCloud(session, "RECORDED");
        log.info("会话已结束 sessionId={} 片段数={}", session.sessionId(), session.segments().size());

        // 下课 → 批处理 → sessionProcessed 编排。非阻塞:开关关闭时即 no-op,
        // 开启时提交到 batchExecutor 异步跑算法,不拖慢 stop() 返回。
        batchOrchestrator.onSessionEnded(session.sessionId(), Path.of(session.dataDir()));

        // 下课停 CV(与本课 session 绑定;下次上课按新课 session 重新拉起)
        cvProcessManager.stop();

        List<SegmentItem> segments = toSegmentItems(session);
        return new StopSessionResponse(
                session.sessionId(), session.state(), session.endedAt(), segments.size(), segments);
    }

    @Override
    public SessionResponse current() {
        RecordingSession session = current.get();
        if (session != null && session.state() != SessionState.ENDED) {
            return toResponse(session);
        }
        // 无进行中的会话:已选课则 READY,否则 IDLE
        return lessonContextService.context()
                .map(ctx -> SessionResponse.ready(ctx.lessonId()))
                .orElseGet(SessionResponse::idle);
    }

    @Override
    public RecordingHealth health() {
        return new RecordingHealth(
                current().state(), recordingManager.recording(), recordingManager.aliveByCam());
    }

    /**
     * 开课前查录像盘空间:低于 storage.block-start-free-gb(>0)拒绝开课,低于 storage.min-free-gb 只告警。
     * 一节课四路录像约 {@code 码率 × 机位数 × 时长},磁盘写满时 ffmpeg 直接退出、这节课的录像不完整。
     */
    private void checkDiskBeforeStart() {
        EdgeProperties.Storage st = props.getStorage();
        long free = DiskSpace.usableBytes(Path.of(props.getDataRoot()));
        long minutes = free / DiskSpace.recordBytesPerSecond(props) / 60;
        if (st.getBlockStartFreeGb() > 0 && free < st.getBlockStartFreeGb() * DiskSpace.GB) {
            throw new BusinessException(EdgeErrorCode.DISK_SPACE_LOW, String.format(
                    "录像盘可用 %d GB(约可录 %d 分钟),低于开课下限 %d GB;请先清理录像(GET /local/storage)",
                    free / DiskSpace.GB, minutes, st.getBlockStartFreeGb()));
        }
        if (st.getMinFreeGb() > 0 && free < st.getMinFreeGb() * DiskSpace.GB) {
            log.warn("录像盘可用空间 {} GB,低于告警线 {} GB,约可录 {} 分钟", free / DiskSpace.GB,
                    st.getMinFreeGb(), minutes);
        }
    }

    /**
     * 取当前在线机位;全部离线才拒绝开录
     *
     * <p>少一路仍允许上课——录三路远好过整节课中断。被跳过的机位经
     * {@code unavailableCameras} 回给操作台做显著提示。
     */
    private List<String> requireAnyOnline() {
        List<String> online = registry.onlineCamIds();
        if (online.isEmpty()) {
            throw new BusinessException(EdgeErrorCode.CAMERA_OFFLINE, "全部机位离线,无法录制");
        }
        List<String> offline = registry.offlineCamIds();
        if (!offline.isEmpty()) {
            log.warn("降级录制:跳过离线机位 {}", offline);
        }
        return online;
    }

    private RecordingSession requireState(SessionState expected) {
        RecordingSession session = current.get();
        if (session == null || session.state() != expected) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT,
                    "当前状态 " + (session == null ? SessionState.IDLE : session.state())
                            + ",该操作要求 " + expected);
        }
        return session;
    }

    private Path sessionDir(UUID sessionId) {
        return Path.of(props.getDataRoot(), "sessions", sessionId.toString());
    }

    /**
     * 开录与下课时把录制登记到云端,带上课程与课次。尽力而为:断网只记日志,
     * 课后出云(SessionCloudPublisher)会再报一次,云端按状态只进不退合并。
     * 开录即登记,教师端的课堂实况才能在上课期间看到这段录制。
     */
    private void reportToCloud(RecordingSession s, String status) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (s.lessonId() != null) {
            body.put("lessonId", s.lessonId().toString());
            body.put("occurrenceId", s.occurrenceId().toString());
            body.put("occurrenceDate", s.occurrenceDate().toString());
        }
        body.put("status", status);
        body.put("dataDir", s.dataDir());
        body.put("recordedAt", s.startedAt().toString());
        try {
            cloudIoExecutor.execute(() -> {
                try {
                    cloud.reportSession(s.sessionId(), body);
                } catch (RuntimeException e) {
                    log.warn("录制状态登记云端失败,课后出云时会重报 sessionId={} status={}: {}",
                            s.sessionId(), status, e.getMessage());
                }
            });
        } catch (RuntimeException e) {
            log.warn("录制状态登记任务提交失败 sessionId={} status={}: {}", s.sessionId(), status, e.getMessage());
        }
    }

    /**
     * meta.json 与录制文件同目录,便于后续 pipeline 定位会话上下文。
     * 课程与课次以这里为准;算法交接文件里的同名字段只作参考,见 {@link com.cnsportiot.edge.domain.SessionMeta}。
     */
    private void writeMeta(RecordingSession session) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("sessionId", session.sessionId());
        meta.put("lessonId", session.lessonId());
        meta.put("occurrenceId", session.occurrenceId());
        meta.put("occurrenceDate", session.occurrenceDate() == null ? null : session.occurrenceDate().toString());
        // 传给算法时用的带类型前缀的键,算法侧据此核对目录与事件归属
        Map<String, Object> keys = new LinkedHashMap<>();
        keys.put("lesson", session.lessonId() == null ? null : session.lessonId().toString());
        keys.put("occurrence", TypedKeys.occurrence(session.occurrenceId()));
        keys.put("recording", TypedKeys.recording(session.sessionId()));
        meta.put("keys", keys);
        meta.put("edgeId", props.getEdgeId());
        meta.put("state", session.state());
        meta.put("startedAt", session.startedAt());
        meta.put("endedAt", session.endedAt());
        meta.put("segments", session.segments());
        lessonContextService.context().ifPresent(ctx -> meta.put("lesson", ctx));
        try {
            Files.writeString(Path.of(session.dataDir(), META_FILE),
                    objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(meta));
        } catch (IOException e) {
            log.warn("meta.json 写入失败,不影响录制: {}", session.dataDir(), e);
        }
    }

    private SessionResponse toResponse(RecordingSession s) {
        return new SessionResponse(s.sessionId(), s.lessonId(), s.state(),
                s.dataDir(), s.startedAt(), s.endedAt(), toSegmentItems(s),
                currentlyUnavailable(s), s.occurrenceId(), s.occurrenceDate());
    }

    /** 已配置但本段未在录的机位 = 开录时离线被跳过的 */
    private List<String> currentlyUnavailable(RecordingSession s) {
        if (s.state() != SessionState.RECORDING) {
            return List.of();
        }
        Set<String> recordingCams = recordingManager.aliveByCam().keySet();
        return registry.all().stream()
                .map(CameraDescriptor::camId)
                .filter(camId -> !recordingCams.contains(camId))
                .toList();
    }

    private List<SegmentItem> toSegmentItems(RecordingSession s) {
        return s.segments().stream()
                .map(seg -> new SegmentItem(seg.camId(), seg.fileName(), seg.filePath(),
                        seg.startedAt(), seg.endedAt()))
                .toList();
    }
}

