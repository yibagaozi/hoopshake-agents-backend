package com.cnsportiot.cloud.ops.dto;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 场边遥测运维查询响应 */
public final class EdgeTelemetryResponses {

    private EdgeTelemetryResponses() {}

    public record EdgeTelemetryLogResponse(
            UUID id,
            String eventId,
            String edgeId,
            OffsetDateTime occurredAt,
            String level,
            String source,
            String logger,
            String message,
            String errorClass,
            String errorMessage,
            String stackTrace,
            String processType,
            String processName,
            UUID runId,
            Long pid,
            String sessionId,
            UUID lessonId,
            String cameraId,
            String operation,
            Map<String, Object> attrs,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {}

    public record EdgeTelemetryMetricResponse(
            UUID id,
            String eventId,
            String edgeId,
            OffsetDateTime occurredAt,
            String metricName,
            Double value,
            String unit,
            String sessionId,
            UUID lessonId,
            String cameraId,
            String processType,
            String processName,
            Map<String, Object> dims,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {}

    public record EdgeProcessRunResponse(
            UUID id,
            UUID runId,
            String edgeId,
            String processType,
            String processName,
            String command,
            String workDir,
            OffsetDateTime startedAt,
            OffsetDateTime finishedAt,
            Long durationMs,
            Long pid,
            Integer exitCode,
            String status,
            Long timeoutMs,
            Integer restartCount,
            Map<String, Object> attrs,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {}

    /**
     * 遥测摘要。
     *
     * @param runningRuns     当前处于 STARTING/RUNNING 的进程运行数,不受时间窗口限制
     * @param failedRuns      窗口内以 FAILED/TIMEOUT/START_FAILED/INTERRUPTED 结束的运行数
     * @param activeRuns      当前处于 STARTING/RUNNING 的运行(最多 20 条)。设备离线时这些记录的真实状态未知
     * @param topErrors       窗口内按来源与错误内容归并后出现最多的错误(最多 5 组)
     * @param byEdge          窗口内各设备的遥测统计;指定 edgeId 时只有该设备
     * @param lastTelemetryAt 窗口内最近一次收到日志或指标的时间
     */
    public record EdgeTelemetrySummaryResponse(
            OffsetDateTime generatedAt,
            OffsetDateTime since,
            String edgeId,
            long totalLogs,
            long errorLogs,
            long warnLogs,
            long infoLogs,
            long totalMetrics,
            long totalRuns,
            long runningRuns,
            long failedRuns,
            List<EdgeProcessRunResponse> latestRuns,
            List<EdgeTelemetryLogResponse> latestErrorLogs,
            List<EdgeProcessRunResponse> activeRuns,
            List<ErrorGroup> topErrors,
            List<EdgeStat> byEdge,
            OffsetDateTime lastTelemetryAt) {

        public EdgeTelemetrySummaryResponse(
                OffsetDateTime generatedAt, OffsetDateTime since, String edgeId,
                long totalLogs, long errorLogs, long warnLogs, long infoLogs, long totalMetrics,
                long totalRuns, long runningRuns, long failedRuns,
                List<EdgeProcessRunResponse> latestRuns, List<EdgeTelemetryLogResponse> latestErrorLogs) {
            this(generatedAt, since, edgeId, totalLogs, errorLogs, warnLogs, infoLogs, totalMetrics,
                    totalRuns, runningRuns, failedRuns, latestRuns, latestErrorLogs,
                    List.of(), List.of(), List.of(), null);
        }
    }

    /**
     * 单台设备在窗口内的遥测统计。
     *
     * @param lastLogAt    最近一条日志的时间;窗口内没有日志为 null
     * @param lastMetricAt 最近一条指标的时间;窗口内没有指标为 null
     */
    public record EdgeStat(
            String edgeId,
            long totalLogs,
            long errorLogs,
            long warnLogs,
            OffsetDateTime lastLogAt,
            long totalMetrics,
            OffsetDateTime lastMetricAt,
            long totalRuns,
            long failedRuns) {}

    /**
     * 归并后的一组错误。归并键为设备、进程类型、异常类与错误内容前 160 个字符(数字替换为 N)。
     *
     * @param signature    归并用的错误内容
     * @param sampleLogId  该组最近一条日志的 id,可用 GET /api/ops/edge/telemetry/logs/{id} 查看全文
     * @param sampleMessage 该组最近一条日志的内容(前 300 个字符)
     */
    public record ErrorGroup(
            String edgeId,
            String processType,
            String errorClass,
            String signature,
            long count,
            OffsetDateTime firstAt,
            OffsetDateTime lastAt,
            UUID sampleLogId,
            String sampleMessage) {}

    public record ErrorGroupListResponse(
            OffsetDateTime since,
            String edgeId,
            String level,
            List<ErrorGroup> groups) {}

    /** 某个指标在某台设备上的最新值。dims 相同的指标视为同一条曲线 */
    public record MetricLatestItem(
            String edgeId,
            String metricName,
            Map<String, Object> dims,
            Double value,
            String unit,
            OffsetDateTime occurredAt) {}

    public record MetricLatestResponse(
            OffsetDateTime since,
            String edgeId,
            List<MetricLatestItem> items) {}

    /**
     * 指标时间序列上的一个点,覆盖 [t, t + bucketSeconds)。
     *
     * @param last 桶内最后一个值。累计计数类指标(名字以 .total 或 .count 结尾)应取 last
     */
    public record MetricSeriesPoint(
            OffsetDateTime t,
            double avg,
            double min,
            double max,
            double last,
            long count) {}

    public record MetricSeries(String edgeId, List<MetricSeriesPoint> points) {}

    public record MetricSeriesResponse(
            String metricName,
            String unit,
            OffsetDateTime from,
            OffsetDateTime to,
            int bucketSeconds,
            List<MetricSeries> series) {}

    /**
     * 首屏遥测简报。
     *
     * @param edgesReporting  窗口内有遥测上报的设备数
     * @param activeRuns      当前处于 STARTING/RUNNING 的进程运行数
     */
    public record EdgeTelemetryBrief(
            int windowHours,
            long edgesReporting,
            long errorLogs,
            long warnLogs,
            long failedRuns,
            long activeRuns,
            OffsetDateTime lastTelemetryAt) {}

    /** 单次进程运行的详情:运行记录、各级别日志条数、最近的日志 */
    public record EdgeProcessRunDetailResponse(
            EdgeProcessRunResponse run,
            long errorLogs,
            long warnLogs,
            long totalLogs,
            List<EdgeTelemetryLogResponse> recentLogs) {}
}