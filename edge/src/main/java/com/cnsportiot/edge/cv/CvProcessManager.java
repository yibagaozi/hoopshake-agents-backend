package com.cnsportiot.edge.cv;

import com.cnsportiot.edge.calibration.CalibrationService;
import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.domain.enums.ProcessState;
import com.cnsportiot.edge.process.ManagedProcess;
import com.cnsportiot.edge.process.ManagedProcessListener;
import com.cnsportiot.edge.process.ProcessSpec;
import com.cnsportiot.edge.telemetry.ProcessOutputTelemetry;
import com.cnsportiot.edge.telemetry.TelemetryCollector;
import com.cnsportiot.edge.telemetry.TelemetryRunEvent;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/** CV 进程托管 */
@Component
public class CvProcessManager {

    private static final Logger log = LoggerFactory.getLogger(CvProcessManager.class);

    private final EdgeProperties props;
    private final TaskExecutor supervisorExecutor;
    private final TelemetryCollector telemetry;
    private final ProcessOutputTelemetry outputTelemetry;
    private final CalibrationService calibrationService;
    private ManagedProcess process;
    /** 当前进程的作用域键:有课次时是 occ_<uuid>,否则是课程 id 或会话名 */
    private volatile String currentSession;
    private volatile CvLaunch currentLaunch;
    private volatile boolean legacyWarned;
    private volatile List<String> currentCommand;
    private volatile String currentWorkDir;
    private volatile UUID runId;
    private volatile OffsetDateTime startedAt;
    private volatile boolean pendingAttempt;
    private final AtomicInteger restartCount = new AtomicInteger();
    /** 输出行处理异常次数(读线程不退出) */
    private final java.util.concurrent.atomic.AtomicLong drainErrorCount = new java.util.concurrent.atomic.AtomicLong();
    /** 算法看门狗卡住超时后以该退出码退出,依赖 edge 重启 */
    static final int WATCHDOG_EXIT_CODE = 70;

    public CvProcessManager(EdgeProperties props,
                            @Qualifier("captureIoExecutor") TaskExecutor captureIoExecutor,
                            TelemetryCollector telemetry,
                            ProcessOutputTelemetry outputTelemetry,
                            CalibrationService calibrationService) {
        this.props = props;
        this.supervisorExecutor = captureIoExecutor;
        this.telemetry = telemetry;
        this.outputTelemetry = outputTelemetry;
        this.calibrationService = calibrationService;
    }

    /** 默认不自启;仅当 cv.enabled 且 cv.auto-start 时才在 Boot 拉起(用默认 session)。 */
    @EventListener(ApplicationReadyEvent.class)
    public void autoStart() {
        EdgeProperties.Cv cfg = props.getCv();
        if (cfg.isEnabled() && cfg.isAutoStart()) {
            start((String) null);
        }
    }

    /** 用默认 session 启动(手动按钮不带参数时)。 */
    public void start() {
        start((String) null);
    }

    /**
     * 操作台手动启动。session 是课程 id 时按"该课程今天的课次"启动,与上课时自动拉起的进程参数一致;
     * 其他值原样作为会话名。
     */
    public void start(String session) {
        start(CvLaunch.manual(session, props.getLive().zoneId()));
    }

