package com.cnsportiot.cloud.ops.service.impl;

import com.cnsportiot.cloud.ops.dto.EdgeTelemetryAck;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryRequest;
import com.cnsportiot.cloud.ops.entity.EdgeProcessRun;
import com.cnsportiot.cloud.ops.entity.EdgeTelemetryLog;
import com.cnsportiot.cloud.ops.entity.EdgeTelemetryMetric;
import com.cnsportiot.cloud.ops.repository.EdgeProcessRunRepository;
import com.cnsportiot.cloud.ops.repository.EdgeTelemetryLogRepository;
import com.cnsportiot.cloud.ops.repository.EdgeTelemetryMetricRepository;
import com.cnsportiot.cloud.ops.repository.EdgeTelemetryQueries;
import com.cnsportiot.contracts.error.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class EdgeTelemetryServiceImplTest {

    private FakeRepository<EdgeTelemetryLog> logStore;
    private FakeRepository<EdgeTelemetryMetric> metricStore;
    private FakeRepository<EdgeProcessRun> runStore;
    private EdgeTelemetryServiceImpl service;
    private EdgeDevicePresence presence;
    private EdgeTelemetryQueries queries;

    @BeforeEach
    void setup() {
        logStore = new FakeRepository<>();
        metricStore = new FakeRepository<>();
        runStore = new FakeRepository<>();
        presence = mock(EdgeDevicePresence.class);
        queries = mock(EdgeTelemetryQueries.class);
        service = new EdgeTelemetryServiceImpl(
                logStore.proxy(EdgeTelemetryLogRepository.class),
                metricStore.proxy(EdgeTelemetryMetricRepository.class),
                runStore.proxy(EdgeProcessRunRepository.class),
                queries, presence);
    }

    private static EdgeTelemetryRequest.LogItem log(String eventId, OffsetDateTime at, String level, String errorMessage) {
        return new EdgeTelemetryRequest.LogItem(eventId, at, level, "java", null, "msg", null, errorMessage,
                null, null, null, null, null, null, null, null, null, null);
    }

    private static EdgeTelemetryRequest.MetricItem metric(String eventId, OffsetDateTime at, String name, Double value) {
        return new EdgeTelemetryRequest.MetricItem(eventId, at, name, value, null, null, null, null, null, null, null);
    }

    @Test
    void ingest_badItemsAreSkipped_restOfBatchIsStored() {
        OffsetDateTime now = OffsetDateTime.now();
        UUID runId = UUID.randomUUID();
        EdgeTelemetryAck ack = service.ingest(new EdgeTelemetryRequest("edge-01", now,
                List.of(log("ok-1", now, "ERROR", null), log("no-time", null, "ERROR", null), log(" ", now, "INFO", null)),
                List.of(metric("m-ok", now, "disk.free.ratio", 42.0), metric("m-nan", now, "x", Double.NaN),
                        metric("m-null", now, "x", null)),
                List.of(new EdgeTelemetryRequest.RunItem(runId, null, null, null, null, now, null, null,
                                null, null, null, null, null, null),
                        new EdgeTelemetryRequest.RunItem(UUID.randomUUID(), "cv", "cv", null, null, null, null,
                                null, null, null, "RUNNING", null, null, null))));

        assertThat(ack.acceptedLogs()).isEqualTo(1);
        assertThat(ack.acceptedMetrics()).isEqualTo(1);
        assertThat(ack.acceptedRuns()).isEqualTo(1);
        assertThat(ack.rejectedItems()).isEqualTo(5);
        assertThat(ack.rejectReasons()).hasSize(5);
        assertThat(logStore.saved).extracting(EdgeTelemetryLog::getEventId).containsExactly("ok-1");
        assertThat(metricStore.saved).extracting(EdgeTelemetryMetric::getMetricName).containsExactly("disk.free.ratio");
        // 缺省的进程类型、名称与状态被补齐,而不是让整批失败
        assertThat(runStore.saved).singleElement().satisfies(r -> {
            assertThat(r.getProcessType()).isEqualTo("unknown");
            assertThat(r.getProcessName()).isEqualTo("unknown");
            assertThat(r.getStatus()).isEqualTo("UNKNOWN");
        });
    }

    @Test
    void ingest_overlongFieldsAreTruncated_andLevelsNormalized() {
        OffsetDateTime now = OffsetDateTime.now();
        String longError = "e".repeat(10_000);
        service.ingest(new EdgeTelemetryRequest("edge-01", now,
                List.of(log("w", now, "warning", longError), log("c", now, "CRITICAL", null)), null, null));

        assertThat(logStore.saved).hasSize(2);
        assertThat(logStore.saved.get(0).getLevel()).isEqualTo("WARN");
        assertThat(logStore.saved.get(0).getErrorMessage()).hasSize(TelemetrySanitizer.ERROR_MESSAGE_MAX);
        assertThat(logStore.saved.get(1).getLevel()).isEqualTo("ERROR");
    }

    @Test
    void ingest_duplicatesWithinOneBatch_areStoredOnce() {
        OffsetDateTime now = OffsetDateTime.now();
        UUID runId = UUID.randomUUID();
        EdgeTelemetryAck ack = service.ingest(new EdgeTelemetryRequest("edge-01", now,
                List.of(log("same", now, "INFO", null), log("same", now, "INFO", null)),
                List.of(metric("m", now, "a", 1.0), metric("m", now, "a", 2.0)),
                List.of(new EdgeTelemetryRequest.RunItem(runId, "batch", "x.py", null, null, now, null, null,
                                null, null, "RUNNING", null, null, null),
                        new EdgeTelemetryRequest.RunItem(runId, "batch", "x.py", null, null, now, now, 5L,
                                null, 0, "SUCCEEDED", null, null, null))));

        assertThat(logStore.saved).hasSize(1);
        assertThat(metricStore.saved).singleElement().satisfies(m -> assertThat(m.getValue()).isEqualTo(2.0));
        assertThat(runStore.saved).singleElement().satisfies(r -> assertThat(r.getStatus()).isEqualTo("SUCCEEDED"));
        assertThat(ack.acceptedLogs()).isEqualTo(1);
        assertThat(ack.duplicatedLogs()).isEqualTo(1);
        assertThat(ack.duplicatedMetrics()).isEqualTo(1);
    }

    @Test
    void ingest_refreshesDevicePresence_andSurvivesPresenceFailure() {
        OffsetDateTime now = OffsetDateTime.now();
        doThrow(new IllegalStateException("unique violation")).when(presence).touch(eq("edge-09"), any());

        EdgeTelemetryAck ack = service.ingest(new EdgeTelemetryRequest("edge-09", now,
                List.of(log("a", now, "INFO", null)), null, null));

        verify(presence).touch(eq("edge-09"), any());
        assertThat(ack.acceptedLogs()).isEqualTo(1);
    }

    @Test
    void chooseBucket_autoPicksNiceWidth_andRespectsPointCap() {
        assertThat(EdgeTelemetryServiceImpl.chooseBucket(6 * 3600, 0)).isEqualTo(300);      // 6 小时 → 5 分钟
        assertThat(EdgeTelemetryServiceImpl.chooseBucket(3600, 0)).isEqualTo(30);
        assertThat(EdgeTelemetryServiceImpl.chooseBucket(60, 0)).isEqualTo(10);             // 下限 10 秒
        assertThat(EdgeTelemetryServiceImpl.chooseBucket(31L * 86400, 0)).isEqualTo(43200);
        assertThat(EdgeTelemetryServiceImpl.chooseBucket(3600, 60)).isEqualTo(60);          // 指定值照用
        assertThat(EdgeTelemetryServiceImpl.chooseBucket(31L * 86400, 10))                  // 点数超上限时放大
                .isEqualTo((int) Math.ceil(31.0 * 86400 / EdgeTelemetryServiceImpl.MAX_SERIES_POINTS));
    }

    @Test
    void metricSeries_validatesArguments_andClampsSpan() {
        OffsetDateTime to = OffsetDateTime.now();
        assertThatThrownBy(() -> service.metricSeries(null, " ", null, null, null, null, 0))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.metricSeries(null, "cpu", null, null, to, to.minusHours(1), 0))
                .isInstanceOf(BusinessException.class);

        var r = service.metricSeries("edge-01", "cpu", null, null, to.minusDays(90), to, 0);
        assertThat(r.from()).isEqualTo(to.minus(EdgeTelemetryServiceImpl.MAX_SERIES_SPAN));
        verify(queries).series(eq("edge-01"), eq("cpu"), eq(null), eq(null),
                eq(to.minus(EdgeTelemetryServiceImpl.MAX_SERIES_SPAN)), eq(to), eq(43200), any());
    }

    @Test
    void ingest_savesLogMetricAndRun() {
        UUID runId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        EdgeTelemetryRequest request = new EdgeTelemetryRequest(
                "edge-01", now,
                List.of(new EdgeTelemetryRequest.LogItem(
                        "log-1", now, "ERROR", "python", null, "boom",
                        "ValueError", "bad", "trace", "cv", "cv", runId,
                        123L, "lesson-1", null, "cam_01", null, null)),
                List.of(new EdgeTelemetryRequest.MetricItem(
                        "metric-1", now, "cv.ws.received.total", 10.0, "count",
                        "lesson-1", null, null, "cv", "cv", null)),
                List.of(new EdgeTelemetryRequest.RunItem(
                        runId, "cv", "cv", "python run", null, now, now,
                        100L, 123L, 0, "SUCCEEDED", null, null, null)));

        EdgeTelemetryAck ack = service.ingest(request);

        assertThat(ack.acceptedLogs()).isEqualTo(1);
        assertThat(ack.acceptedMetrics()).isEqualTo(1);
        assertThat(ack.acceptedRuns()).isEqualTo(1);
        assertThat(logStore.saved).singleElement().satisfies(entity -> {
            assertThat(entity.getEdgeId()).isEqualTo("edge-01");
            assertThat(entity.getLevel()).isEqualTo("ERROR");
            assertThat(entity.getSource()).isEqualTo("PYTHON");
            assertThat(entity.getAttrs()).isEmpty();
        });
        assertThat(metricStore.saved).singleElement().satisfies(entity -> {
            assertThat(entity.getMetricName()).isEqualTo("cv.ws.received.total");
            assertThat(entity.getValue()).isEqualTo(10.0);
            assertThat(entity.getDims()).isEmpty();
        });
        assertThat(runStore.saved).singleElement().satisfies(entity -> {
            assertThat(entity.getRunId()).isEqualTo(runId);
            assertThat(entity.getStatus()).isEqualTo("SUCCEEDED");
            assertThat(entity.getAttrs()).isEmpty();
        });
    }

    @Test
    void ingest_isIdempotentByEventAndRunId() {
        UUID runId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        EdgeTelemetryLog existingLog = EdgeTelemetryLog.builder().eventId("log-1").build();
        EdgeTelemetryMetric existingMetric = EdgeTelemetryMetric.builder().eventId("metric-1").build();
        EdgeProcessRun existingRun = EdgeProcessRun.builder().runId(runId).build();
        logStore.put("log-1", existingLog);
        metricStore.put("metric-1", existingMetric);
        runStore.put(runId, existingRun);

        EdgeTelemetryAck ack = service.ingest(new EdgeTelemetryRequest(
                "edge-01", now,
                List.of(new EdgeTelemetryRequest.LogItem(
                        "log-1", now, "ERROR", "java", null, "boom", null, null, null,
                        null, null, null, null, null, null, null, null, null)),
                List.of(new EdgeTelemetryRequest.MetricItem(
                        "metric-1", now, "metric", 1.0, null, null, null, null, null, null, null)),
                List.of(new EdgeTelemetryRequest.RunItem(
                        runId, "cv", "cv", null, null, now, null, null,
                        null, null, "RUNNING", null, null, null))));

        assertThat(ack.duplicatedLogs()).isEqualTo(1);
        assertThat(ack.duplicatedMetrics()).isEqualTo(1);
        assertThat(ack.updatedRuns()).isEqualTo(1);
        assertThat(ack.acceptedLogs()).isZero();
        assertThat(ack.acceptedMetrics()).isZero();
        assertThat(ack.acceptedRuns()).isZero();
        assertThat(existingLog.getMessage()).isEqualTo("boom");
        assertThat(existingMetric.getValue()).isEqualTo(1.0);
        assertThat(existingRun.getStatus()).isEqualTo("RUNNING");
    }

    private static final class FakeRepository<T> {
        private final Map<Object, T> entities = new HashMap<>();
        private final List<T> saved = new ArrayList<>();

        private void put(Object key, T entity) {
            entities.put(key, entity);
        }

        @SuppressWarnings("unchecked")
        private <R> R proxy(Class<R> type) {
            return (R) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if ("findByEventId".equals(name) || "findByRunId".equals(name)) {
                            return Optional.ofNullable(entities.get(args[0]));
                        }
                        if ("saveAll".equals(name)) {
                            for (Object entity : (Iterable<?>) args[0]) {
                                saved.add((T) entity);
                            }
                            return args[0];
                        }
                        if ("save".equals(name)) {
                            saved.add((T) args[0]);
                            return args[0];
                        }
                        if ("toString".equals(name)) {
                            return "FakeRepository[" + type.getSimpleName() + "]";
                        }
                        if ("hashCode".equals(name)) {
                            return System.identityHashCode(proxy);
                        }
                        if ("equals".equals(name)) {
                            return proxy == args[0];
                        }
                        throw new UnsupportedOperationException(method.toString());
                    });
        }
    }
}
