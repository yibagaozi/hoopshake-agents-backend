package com.cnsportiot.cloud.ops.service;

import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.*;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryAck;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryRequest;
import com.cnsportiot.contracts.common.PageResponse;

import java.time.OffsetDateTime;
import java.util.UUID;

public interface EdgeTelemetryService {
    EdgeTelemetryAck ingest(EdgeTelemetryRequest request);

    PageResponse<EdgeTelemetryLogResponse> logs(
            String edgeId, String level, String source, String processType, String processName,
            UUID runId, String sessionId, UUID lessonId, String cameraId, String keyword,
            OffsetDateTime from, OffsetDateTime to, int page, int size);

    PageResponse<EdgeTelemetryMetricResponse> metrics(
            String edgeId, String metricName, String sessionId, UUID lessonId, String cameraId,
            String processType, String processName, OffsetDateTime from, OffsetDateTime to,
            int page, int size);

    PageResponse<EdgeProcessRunResponse> runs(
            String edgeId, String processType, String processName, String status,
            OffsetDateTime from, OffsetDateTime to, int page, int size);

    EdgeTelemetrySummaryResponse summary(String edgeId, int windowHours);

    /** 首屏用的遥测简报 */
    EdgeTelemetryBrief brief(int windowHours);

    /** 单条日志全文;不存在返回 null */
    EdgeTelemetryLogResponse log(UUID id);

    /** 单次进程运行详情;不存在返回 null */
    EdgeProcessRunDetailResponse run(UUID runId, int recentLogs);

    /** 窗口内归并后的错误(或告警) */
    ErrorGroupListResponse topErrors(String edgeId, String level, int windowHours, int limit);

    /** 各指标的最新值 */
    MetricLatestResponse latestMetrics(String edgeId, int windowMinutes);

    /** 指标时间序列;bucketSeconds ≤ 0 时自动选择 */
    MetricSeriesResponse metricSeries(String edgeId, String metricName, String dimKey, String dimValue,
                                      OffsetDateTime from, OffsetDateTime to, int bucketSeconds);
}
