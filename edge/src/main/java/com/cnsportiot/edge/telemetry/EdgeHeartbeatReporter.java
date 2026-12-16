package com.cnsportiot.edge.telemetry;

import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.cv.CvProcessManager;
import com.cnsportiot.edge.domain.enums.ProcessState;
import com.cnsportiot.edge.dto.ConsoleDtos.CameraState;
import com.cnsportiot.edge.dto.ConsoleDtos.StateResponse;
import com.cnsportiot.edge.realtime.CvChannelHandler;
import com.cnsportiot.edge.service.CaptureService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.lang.management.ManagementFactory;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 定时向云端上报心跳(POST /api/ingest/edge/heartbeat)。
 *
 * <p>云端的设备列表、在线判断与运维助手的设备排障都以心跳为准。心跳带上当前录制状态、各机位在线情况、
 * CV 进程状态、磁盘与内存,以及几项明显的异常(写入 lastError)。指标的历史走势仍走遥测上报。
 *
 * <p>心跳失败只记日志:连续失败时只在第一次记 WARN,恢复时记一次 INFO,不刷屏。
 */
@Slf4j
@Component
public class EdgeHeartbeatReporter {

    static final String PATH = "/api/ingest/edge/heartbeat";
    private static final String SERVICE_TOKEN_HEADER = "X-Service-Token";
    /** 磁盘剩余低于这个百分比时写入 lastError */
    static final double DISK_LOW_PERCENT = 5.0;

    private final EdgeProperties props;
    private final EdgeHeartbeatProperties heartbeat;
    private final ObjectProvider<CaptureService> capture;
    private final ObjectProvider<CvProcessManager> cv;
    private final ObjectProvider<CvChannelHandler> cvChannel;
    private final TelemetryCollector collector;
    private final RestClient restClient;

    private volatile boolean failing;

    public EdgeHeartbeatReporter(EdgeProperties props,
                                 EdgeHeartbeatProperties heartbeat,
                                 ObjectProvider<CaptureService> capture,
                                 ObjectProvider<CvProcessManager> cv,
                                 ObjectProvider<CvChannelHandler> cvChannel,
                                 TelemetryCollector collector) {
        this.props = props;
        this.heartbeat = heartbeat;
        this.capture = capture;
        this.cv = cv;
        this.cvChannel = cvChannel;
        this.collector = collector;
        this.restClient = buildClient(props);
    }