    /**
     * 按作用域拉起直播推理。命令行占位符:
     * <ul>
     *   <li>{@code {lesson}} 课程 id,人脸库与标定的作用域;</li>
     *   <li>{@code {occurrence}} 课次键 {@code occ_<uuid>},直播产物的作用域;</li>
     *   <li>{@code {recording}} 录制键 {@code rec_<uuid>},手动启动时为空;</li>
     *   <li>{@code {calibDir}} 本课标定产物目录,与标定编排写入的位置一致;</li>
     *   <li>{@code {session}} 旧占位符,等同 {@code {lesson}}。只用它时每周的直播产物会写进同一目录,启动时告警。</li>
     * </ul>
     * 同一组参数已在运行时不重复拉起;参数不同(换了课、换了一天)则重启。
     */
    public synchronized void start(CvLaunch launch) {
        EdgeProperties.Cv cfg = props.getCv();
        if (!cfg.isEnabled()) {
            log.info("CV 托管未启用,跳过");
            return;
        }
        if (cfg.getCommand() == null || cfg.getCommand().isEmpty()) {
            log.error("CV 命令行未配置(hoopshake.edge.cv.command),无法启动");
            return;
        }
        CvLaunch l = launch != null ? launch : new CvLaunch(null, null, null, null);
        String lessonKey = l.lessonKey(cfg.getDefaultSession());
        String occurrenceKey = l.occurrenceKey(cfg.getDefaultSession());
        warnIfLegacyTemplate(cfg.getCommand());
        List<String> cmd = resolveCommand(cfg.getCommand(), Map.of(
                "{lesson}", nullToEmpty(lessonKey),
                "{occurrence}", nullToEmpty(occurrenceKey),
                "{recording}", l.recordingKey(),
                "{calibDir}", calibDirFor(lessonKey),
                "{session}", nullToEmpty(lessonKey)));

        if (process != null && process.alive()) {
            if (Objects.equals(currentCommand, cmd)) {
                return;   // 同一组参数已在跑,幂等。中途重开一段录制时,同一节课的推理进程不必重启
            }
            log.info("CV 切换作用域 {} → {},重启", currentSession, occurrenceKey);
            process.stop();
        } else {
            finishAttempt("STOPPED", null, Map.of("reason", "replaced"));
        }
        String s = occurrenceKey;
        process = new ManagedProcess(new ProcessSpec(
                "cv",
                cmd,
                cfg.getWorkDir() == null || cfg.getWorkDir().isBlank()
                        ? null : new File(cfg.getWorkDir()),
                cfg.getEnv(),
                this::drainToLog,
                this::drainToLog,
                cfg.isAutoRestart(),
                cfg.getMaxFailures()),
                new CvProcessListener())
                .stableUptime(cfg.getStableUptime());
        currentSession = s;
        currentLaunch = l;
        currentCommand = cmd;
        currentWorkDir = cfg.getWorkDir();
        runId = UUID.randomUUID();
        startedAt = OffsetDateTime.now();
        pendingAttempt = true;
        restartCount.set(0);
        telemetry.run(TelemetryRunEvent.builder()
                .runId(runId)
                .processType("cv")
                .processName("cv")
                .command(commandText(cmd))
                .workDir(cfg.getWorkDir())
                .startedAt(startedAt)
                .status("STARTING")
                .restartCount(0)
                .attrs(Map.of("session", s == null ? "" : s))
                .build());
        supervisorExecutor.execute(process);
        log.info("CV 进程启动中: {}", String.join(" ", cmd));
    }

    static List<String> resolveCommand(List<String> template, Map<String, String> vars) {
        return template.stream()
                .map(a -> {
                    if (a == null) {
                        return null;
                    }
                    String out = a;
                    for (Map.Entry<String, String> e : vars.entrySet()) {
                        out = out.replace(e.getKey(), e.getValue());
                    }
                    return out;
                })
                .toList();
    }

    /** 标定产物目录。会话名不合法(含路径字符等)时给空串,算法按"未标定"处理 */
    private String calibDirFor(String lessonKey) {
        if (lessonKey == null || calibrationService == null) {
            return "";
        }
        try {
            return calibrationService.artifactDirFor(lessonKey);
        } catch (RuntimeException e) {
            return "";
        }
    }

