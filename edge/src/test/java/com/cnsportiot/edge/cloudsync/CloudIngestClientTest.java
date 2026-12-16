package com.cnsportiot.edge.cloudsync;

import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.exception.EdgeErrorCode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 走真实 HTTP 的客户端行为:待发队列靠"云端拒绝"与"云端不可达"的区分决定重试还是放弃,
 * 超时必须生效(否则云端挂起会把定时任务线程一直占住)。
 */
class CloudIngestClientTest {

    private static final UUID SID = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001");

    private HttpServer server;
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicInteger delayMillis = new AtomicInteger(0);
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicReference<String> lastToken = new AtomicReference<>();
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private CloudIngestClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            lastBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            lastToken.set(ex.getRequestHeaders().getFirst("X-Service-Token"));
            lastPath.set(ex.getRequestMethod() + " " + ex.getRequestURI().getPath());
            try {
                Thread.sleep(delayMillis.get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] out = "{\"code\":0}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status.get(), out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        client = new CloudIngestClient(props("http://127.0.0.1:" + server.getAddress().getPort()));
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private static EdgeProperties props(String baseUrl) {
        EdgeProperties p = new EdgeProperties();
        p.getCloud().setBaseUrl(baseUrl);
        p.getCloud().setServiceToken("tok");
        p.getCloud().setConnectTimeoutMillis(500);
        p.getCloud().setReadTimeoutMillis(400);
        return p;
    }

    private static EdgeErrorCode codeOf(Throwable t) {
        return (EdgeErrorCode) ((BusinessException) t).errorCode();
    }

    @Test
    void success_sendsTokenAndBody_andReplaceFlagOnlyWhenAsked() {
        client.pushActionClips(SID, List.of(Map.of("clipIndex", 0)));
        assertThat(lastPath.get()).isEqualTo("POST /api/ingest/action-clips");
        assertThat(lastToken.get()).isEqualTo("tok");
        assertThat(lastBody.get()).contains("\"sessionId\":\"" + SID + "\"").doesNotContain("replaceExisting");

        client.pushActionClips(SID, List.of(Map.of("clipIndex", 0)), true);
        assertThat(lastBody.get()).contains("\"replaceExisting\":true");

        client.reportSession(SID, Map.of("status", "CREATED"));
        assertThat(lastPath.get()).isEqualTo("PUT /api/ingest/sessions/" + SID);
    }

    @Test
    void badRequest_isRejected_notRetryable() {
        for (int s : List.of(400, 404, 409, 422)) {
            status.set(s);
            assertThatThrownBy(() -> client.pushFeedback(SID, List.of(Map.of("eventId", "e"))))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(codeOf(e)).as("HTTP " + s).isEqualTo(EdgeErrorCode.CLOUD_REJECTED));
        }
    }

    @Test
    void serverErrors_authAndThrottling_areUnreachable_soTheyGetRetried() {
        for (int s : List.of(500, 502, 503, 401, 403, 429)) {
            status.set(s);
            assertThatThrownBy(() -> client.reportSession(SID, Map.of("status", "CREATED")))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(codeOf(e)).as("HTTP " + s).isEqualTo(EdgeErrorCode.CLOUD_UNREACHABLE));
        }
    }

    @Test
    void readTimeout_isEnforced() {
        delayMillis.set(3000);
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> client.pushActionClips(SID, List.of(Map.of("clipIndex", 0))))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo(EdgeErrorCode.CLOUD_UNREACHABLE));
        assertThat((System.nanoTime() - t0) / 1_000_000).isLessThan(2500);
    }

    @Test
    void connectionRefused_isUnreachable_andEmptyBatchesAreNoOps() {
        int port = server.getAddress().getPort();
        server.stop(0);
        CloudIngestClient down = new CloudIngestClient(props("http://127.0.0.1:" + port));
        assertThatThrownBy(() -> down.reportSession(SID, Map.of("status", "CREATED")))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo(EdgeErrorCode.CLOUD_UNREACHABLE));
        assertThatCode(() -> down.pushActionClips(SID, List.of())).doesNotThrowAnyException();
    }
}
