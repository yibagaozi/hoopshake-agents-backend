package com.cnsportiot.edge.telemetry;

import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.cv.CvProcessManager;
import com.cnsportiot.edge.domain.enums.ProcessState;
import com.cnsportiot.edge.domain.enums.SessionState;
import com.cnsportiot.edge.dto.ConsoleDtos.CameraState;
import com.cnsportiot.edge.dto.ConsoleDtos.CaptureState;
import com.cnsportiot.edge.dto.ConsoleDtos.DiskState;
import com.cnsportiot.edge.dto.ConsoleDtos.StateResponse;
import com.cnsportiot.edge.dto.SessionDtos.SessionResponse;
import com.cnsportiot.edge.realtime.CvChannelHandler;
import com.cnsportiot.edge.service.CaptureService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EdgeHeartbeatReporterTest {

    private HttpServer server;
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> tokens = new CopyOnWriteArrayList<>();
    private final AtomicInteger status = new AtomicInteger(200);
    private EdgeProperties props;
    private EdgeHeartbeatProperties hb;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(EdgeHeartbeatReporter.PATH, ex -> {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            tokens.add(ex.getRequestHeaders().getFirst("X-Service-Token"));
            byte[] resp = "{\"code\":0}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status.get(), resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        server.start();
        props = new EdgeProperties();
        props.setEdgeId("edge-07");
        props.getCloud().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        props.getCloud().setServiceToken("tok");
        hb = new EdgeHeartbeatProperties();
        hb.setName("一号馆");
        hb.setAppVersion("1.2.3");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }

    private EdgeHeartbeatReporter reporter(StateResponse state, ProcessState cvState) {
        CaptureService capture = mock(CaptureService.class);
        when(capture.state()).thenReturn(state);
        CvProcessManager cv = mock(CvProcessManager.class);
        when(cv.state()).thenReturn(cvState);
        when(cv.restartCount()).thenReturn(3);
        CvChannelHandler ch = mock(CvChannelHandler.class);
        when(ch.connected()).thenReturn(true);
        TelemetryCollector collector = mock(TelemetryCollector.class);
        when(collector.pendingCount()).thenReturn(12);
        return new EdgeHeartbeatReporter(props, hb, provider(capture), provider(cv), provider(ch), collector);
    }

    private static StateResponse recordingState(long freeBytes) {
        SessionResponse session = mock(SessionResponse.class);
        when(session.state()).thenReturn(SessionState.RECORDING);
        when(session.sessionId()).thenReturn(UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001"));
        List<CameraState> cams = List.of(
                new CameraState("cam_01", "side", true, true, true, 25.0, ProcessState.RUNNING, "rtsp://a"),
                new CameraState("cam_02", "side", false, false, false, 0.0, ProcessState.FAILED, "rtsp://b"),
                new CameraState("cam_03", "side", false, true, false, 25.0, ProcessState.RUNNING, "rtsp://c"));
        return new StateResponse("edge-07", null, session, cams,
                new CaptureState(ProcessState.RUNNING, true, Map.of()),
                new DiskState(freeBytes, 1000L, 30));
    }

    @Test
    void report_sendsDeviceStateWithToken() {
        reporter(recordingState(400L), ProcessState.RUNNING).report();

        assertThat(tokens).containsExactly("tok");
        String body = bodies.get(0);
        assertThat(body).contains("\"deviceId\":\"edge-07\"")
                .contains("\"name\":\"一号馆\"")
                .contains("\"reportedStatus\":\"RECORDING\"")
                .contains("\"appVersion\":\"1.2.3\"")
                .contains("\"camerasTotal\":3")
                .contains("\"camerasOnline\":2")
                .contains("\"camerasOffline\":[\"cam_02\"]")
                .contains("\"camerasNoSignal\":[\"cam_03\"]")
                .contains("\"diskFreePercent\":40.0")
                .contains("\"cvState\":\"RUNNING\"")
                .contains("\"cvRestartCount\":3")
                .contains("\"cvWsConnected\":true")
                .contains("\"telemetryPending\":12")
                .contains("录制中机位离线: cam_02");
    }

    @Test
    void report_flagsLowDiskAndFailedCv_andClearsLastErrorWhenHealthy() {
        reporter(recordingState(20L), ProcessState.FAILED).report();
        assertThat(bodies.get(0)).contains("磁盘剩余 2.0%").contains("CV 进程已停止重启");

        StateResponse idle = new StateResponse("edge-07", null, null, List.of(), null, new DiskState(900L, 1000L, 99));
        reporter(idle, ProcessState.STOPPED).report();
        assertThat(bodies.get(1)).contains("\"reportedStatus\":\"IDLE\"").contains("\"lastError\":null");
    }

    @Test
    void report_marksSimulatedCaptureSource() {
        StateResponse sim = new StateResponse("edge-07", null, null, List.of(),
                new CaptureState(ProcessState.RUNNING, false, Map.of(),
                        new com.cnsportiot.edge.dto.ConsoleDtos.SimulationState(
                                Map.of("cam_01", "v3/1-1.mkv"), 0, false, true, java.time.OffsetDateTime.now())),
                new DiskState(900L, 1000L, 99));
        reporter(sim, ProcessState.RUNNING).report();
        assertThat(bodies.get(0)).contains("\"captureSource\":\"FILE\"")
                .contains("\"simulatedFiles\":{\"cam_01\":\"v3/1-1.mkv\"}")
                .contains("采集来源为本地视频(模拟)");

        reporter(recordingState(400L), ProcessState.RUNNING).report();
        assertThat(bodies.get(1)).contains("\"captureSource\":\"DEVICE\"");
    }

    @Test
    void report_survivesCloudErrors_andStateFailures() {
        status.set(503);
        CaptureService broken = mock(CaptureService.class);
        when(broken.state()).thenThrow(new IllegalStateException("registry down"));
        EdgeHeartbeatReporter r = new EdgeHeartbeatReporter(props, hb, provider(broken), provider(null),
                provider(null), mock(TelemetryCollector.class));

        assertThatCode(r::report).doesNotThrowAnyException();
        assertThat(bodies.get(0)).contains("读取场边状态失败: registry down");
    }

    @Test
    void report_skippedWhenDisabledOrNoCloud() {
        hb.setEnabled(false);
        reporter(recordingState(400L), ProcessState.RUNNING).report();
        hb.setEnabled(true);
        props.getCloud().setBaseUrl(" ");
        reporter(recordingState(400L), ProcessState.RUNNING).report();
        assertThat(bodies).isEmpty();
    }
}
