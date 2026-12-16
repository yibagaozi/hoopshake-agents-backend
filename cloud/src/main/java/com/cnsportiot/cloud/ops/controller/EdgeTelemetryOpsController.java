package com.cnsportiot.cloud.ops.controller;

import com.cnsportiot.cloud.annotation.RequireRole;
import com.cnsportiot.cloud.domain.enums.Role;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.*;
import com.cnsportiot.cloud.ops.service.EdgeTelemetryService;
import com.cnsportiot.contracts.common.ApiResponse;
import com.cnsportiot.contracts.common.PageResponse;
import com.cnsportiot.contracts.error.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * 场边遥测运维查询(ADMIN)。
 *
 * <p>时间参数为 ISO-8601 带时区偏移的格式,例如 {@code 2026-12-02T08:00:00+08:00}。
 * 放在查询串里时 {@code +} 需要编码为 {@code %2B},否则会被当成空格。
 */
@RestController
@RequestMapping("/api/ops/edge/telemetry")
@RequireRole(Role.ADMIN)
@RequiredArgsConstructor
public class EdgeTelemetryOpsController {

    private final EdgeTelemetryService telemetryService;

    @GetMapping("/summary")
    public ApiResponse<EdgeTelemetrySummaryResponse> summary(
            @RequestParam(required = false) String edgeId,
            @RequestParam(name = "windowHours", defaultValue = "24") int windowHours) {
        return ApiResponse.ok(telemetryService.summary(edgeId, windowHours));
    }

    @GetMapping("/logs")
    public ApiResponse<PageResponse<EdgeTelemetryLogResponse>> logs(
            @RequestParam(required = false) String edgeId,
            @RequestParam(required = false) String level,
            @RequestParam(required = false) String source,
            @RequestParam(required = false) String processType,
            @RequestParam(required = false) String processName,
            @RequestParam(required = false) UUID runId,
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) UUID lessonId,
            @RequestParam(required = false) String cameraId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(telemetryService.logs(edgeId, level, source, processType,
                processName, runId, sessionId, lessonId, cameraId, keyword, from, to, page, size));
    }

    @GetMapping("/metrics")
    public ApiResponse<PageResponse<EdgeTelemetryMetricResponse>> metrics(
            @RequestParam(required = false) String edgeId,
            @RequestParam(required = false) String metricName,
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) UUID lessonId,
            @RequestParam(required = false) String cameraId,
            @RequestParam(required = false) String processType,
            @RequestParam(required = false) String processName,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(telemetryService.metrics(edgeId, metricName, sessionId, lessonId,
                cameraId, processType, processName, from, to, page, size));
    }

    @GetMapping("/runs")
    public ApiResponse<PageResponse<EdgeProcessRunResponse>> runs(
            @RequestParam(required = false) String edgeId,
            @RequestParam(required = false) String processType,
            @RequestParam(required = false) String processName,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(telemetryService.runs(edgeId, processType, processName,
                status, from, to, page, size));
    }

    /** 首屏简报:窗口内有上报的设备数、错误与告警条数、失败运行数、当前运行数 */
    @GetMapping("/brief")
    public ApiResponse<EdgeTelemetryBrief> brief(
            @RequestParam(name = "windowHours", defaultValue = "24") int windowHours) {
        return ApiResponse.ok(telemetryService.brief(windowHours));
    }

    /** 单条日志全文(含完整堆栈) */
    @GetMapping("/logs/{id}")
    public ApiResponse<EdgeTelemetryLogResponse> log(@PathVariable UUID id) {
        EdgeTelemetryLogResponse r = telemetryService.log(id);
        if (r == null) {
            throw BusinessException.notFound("日志不存在: " + id);
        }
        return ApiResponse.ok(r);
    }

    /** 单次进程运行:运行记录、各级别日志条数、最近的日志 */
    @GetMapping("/runs/{runId}")
    public ApiResponse<EdgeProcessRunDetailResponse> run(
            @PathVariable UUID runId,
            @RequestParam(name = "recentLogs", defaultValue = "20") int recentLogs) {
        EdgeProcessRunDetailResponse r = telemetryService.run(runId, recentLogs);
        if (r == null) {
            throw BusinessException.notFound("进程运行记录不存在: " + runId);
        }
        return ApiResponse.ok(r);
    }

    /** 窗口内归并后的错误,按出现次数倒序。level 可为 ERROR(默认)或 WARN */
    @GetMapping("/errors/top")
    public ApiResponse<ErrorGroupListResponse> topErrors(
            @RequestParam(required = false) String edgeId,
            @RequestParam(required = false) String level,
            @RequestParam(name = "windowHours", defaultValue = "24") int windowHours,
            @RequestParam(defaultValue = "20") int limit) {
        return ApiResponse.ok(telemetryService.topErrors(edgeId, level, windowHours, limit));
    }

    /** 各指标的最新值,用于设备详情页的当前状态卡片 */
    @GetMapping("/metrics/latest")
    public ApiResponse<MetricLatestResponse> latestMetrics(
            @RequestParam(required = false) String edgeId,
            @RequestParam(name = "windowMinutes", defaultValue = "60") int windowMinutes) {
        return ApiResponse.ok(telemetryService.latestMetrics(edgeId, windowMinutes));
    }

    /**
     * 指标时间序列,按设备分组。默认取最近 6 小时;bucketSeconds 不传时自动选择,
     * 跨度最长 31 天,每条序列最多 1500 个点。dimKey/dimValue 用于只取某个维度,
     * 例如 metricName=cv.ws.event.count&dimKey=type&dimValue=action_finalized。
     */
    @GetMapping("/metrics/series")
    public ApiResponse<MetricSeriesResponse> metricSeries(
            @RequestParam(required = false) String edgeId,
            @RequestParam String metricName,
            @RequestParam(required = false) String dimKey,
            @RequestParam(required = false) String dimValue,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            @RequestParam(name = "bucketSeconds", defaultValue = "0") int bucketSeconds) {
        return ApiResponse.ok(telemetryService.metricSeries(edgeId, metricName, dimKey, dimValue,
                from, to, bucketSeconds));
    }
}