    private void warnIfLegacyTemplate(List<String> template) {
        String joined = String.join(" ", template);
        if (joined.contains("{session}") && !joined.contains("{occurrence}") && !legacyWarned) {
            legacyWarned = true;
            log.warn("CV 命令行仍以 {session}(=课程 id)作为算法会话:周期课每周的直播产物会写进同一目录,"
                    + "算法回显的会话也无法与课次核对。请改为 --session \"{occurrence}\" --gallery-session \"{lesson}\" "
                    + "--calib-dir \"{calibDir}\",见 application.yaml 中 hoopshake.edge.cv.command 的说明");
        }
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    @PreDestroy
    public synchronized void stop() {
        if (process != null) {
            process.stop();
            finishAttempt("STOPPED", null, Map.of());
            log.info("CV 进程已停止");
        }
    }

    /** 以当前作用域重启(操作台“重启算法”)。 */
    public synchronized void restart() {
        CvLaunch l = currentLaunch;
        stop();
        start(l);
    }

    public ProcessState state() {
        return process == null ? ProcessState.STOPPED : process.state();
    }

    public String currentSession() {
        return currentSession;
    }

    public Long pid() {
        return process == null ? null : process.pid();
    }

    public UUID currentRunId() {
        return runId;
    }

    public int restartCount() {
        return restartCount.get();
    }

    public CvStatus status() {
        return new CvStatus(state(), currentSession);
    }

    /** CV 进程状态(供 /local/cv/status)。 */
    public record CvStatus(ProcessState state, String session) {}

    /** python 的输出需配合 PYTHONUNBUFFERED=1,否则块缓冲会让日志迟迟不出现 */
    private void drainToLog(InputStream in) {
        supervisorExecutor.execute(() -> {
            UUID lineRunId = runId;
            ManagedProcess sourceProcess = process;
            Long pid = sourceProcess == null ? null : sourceProcess.pid();
            String session = currentSession;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    // 逐行兜底:日志或遥测处理抛一次异常就退出循环的话,之后没人读 CV 的输出,
                    // 旧版算法会卡在 print 上,新版算法的日志会全部丢失。只有流关闭(进程退出)才结束
                    try {
                        if (line.startsWith("[cv-metrics] ")) {
                            // 每 10 s 一批、单行数 KB:已转为遥测指标,本地日志只在 DEBUG 下保留
                            log.debug("[cv] {}", line);
                        } else {
                            log.info("[cv] {}", line);
                        }
                        outputTelemetry.line(line, "cv", "cv", lineRunId,
                                pid, session, "python");
                    } catch (RuntimeException e) {
                        drainErrorCount.incrementAndGet();
                        log.warn("CV 输出行处理失败,继续读取: {}", e.toString());
                    }
                }
            } catch (Exception ignored) {
                // 流关闭即进程退出,由 ManagedProcess 处理
            }
        });
    }

    private synchronized void startAttempt(long pid) {
        UUID attemptRunId = runId;
        OffsetDateTime attemptStartedAt = startedAt;
        if (!pendingAttempt || attemptRunId == null || attemptStartedAt == null) {
            attemptRunId = UUID.randomUUID();
            attemptStartedAt = OffsetDateTime.now();
        }
        pendingAttempt = false;
        runId = attemptRunId;
        startedAt = attemptStartedAt;
        telemetry.run(TelemetryRunEvent.builder()
                .runId(attemptRunId)
                .processType("cv")
                .processName("cv")
                .command(commandText(currentCommand == null ? List.of() : currentCommand))
                .workDir(currentWorkDir)
                .startedAt(attemptStartedAt)
                .pid(pid)
                .status("RUNNING")
                .restartCount(restartCount.get())
                .attrs(Map.of("session", currentSession == null ? "" : currentSession))
                .build());
    }

    private synchronized void finishAttempt(String status, Integer exitCode,
                                            Map<String, Object> extraAttrs) {
        UUID currentRunId = runId;
        OffsetDateTime currentStartedAt = startedAt;
        if (currentRunId == null || currentStartedAt == null) {
            return;
        }
        Map<String, Object> attrs = new HashMap<>();
        attrs.put("session", currentSession == null ? "" : currentSession);
        if (extraAttrs != null) {
            attrs.putAll(extraAttrs);
        }
        outputTelemetry.finish(currentRunId, "cv", "cv", "python");
        OffsetDateTime finishedAt = OffsetDateTime.now();
        telemetry.run(TelemetryRunEvent.builder()
                .runId(currentRunId)
                .processType("cv")
                .processName("cv")
                .startedAt(currentStartedAt)
                .finishedAt(finishedAt)
                .durationMs(Duration.between(currentStartedAt, finishedAt).toMillis())
                .pid(pid())
                .exitCode(exitCode)
                .status(status)
                .restartCount(restartCount.get())
                .attrs(attrs)
                .build());
        runId = null;
        startedAt = null;
        pendingAttempt = false;
    }

    private final class CvProcessListener implements ManagedProcessListener {
        @Override
        public void onStarted(String name, long pid) {
            startAttempt(pid);
        }

        @Override
        public void onExited(String name, long pid, int exitCode, boolean expected) {
            if (!expected && exitCode == WATCHDOG_EXIT_CODE) {
                log.warn("CV 看门狗退出(exit={}),即将自动重启;原因见 {}/{}/exit-*.txt", exitCode,
                        props.getLive().getAlgoOutputsDir(), currentSession);
            }
            finishAttempt(expected ? "STOPPED" : "FAILED", exitCode,
                    Map.of("expectedExit", expected));
        }

        @Override
        public void onRestarting(String name, long pid, int exitCode, long delayMillis) {
            restartCount.incrementAndGet();
        }

        @Override
        public void onFailed(String name, Long pid, String reason) {
            finishAttempt("FAILED", null,
                    Map.of("failureReason", reason == null ? "" : reason));
        }
    }

    private static String commandText(List<String> command) {
        String text = String.join(" ", command);
        return text.length() <= 4000 ? text : text.substring(0, 4000);
    }
}