    private static RestClient buildClient(EdgeProperties props) {
        EdgeProperties.Cloud c = props.getCloud();
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(c.getConnectTimeoutMillis(), 1)))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofMillis(Math.max(c.getReadTimeoutMillis(), 1)));
        RestClient.Builder b = RestClient.builder().requestFactory(factory);
        if (c.getBaseUrl() != null && !c.getBaseUrl().isBlank()) {
            b.baseUrl(c.getBaseUrl());
        }
        if (c.getServiceToken() != null) {
            b.defaultHeader(SERVICE_TOKEN_HEADER, c.getServiceToken());
        }
        return b.build();
    }

    @Scheduled(fixedDelayString = "${hoopshake.edge.heartbeat.interval:30s}",
            initialDelayString = "${hoopshake.edge.heartbeat.initial-delay:5s}")
    public void report() {
        if (!heartbeat.isEnabled() || props.getCloud().getBaseUrl() == null
                || props.getCloud().getBaseUrl().isBlank()) {
            return;
        }
        Map<String, Object> body = buildBody();
        try {
            restClient.post().uri(PATH).body(body).retrieve().toBodilessEntity();
            if (failing) {
                failing = false;
                log.info("场边心跳恢复 edgeId={}", props.getEdgeId());
            }
        } catch (RuntimeException e) {
            if (!failing) {
                failing = true;
                log.warn("场边心跳上报失败,恢复前不再重复记录 edgeId={}: {}", props.getEdgeId(), e.getMessage());
            }
        }
    }

    Map<String, Object> buildBody() {
        Map<String, Object> metrics = new LinkedHashMap<>();
        List<String> problems = new ArrayList<>();
        String reportedStatus = "IDLE";

        StateResponse state = null;
        try {
            CaptureService cs = capture.getIfAvailable();
            state = cs == null ? null : cs.state();
        } catch (RuntimeException e) {
            problems.add("读取场边状态失败: " + e.getMessage());
        }
        if (state != null) {
            boolean recording = false;
            if (state.session() != null && state.session().state() != null) {
                reportedStatus = state.session().state().name();
                recording = "RECORDING".equals(reportedStatus);
                metrics.put("sessionId", str(state.session().sessionId()));
                metrics.put("sessionLessonId", str(state.session().lessonId()));
                metrics.put("sessionStartedAt", str(state.session().startedAt()));
            }
            if (state.lesson() != null) {
                metrics.put("lessonId", str(state.lesson().lessonId()));
                metrics.put("lessonTitle", state.lesson().title());
            }
            List<CameraState> cams = state.cameras() == null ? List.of() : state.cameras();
            List<String> offline = new ArrayList<>();
            List<String> noSignal = new ArrayList<>();
            for (CameraState cam : cams) {
                if (!cam.online()) {
                    offline.add(cam.camId());
                } else if (!cam.signal()) {
                    noSignal.add(cam.camId());
                }
            }
            metrics.put("camerasTotal", cams.size());
            metrics.put("camerasOnline", cams.size() - offline.size());
            metrics.put("camerasOffline", offline);
            metrics.put("camerasNoSignal", noSignal);
            if (recording && !offline.isEmpty()) {
                problems.add("录制中机位离线: " + String.join(",", offline));
            }
            if (state.capture() != null) {
                metrics.put("mediamtx", str(state.capture().mediamtx()));
                metrics.put("captureRecording", state.capture().recording());
                metrics.put("captureSource", state.capture().simulation() == null ? "DEVICE" : "FILE");
                if (state.capture().simulation() != null) {
                    metrics.put("simulatedFiles", state.capture().simulation().files());
                    // 运维台据此区分"在播放本地视频"与真实上课,不把测试数据当成现场问题
                    problems.add("采集来源为本地视频(模拟)");
                }
            }
            if (state.disk() != null) {
                long free = state.disk().freeBytes();
                long total = state.disk().totalBytes();
                double pct = total <= 0 ? 0 : Math.round(free * 1000.0 / total) / 10.0;
                metrics.put("diskFreeBytes", free);
                metrics.put("diskTotalBytes", total);
                metrics.put("diskFreePercent", pct);
                metrics.put("recordableMinutes", state.disk().estimatedRemainingMinutes());
                if (total > 0 && pct < DISK_LOW_PERCENT) {
                    problems.add("磁盘剩余 " + pct + "%");
                }
            }
        }

        CvProcessManager cvm = cv.getIfAvailable();
        if (cvm != null) {
            ProcessState cvState = cvm.state();
            metrics.put("cvState", str(cvState));
            metrics.put("cvSession", cvm.currentSession());
            metrics.put("cvRestartCount", cvm.restartCount());
            if (cvState == ProcessState.FAILED) {
                problems.add("CV 进程已停止重启(FAILED)");
            }
        }
        CvChannelHandler ch = cvChannel.getIfAvailable();
        if (ch != null) {
            metrics.put("cvWsConnected", ch.connected());
        }

        Runtime rt = Runtime.getRuntime();
        metrics.put("heapUsedBytes", rt.totalMemory() - rt.freeMemory());
        metrics.put("heapMaxBytes", rt.maxMemory());
        metrics.put("uptimeSeconds", ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
        try {
            var os = ManagementFactory.getPlatformMXBean(com.sun.management.OperatingSystemMXBean.class);
            double cpu = os.getProcessCpuLoad();
            if (cpu >= 0) {
                metrics.put("cpuPercent", Math.round(cpu * 1000.0) / 10.0);
            }
        } catch (RuntimeException ignore) {
            // 部分平台不提供
        }
        metrics.put("telemetryPending", collector.pendingCount());
        metrics.put("telemetryDropped", collector.droppedCount());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("deviceId", props.getEdgeId());
        put(body, "name", cut(heartbeat.getName(), 64));
        put(body, "courtId", cut(heartbeat.getCourtId(), 64));
        body.put("reportedStatus", cut(reportedStatus, 24));
        put(body, "appVersion", cut(appVersion(), 32));
        body.put("metrics", metrics);
        // 没有问题时显式传 null,云端据此清除上一次的 lastError
        body.put("lastError", problems.isEmpty() ? null : cut(String.join("; ", problems), 255));
        body.put("occurredAt", OffsetDateTime.now().toString());
        return body;
    }

    private String appVersion() {
        if (heartbeat.getAppVersion() != null && !heartbeat.getAppVersion().isBlank()) {
            return heartbeat.getAppVersion();
        }
        Package p = EdgeHeartbeatReporter.class.getPackage();
        return p == null ? null : p.getImplementationVersion();
    }

    private static void put(Map<String, Object> m, String k, Object v) {
        if (v != null) {
            m.put(k, v);
        }
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    private static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
