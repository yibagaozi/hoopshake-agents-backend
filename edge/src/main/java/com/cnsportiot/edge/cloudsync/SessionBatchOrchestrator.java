package com.cnsportiot.edge.cloudsync;

import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.contracts.error.ErrorCode;
import com.cnsportiot.contracts.id.TypedKeys;
import com.cnsportiot.edge.calibration.CalibrationService;
import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.cv.BatchProcessRunner;
import com.cnsportiot.edge.domain.enums.SessionState;
import com.cnsportiot.edge.dto.BatchDtos.BatchOverview;
import com.cnsportiot.edge.dto.BatchDtos.BatchStatus;
import com.cnsportiot.edge.dto.BatchDtos.BatchSubmitResult;
import com.cnsportiot.edge.dto.BatchDtos.Skipped;
import com.cnsportiot.edge.dto.SessionDtos.SessionResponse;
import com.cnsportiot.edge.exception.EdgeErrorCode;
import com.cnsportiot.edge.realtime.EdgeEventPublisher;
import com.cnsportiot.edge.realtime.WsEventType;
import com.cnsportiot.edge.realtime.WsEvents;
import com.cnsportiot.edge.service.SessionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * 下课 → 批处理 → sessionProcessed 触发编排(闭合"课后批处理闭环")。
 *
 * <ul>
 *   <li><b>下课自动</b>({@code batch.enabled && batch.autoOnStop}):{@code stop()} 收尾录制后调
 *       {@link #onSessionEnded},非阻塞提交到 {@code batchExecutor} 跑算法,成功则发 sessionProcessed;</li>
 *   <li><b>手动跑批处理</b> {@code POST /local/session/{id}/process} → {@link #triggerProcess};</li>
 *   <li><b>批量补跑</b> {@code POST /local/batch/process-pending} → {@link #processPending}:
 *       把已下课、录像还在、还没有交接文件的录制按下课时间从早到晚排队;</li>
 *   <li><b>手动直接出云</b> {@code POST /local/session/{id}/publish} → {@link #triggerPublish}
 *       (算法已手工跑好、只想把现成交接文件推云时用,不跑批处理);</li>
 *   <li><b>出云自动重试</b>:有交接文件但出云未全部成功的录制,定时重新出云。</li>
 * </ul>
 *
 * <p>每段录制的批处理状态写在录制目录的 {@code batch.json}(排队、运行、成功、失败、尝试次数、退出码),
 * 场边程序重启后仍能看到上次跑到哪一步;每次运行前写出输入清单 {@code batch/input.json},
 * 算法按清单找录像与标定,不必了解边缘端的目录布局。
 *
 * <p>发信号统一走进程内 {@link EdgeEventPublisher} 发 {@link WsEventType#SESSION_PROCESSED},
 * 与算法/mock 经 {@code /internal/cv/stream} 上行的同名事件在 {@link SessionPublishListener} 汇合,
 * 出云路径唯一。同一 session 并发触发用 {@code inFlight} 去重。
 */
@Component
public class SessionBatchOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(SessionBatchOrchestrator.class);

    static final String META_FILE = "meta.json";
    static final String STATE_FILE = "batch.json";
    static final String MANIFEST_REL = "batch/input.json";
    static final String PUBLISHED_REL = "cloud/published.json";
    private static final Set<String> VIDEO_EXT = Set.of("mkv", "mp4");

    private final EdgeProperties props;
    private final EdgeEventPublisher events;
    private final BatchProcessRunner runner;
    private final TaskExecutor batchExecutor;
    private final ObjectMapper mapper;
    private final ObjectProvider<SessionService> sessionService;
    private final ObjectProvider<CalibrationService> calibrationService;

    /** 正在排队或运行批处理的会话,防下课自动 + 手动重复触发同一 session。 */
    private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();

    @Autowired
    public SessionBatchOrchestrator(EdgeProperties props,
                                    EdgeEventPublisher events,
                                    BatchProcessRunner runner,
                                    @Qualifier("batchExecutor") TaskExecutor batchExecutor,
                                    ObjectMapper mapper,
                                    ObjectProvider<SessionService> sessionService,
                                    ObjectProvider<CalibrationService> calibrationService) {
        this.props = props;
        this.events = events;
        this.runner = runner;
        this.batchExecutor = batchExecutor;
        this.mapper = mapper;
        this.sessionService = sessionService;
        this.calibrationService = calibrationService;
    }

    /** 测试用:不依赖当前录制状态与标定服务 */
    public SessionBatchOrchestrator(EdgeProperties props, EdgeEventPublisher events,
                                    BatchProcessRunner runner, TaskExecutor batchExecutor) {
        this(props, events, runner, batchExecutor, JsonMapper.builder().build(), null, null);
    }

    // =====================================================================
    // 触发
    // =====================================================================

    /** 下课自动触发。非阻塞:仅在开关开启且命令已配时提交,交 batchExecutor 异步跑。 */
    public void onSessionEnded(UUID sessionId, Path dataDir) {
        EdgeProperties.Batch b = props.getBatch();
        if (!b.isEnabled() || !b.isAutoOnStop()) {
            log.debug("批处理编排未启用或未开启下课自动,跳过 session={}", sessionId);
            return;
        }
        if (b.getCommand().isEmpty()) {
            log.warn("batch.enabled=true 但 batch.command 未配置,无法自动跑批处理 session={}", sessionId);
            return;
        }
        try {
            submitBatch(sessionId, dataDir, "auto");
        } catch (RuntimeException e) {
            // 下课流程不能因为批处理排不上队而失败;之后可以用批量补跑接口重新触发
            log.warn("下课自动批处理提交失败,可稍后经 POST /local/batch/process-pending 补跑 session={}: {}",
                    sessionId, e.toString());
        }
    }

    /** 手动:对该会话跑算法批处理并(成功后)出云。需 batch 开关开启且命令已配。 */
    public void triggerProcess(UUID sessionId) {
        triggerProcess(sessionId, false);
    }

    /**
     * @param force 上课录制期间也强制运行(默认拒绝,避免与直播推理争用 GPU)
     */
    public BatchStatus triggerProcess(UUID sessionId, boolean force) {
        requireAvailable();
        requireNotRecording(force);
        Path dataDir = sessionDir(sessionId);
        if (!Files.isDirectory(dataDir)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "会话目录不存在: " + dataDir);
        }
        submitBatch(sessionId, dataDir, "manual");
        return status(sessionId);
    }

    /**
     * 批量补跑:已下课、录像还在、没有交接文件、不在运行中、且失败次数未到上限的录制,
     * 按下课时间从早到晚排队,最多 {@code limit} 段。批处理线程只有一个,排上队的会依次运行。
     */
    public BatchSubmitResult processPending(int limit, boolean force) {
        requireAvailable();
        requireNotRecording(force);
        int max = Math.max(1, limit);
        int maxAttempts = Math.max(1, props.getBatch().getMaxAttempts());
        List<UUID> queued = new ArrayList<>();
        List<Skipped> skipped = new ArrayList<>();
        List<BatchStatus> candidates = scan().stream()
                .filter(BatchStatus::processable)
                .sorted(Comparator.comparing(BatchStatus::endedAt))
                .toList();
        for (BatchStatus s : candidates) {
            if (s.attempts() >= maxAttempts) {
                skipped.add(new Skipped(s.sessionId(), "已失败 " + s.attempts() + " 次,需单独手动触发"));
                continue;
            }
            if (queued.size() >= max) {
                skipped.add(new Skipped(s.sessionId(), "超出本次数量上限 " + max));
                continue;
            }
            try {
                submitBatch(s.sessionId(), sessionDir(s.sessionId()), "backlog");
                queued.add(s.sessionId());
            } catch (RuntimeException e) {
                skipped.add(new Skipped(s.sessionId(), "批处理队列已满,稍后再试"));
            }
        }
        log.info("批量补跑:排队 {} 段,跳过 {} 段", queued.size(), skipped.size());
        return new BatchSubmitResult(queued, skipped);
    }

    /**
     * 手动:把已跑好的交接文件直接出云(发 sessionProcessed,不跑批处理)。
     * 交接文件不存在则报 {@link EdgeErrorCode#HANDOFF_MISSING},提示先完成批处理。
     */
    public void triggerPublish(UUID sessionId) {
        Path handoff = sessionDir(sessionId).resolve(props.getPublish().getHandoffRelPath());
        if (!Files.exists(handoff)) {
            throw new BusinessException(EdgeErrorCode.HANDOFF_MISSING,
                    "交接文件不存在,请先完成算法批处理: " + handoff);
        }
        emit(sessionId, "manual-publish");
    }

    /** 该会话是否正在排队或运行批处理(录像清理据此跳过)。 */
    public boolean isProcessing(UUID sessionId) {
        return inFlight.contains(sessionId);
    }

    // =====================================================================
    // 状态
    // =====================================================================

    public BatchOverview overview(int limit) {
        List<BatchStatus> all = scan();
        EdgeProperties.Batch b = props.getBatch();
        int pending = (int) all.stream().filter(BatchStatus::processable).count();
        List<BatchStatus> recent = all.stream()
                .sorted(Comparator.comparing(BatchStatus::startedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(Math.max(1, limit))
                .toList();
        return new BatchOverview(b.isEnabled(), !b.getCommand().isEmpty(), b.isAutoOnStop(),
                inFlight.size(), pending, recent);
    }

    public BatchStatus status(UUID sessionId) {
        Path dir = sessionDir(sessionId);
        if (!Files.isDirectory(dir)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "会话不存在: " + sessionId);
        }
        // 目录在但没有 meta.json(手工放进来的录制):仍给出批处理与出云状态,归属与时间为空
        return read(dir, sessionId);
    }

    /**
     * 出云自动重试:有交接文件、但还没出云或出云未全部成功的录制,重新出云一次。
     * 只处理下课不超过 {@code publish.retry-max-age}、重试次数未到上限、且不在批处理中的录制。
     */
    @Scheduled(fixedDelayString = "${hoopshake.edge.publish.retry-interval:5m}", initialDelayString = "PT2M")
    public void retryUnpublished() {
        EdgeProperties.Publish p = props.getPublish();
        if (!p.isEnabled() || p.getRetryInterval() == null || p.getRetryInterval().isZero()
                || p.getRetryInterval().isNegative()) {
            return;
        }
        try {
            OffsetDateTime now = OffsetDateTime.now();
            for (BatchStatus s : scan()) {
                if (!s.handoff() || Boolean.TRUE.equals(s.published()) || inFlight.contains(s.sessionId())) {
                    continue;
                }
                OffsetDateTime ref = s.endedAt() != null ? s.endedAt() : s.startedAt();
                if (ref == null || ref.plus(p.getRetryMaxAge()).isBefore(now)) {
                    continue;
                }
                if (s.publishAttempts() >= Math.max(1, p.getRetryMaxAttempts())) {
                    continue;
                }
                // 刚出过云(或交接文件刚写完)的先不动,等下一轮
                OffsetDateTime last = s.publishedAt() != null ? s.publishedAt() : handoffTime(s.sessionId());
                if (last != null && last.plusSeconds(60).isAfter(now)) {
                    continue;
                }
                log.info("重试出云 session={} 第 {} 次", s.sessionId(), s.publishAttempts() + 1);
                emit(s.sessionId(), "retry-publish");
            }
        } catch (RuntimeException e) {
            log.warn("出云重试扫描失败: {}", e.toString());
        }
    }

    // =====================================================================
    // 内部:运行
    // =====================================================================

    private void requireAvailable() {
        EdgeProperties.Batch b = props.getBatch();
        if (!b.isEnabled()) {
            throw new BusinessException(EdgeErrorCode.BATCH_UNAVAILABLE,
                    "批处理编排未启用(hoopshake.edge.batch.enabled=false)");
        }
        if (b.getCommand().isEmpty()) {
            throw new BusinessException(EdgeErrorCode.BATCH_UNAVAILABLE,
                    "批处理命令未配置(hoopshake.edge.batch.command)");
        }
    }

    private void requireNotRecording(boolean force) {
        if (force || !props.getBatch().isBlockWhileRecording() || sessionService == null) {
            return;
        }
        SessionService svc = sessionService.getIfAvailable();
        if (svc == null) {
            return;
        }
        SessionResponse cur = svc.current();
        if (cur != null && (cur.state() == SessionState.RECORDING || cur.state() == SessionState.PAUSED)) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT,
                    "正在上课录制,批处理会与直播推理争用 GPU;请下课后再触发,或带 force=true 强制运行");
        }
    }

    private void submitBatch(UUID sessionId, Path dataDir, String trigger) {
        if (!inFlight.add(sessionId)) {
            log.warn("该会话批处理已在进行,忽略重复触发 session={}", sessionId);
            return;
        }
        int attempt = attemptsOf(dataDir) + 1;
        OffsetDateTime queuedAt = OffsetDateTime.now();
        writeState(dataDir, sessionId, "QUEUED", trigger, attempt, queuedAt, null, null, null, null);
        try {
            batchExecutor.execute(() -> {
                try {
                    runBatch(sessionId, dataDir, trigger, attempt, queuedAt);
                } finally {
                    inFlight.remove(sessionId);
                }
            });
        } catch (RuntimeException e) {
            // 提交失败(如队列满)也要释放在飞标记
            inFlight.remove(sessionId);
            writeState(dataDir, sessionId, "FAILED", trigger, attempt, queuedAt, null, OffsetDateTime.now(), null,
                    "批处理队列已满,未能排队");
            throw e;
        }
    }

    private void runBatch(UUID sessionId, Path dataDir, String trigger, int attempt, OffsetDateTime queuedAt) {
        EdgeProperties.Batch b = props.getBatch();
        OffsetDateTime startedAt = OffsetDateTime.now();
        Path manifest = writeManifest(sessionId, dataDir);
        List<String> cmd = resolveCommand(b.getCommand(), sessionId, dataDir, manifest);
        File workDir = (b.getWorkDir() == null || b.getWorkDir().isBlank()) ? null : new File(b.getWorkDir());
        writeState(dataDir, sessionId, "RUNNING", trigger, attempt, queuedAt, startedAt, null, null, null);
        log.info("会话批处理开始 session={} trigger={} 第{}次 cmd={}", sessionId, trigger, attempt, String.join(" ", cmd));

        // 重跑时先把上一次的交接文件挪开:本次结果只认本次写出的文件;本次失败则把上一次的放回去
        Path handoff = dataDir.resolve(props.getPublish().getHandoffRelPath());
        Path previous = handoff.resolveSibling(handoff.getFileName() + ".prev");
        boolean hadPrevious = moveQuietly(handoff, previous);

        int exit;
        try {
            exit = runner.run(cmd, workDir, b.getEnv(), b.getTimeout());
        } catch (RuntimeException e) {
            log.error("会话批处理执行异常,不出云 session={}: {}", sessionId, e.toString());
            discardFailedHandoff(handoff, previous, hadPrevious);
            writeState(dataDir, sessionId, "FAILED", trigger, attempt, queuedAt, startedAt, OffsetDateTime.now(),
                    null, e.getMessage());
            return;
        }

        boolean hasHandoff = Files.exists(handoff);
        if (exit != 0 || !hasHandoff) {
            discardFailedHandoff(handoff, previous, hadPrevious);
        } else if (hadPrevious) {
            deleteQuietly(previous);
        }
        if (exit == 0 && hasHandoff) {
            log.info("会话批处理成功,触发出云 session={}", sessionId);
            writeState(dataDir, sessionId, "SUCCEEDED", trigger, attempt, queuedAt, startedAt, OffsetDateTime.now(),
                    exit, null);
            emit(sessionId, "batch");
        } else if (exit == 0) {
            log.error("会话批处理退出码 0 但缺交接文件,不出云 session={} path={}", sessionId, handoff);
            writeState(dataDir, sessionId, "FAILED", trigger, attempt, queuedAt, startedAt, OffsetDateTime.now(),
                    exit, "退出码 0 但没有生成交接文件 " + props.getPublish().getHandoffRelPath());
        } else {
            log.error("会话批处理失败,不出云 session={} exit={} handoff={}", sessionId, exit, hasHandoff);
            writeState(dataDir, sessionId, "FAILED", trigger, attempt, queuedAt, startedAt, OffsetDateTime.now(),
                    exit, "退出码 " + exit);
        }
    }

    /**
     * 本次运行没有成功:失败运行留下的交接文件改名为 {@code *.failed}(留作排查,不会被出云),
     * 上一次成功运行的交接文件放回原位,之前的结果仍可出云。
     */
    private void discardFailedHandoff(Path handoff, Path previous, boolean hadPrevious) {
        if (Files.exists(handoff)) {
            moveQuietly(handoff, handoff.resolveSibling(handoff.getFileName() + ".failed"));
        }
        if (hadPrevious) {
            moveQuietly(previous, handoff);
        }
    }

    private boolean moveQuietly(Path from, Path to) {
        if (!Files.isRegularFile(from)) {
            return false;
        }
        try {
            Files.move(from, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException e) {
            log.warn("移动文件失败 {} -> {}: {}", from, to, e.toString());
            return false;
        }
    }

    private void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException e) {
            log.debug("删除文件失败 {}: {}", p, e.toString());
        }
    }

    private void emit(UUID sessionId, String source) {
        events.publish(WsEventType.SESSION_PROCESSED, new WsEvents.SessionProcessed(sessionId, source));
    }

    /**
     * 命令行占位符替换:{manifest}(输入清单的绝对路径,推荐) {sessionId}(录制 id) {dataDir} {rawDir} {cloudDir},
     * 以及从 meta.json 读出的归属 {lessonId} {occurrenceId} 和带类型前缀的 {occurrenceKey} {recordingKey}。
     * 纯录制没有课程时,归属类占位符替换为空串。
     */
    private List<String> resolveCommand(List<String> template, UUID sessionId, Path dataDir, Path manifest) {
        String sid = sessionId.toString();
        String dir = dataDir.toString();
        String rawDir = dataDir.resolve("raw").toString();
        String cloudDir = dataDir.resolve("cloud").toString();
        JsonNode meta = readJson(dataDir.resolve(META_FILE));
        UUID lesson = uuid(meta, "lessonId");
        UUID occurrence = uuid(meta, "occurrenceId");
        String lessonId = lesson == null ? "" : lesson.toString();
        String occurrenceId = occurrence == null ? "" : occurrence.toString();
        String occurrenceKey = occurrence == null ? "" : TypedKeys.occurrence(occurrence);
        String recordingKey = TypedKeys.recording(sessionId);
        String manifestPath = manifest == null ? "" : manifest.toString();
        return template.stream()
                .map(a -> a
                        .replace("{manifest}", manifestPath)
                        .replace("{sessionId}", sid)
                        .replace("{dataDir}", dir)
                        .replace("{rawDir}", rawDir)
                        .replace("{cloudDir}", cloudDir)
                        .replace("{lessonId}", lessonId)
                        .replace("{occurrenceId}", occurrenceId)
                        .replace("{occurrenceKey}", occurrenceKey)
                        .replace("{recordingKey}", recordingKey))
                .toList();
    }

    /**
     * 写出本次批处理的输入清单 {@code batch/input.json}:这段录制属于哪门课哪个课次、各机位按时间顺序的录像分段、
     * 直播阶段的人脸库与标定在哪里、交接文件应写到哪里。字段约定见 docs/design/post-class-batch.md。
     *
     * @return 清单路径;写入失败返回 null(仍可用其余占位符运行)
     */
    Path writeManifest(UUID sessionId, Path dataDir) {
        try {
            JsonNode meta = readJson(dataDir.resolve(META_FILE));
            UUID lesson = uuid(meta, "lessonId");
            UUID occurrence = uuid(meta, "occurrenceId");
            Path abs = dataDir.toAbsolutePath().normalize();

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("schema", 1);
            m.put("generatedAt", OffsetDateTime.now().toString());
            m.put("recordingId", sessionId.toString());
            m.put("lessonId", lesson == null ? null : lesson.toString());
            m.put("occurrenceId", occurrence == null ? null : occurrence.toString());
            m.put("occurrenceDate", text(meta, "occurrenceDate"));
            Map<String, Object> keys = new LinkedHashMap<>();
            keys.put("lesson", TypedKeys.lesson(lesson));
            keys.put("occurrence", TypedKeys.occurrence(occurrence));
            keys.put("recording", TypedKeys.recording(sessionId));
            m.put("keys", keys);
            m.put("startedAt", text(meta, "startedAt"));
            m.put("endedAt", text(meta, "endedAt"));
            m.put("sessionDir", abs.toString());

            // 各机位的分段:暂停后继续会产生多段,按开始时间排序
            Map<String, List<Map<String, Object>>> byCam = new LinkedHashMap<>();
            for (JsonNode seg : meta.path("segments")) {
                String cam = text(seg, "camId");
                Path file = videoFileIn(abs, text(seg, "fileName"));
                if (cam == null || file == null) {
                    continue;
                }
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("file", file.toString());
                s.put("fileName", file.getFileName().toString());
                s.put("startedAt", text(seg, "startedAt"));
                s.put("endedAt", text(seg, "endedAt"));
                boolean exists = Files.isRegularFile(file);
                s.put("exists", exists);
                s.put("bytes", exists ? Files.size(file) : null);
                byCam.computeIfAbsent(cam, k -> new ArrayList<>()).add(s);
            }
            List<Map<String, Object>> cameras = new ArrayList<>();
            byCam.forEach((cam, segs) -> {
                segs.sort(Comparator.comparing(s -> String.valueOf(s.get("startedAt"))));
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("camId", cam);
                c.put("segments", segs);
                cameras.add(c);
            });
            m.put("cameras", cameras);

            // 直播阶段的课程级产物:人脸库、标定、同步偏移按课程存;直播事件按课次存
            Map<String, Object> live = new LinkedHashMap<>();
            String outputs = props.getLive().getAlgoOutputsDir();
            live.put("gallerySession", lesson == null ? null : lesson.toString());
            live.put("outputsDir", outputs);
            if (outputs != null && lesson != null) {
                live.put("lessonDir", Path.of(outputs, lesson.toString()).toString());
                live.put("syncJson", Path.of(outputs, lesson.toString(), "sync.json").toString());
            }
            if (outputs != null && occurrence != null) {
                live.put("occurrenceDir", Path.of(outputs, TypedKeys.occurrence(occurrence)).toString());
            }
            live.put("calibDir", calibDir(lesson));
            m.put("live", live);

            Map<String, Object> output = new LinkedHashMap<>();
            Path handoff = abs.resolve(props.getPublish().getHandoffRelPath());
            output.put("cloudDir", handoff.getParent().toString());
            output.put("handoff", handoff.toString());
            m.put("output", output);

            Path p = dataDir.resolve(MANIFEST_REL);
            Files.createDirectories(p.getParent());
            Files.createDirectories(handoff.getParent());
            Files.writeString(p, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(m));
            return p.toAbsolutePath().normalize();
        } catch (IOException | RuntimeException e) {
            log.warn("批处理输入清单写入失败 session={}: {}", sessionId, e.toString());
            return null;
        }
    }

    private String calibDir(UUID lesson) {
        if (lesson == null || calibrationService == null) {
            return null;
        }
        try {
            CalibrationService svc = calibrationService.getIfAvailable();
            return svc == null ? null : svc.artifactDirFor(lesson.toString());
        } catch (RuntimeException e) {
            return null;
        }
    }

    // =====================================================================
    // 内部:状态文件与扫描
    // =====================================================================

    private void writeState(Path dataDir, UUID sessionId, String state, String trigger, int attempts,
                            OffsetDateTime queuedAt, OffsetDateTime startedAt, OffsetDateTime finishedAt,
                            Integer exitCode, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sessionId", sessionId.toString());
        m.put("state", state);
        m.put("trigger", trigger);
        m.put("attempts", attempts);
        m.put("queuedAt", queuedAt == null ? null : queuedAt.toString());
        m.put("startedAt", startedAt == null ? null : startedAt.toString());
        m.put("finishedAt", finishedAt == null ? null : finishedAt.toString());
        m.put("exitCode", exitCode);
        m.put("message", message);
        try {
            if (!Files.isDirectory(dataDir)) {
                return;
            }
            Path p = dataDir.resolve(STATE_FILE);
            Path tmp = dataDir.resolve(STATE_FILE + ".tmp");
            Files.writeString(tmp, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(m));
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            log.warn("批处理状态写入失败 session={}: {}", sessionId, e.toString());
        }
    }

    private int attemptsOf(Path dataDir) {
        return readJson(dataDir.resolve(STATE_FILE)).path("attempts").asInt(0);
    }

    private List<BatchStatus> scan() {
        Path sessions = Path.of(props.getDataRoot() == null ? "." : props.getDataRoot(), "sessions");
        if (!Files.isDirectory(sessions)) {
            return List.of();
        }
        List<BatchStatus> out = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(sessions)) {
            dirs.filter(Files::isDirectory).forEach(d -> {
                // 没有 meta.json 的目录不当作录制
                BatchStatus s = Files.isRegularFile(d.resolve(META_FILE)) ? read(d, null) : null;
                if (s != null) {
                    out.add(s);
                }
            });
        } catch (IOException e) {
            log.warn("扫描会话目录失败: {}", sessions, e);
        }
        return out;
    }

    /**
     * 读一段录制的处理状态。
     *
     * @param knownId 调用方已知的录制 id;为 null 时取 meta.json 里的,再不行取目录名,都不是 UUID 则返回 null
     */
    private BatchStatus read(Path dir, UUID knownId) {
        JsonNode meta = readJson(dir.resolve(META_FILE));
        UUID sid = knownId != null ? knownId : uuid(meta, "sessionId");
        if (sid == null) {
            try {
                sid = UUID.fromString(dir.getFileName().toString());
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        OffsetDateTime started = time(meta, "startedAt");
        OffsetDateTime ended = time(meta, "endedAt");

        boolean raw = false;
        Path abs = dir.toAbsolutePath().normalize();
        for (JsonNode seg : meta.path("segments")) {
            Path file = videoFileIn(abs, text(seg, "fileName"));
            if (file != null && Files.isRegularFile(file)) {
                raw = true;
                break;
            }
        }

        JsonNode st = readJson(dir.resolve(STATE_FILE));
        String state = st.path("state").asText("NONE");
        boolean running = inFlight.contains(sid);
        String message = text(st, "message");
        if (!running && ("QUEUED".equals(state) || "RUNNING".equals(state))) {
            state = "INTERRUPTED";
            message = "排队或运行期间场边程序重启,需要重新触发";
        }

        boolean handoff = Files.isRegularFile(dir.resolve(props.getPublish().getHandoffRelPath()));
        JsonNode pub = readJson(dir.resolve(PUBLISHED_REL));
        Boolean published = pub.isObject() && pub.has("ok") ? pub.path("ok").asBoolean(false) : null;

        String note = null;
        boolean processable = false;
        if (started == null && ended == null) {
            note = "缺少 meta.json,无法判断录制是否结束";
        } else if (ended == null) {
            note = "录制尚未结束";
        } else if (running) {
            note = "批处理进行中";
        } else if (handoff) {
            note = Boolean.TRUE.equals(published) ? "已出云" : "已有交接文件,等待出云或出云未全部成功";
        } else if (!raw) {
            note = "录像文件已不存在,无法批处理";
        } else {
            processable = true;
        }
        return new BatchStatus(sid, uuid(meta, "lessonId"), uuid(meta, "occurrenceId"), started, ended,
                state, text(st, "trigger"), st.path("attempts").asInt(0),
                time(st, "queuedAt"), time(st, "startedAt"), time(st, "finishedAt"),
                st.hasNonNull("exitCode") ? st.get("exitCode").asInt() : null, message,
                raw, handoff, published, pub.path("attempts").asInt(published == null ? 0 : 1),
                time(pub, "publishedAt"), processable, note);
    }

    private OffsetDateTime handoffTime(UUID sessionId) {
        try {
            Path h = sessionDir(sessionId).resolve(props.getPublish().getHandoffRelPath());
            return OffsetDateTime.ofInstant(Files.getLastModifiedTime(h).toInstant(), java.time.ZoneId.systemDefault());
        } catch (IOException e) {
            return null;
        }
    }

    private JsonNode readJson(Path file) {
        try {
            if (Files.isRegularFile(file)) {
                return mapper.readTree(Files.readString(file));
            }
        } catch (Exception e) {
            log.debug("无法解析 {}: {}", file, e.getMessage());
        }
        return mapper.createObjectNode();
    }

    private static String text(JsonNode n, String key) {
        JsonNode v = n.get(key);
        return v == null || v.isNull() ? null : v.asText(null);
    }

    private static UUID uuid(JsonNode n, String key) {
        String s = text(n, key);
        try {
            return s == null || s.isBlank() ? null : UUID.fromString(s.strip());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static OffsetDateTime time(JsonNode n, String key) {
        String s = text(n, key);
        try {
            return s == null || s.isBlank() ? null : OffsetDateTime.parse(s.strip());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 只接受录制目录下一层的 .mkv/.mp4 文件名,防止 meta.json 被改写后把别处的文件交给算法 */
    private static Path videoFileIn(Path base, String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return null;
        }
        Path file = base.resolve(fileName).normalize();
        if (!base.equals(file.getParent())) {
            return null;
        }
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        if (dot < 0 || !VIDEO_EXT.contains(name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT))) {
            return null;
        }
        return file;
    }

    private Path sessionDir(UUID sessionId) {
        return Path.of(props.getDataRoot(), "sessions", sessionId.toString());
    }
}
