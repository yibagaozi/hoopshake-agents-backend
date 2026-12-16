package com.cnsportiot.cloud.ops.service.impl;

import com.cnsportiot.cloud.ops.dto.EdgeTelemetryAck;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryRequest;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.*;
import com.cnsportiot.cloud.ops.entity.EdgeProcessRun;
import com.cnsportiot.cloud.ops.entity.EdgeTelemetryLog;
import com.cnsportiot.cloud.ops.entity.EdgeTelemetryMetric;
import com.cnsportiot.cloud.ops.repository.EdgeProcessRunRepository;
import com.cnsportiot.cloud.ops.repository.EdgeTelemetryLogRepository;
import com.cnsportiot.cloud.ops.repository.EdgeTelemetryMetricRepository;
import com.cnsportiot.cloud.ops.repository.EdgeTelemetryQueries;
import com.cnsportiot.cloud.ops.service.EdgeTelemetryService;
import com.cnsportiot.contracts.common.PageResponse;
import com.cnsportiot.cloud.common.PageResponses;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class EdgeTelemetryServiceImpl implements EdgeTelemetryService {

    /** 摘要与聚合查询的最大回看窗口(小时) */
    static final int MAX_WINDOW_HOURS = 720;
    /** 时间序列的最大跨度 */
    static final Duration MAX_SERIES_SPAN = Duration.ofDays(31);
    /** 单条序列最多的点数 */
    static final int MAX_SERIES_POINTS = 1500;
    private static final int[] NICE_BUCKETS = {
            10, 15, 30, 60, 120, 300, 600, 900, 1800, 3600, 7200, 10800, 21600, 43200, 86400};
    private static final int MAX_REJECT_REASONS = 5;

    private final EdgeTelemetryLogRepository logRepository;
    private final EdgeTelemetryMetricRepository metricRepository;
    private final EdgeProcessRunRepository runRepository;
    private final EdgeTelemetryQueries queries;
    private final EdgeDevicePresence presence;

    /** 趋势图按这个时区对齐整点与零点。默认与课程排期的时区一致 */
    @Value("${hoopshake.ops.zone:${HOOPSHAKE_SCHEDULE_ZONE:Asia/Shanghai}}")
    private String zone = "Asia/Shanghai";

    @Override
    @Transactional
    public EdgeTelemetryAck ingest(EdgeTelemetryRequest request) {
        List<String> reasons = new ArrayList<>();
        int[] rejected = {0};

        List<EdgeTelemetryLog> logs = new ArrayList<>();
        int duplicatedLogs = 0;     // 库里已有的
        int repeatedLogs = 0;       // 同一批里重复出现的
        if (request.logs() != null) {
            Map<String, EdgeTelemetryRequest.LogItem> unique = new LinkedHashMap<>();
            for (var raw : request.logs()) {
                var item = TelemetrySanitizer.log(raw, reason -> reject(rejected, reasons, reason));
                if (item != null && unique.put(item.eventId(), item) != null) {
                    repeatedLogs++;        // 同一批里重复的 eventId 只入库一次,否则撞唯一约束整批失败
                }
            }
            for (var item : unique.values()) {
                EdgeTelemetryLog entity = logRepository.findByEventId(item.eventId()).orElse(null);
                if (entity == null) {
                    entity = EdgeTelemetryLog.builder().eventId(item.eventId()).build();
                } else {
                    duplicatedLogs++;
                }
                apply(entity, request.edgeId(), item);
                logs.add(entity);
            }
        }
        logRepository.saveAll(logs);

        List<EdgeTelemetryMetric> metrics = new ArrayList<>();
        int duplicatedMetrics = 0;
        int repeatedMetrics = 0;
        if (request.metrics() != null) {
            Map<String, EdgeTelemetryRequest.MetricItem> unique = new LinkedHashMap<>();
            for (var raw : request.metrics()) {
                var item = TelemetrySanitizer.metric(raw, reason -> reject(rejected, reasons, reason));
                if (item != null && unique.put(item.eventId(), item) != null) {
                    repeatedMetrics++;
                }
            }
            for (var item : unique.values()) {
                EdgeTelemetryMetric entity = metricRepository.findByEventId(item.eventId()).orElse(null);
                if (entity == null) {
                    entity = EdgeTelemetryMetric.builder().eventId(item.eventId()).build();
                } else {
                    duplicatedMetrics++;
                }
                apply(entity, request.edgeId(), item);
                metrics.add(entity);
            }
        }
        metricRepository.saveAll(metrics);

        int updatedRuns = 0;
        List<EdgeProcessRun> runs = new ArrayList<>();
        if (request.runs() != null) {
            // 同一次运行的开始与结束可能在同一批里,保留后出现的那条(状态更新)
            Map<UUID, EdgeTelemetryRequest.RunItem> unique = new LinkedHashMap<>();
            for (var raw : request.runs()) {
                var item = TelemetrySanitizer.run(raw, reason -> reject(rejected, reasons, reason));
                if (item != null) {
                    unique.remove(item.runId());
                    unique.put(item.runId(), item);
                }
            }
            for (var item : unique.values()) {
                EdgeProcessRun entity = runRepository.findByRunId(item.runId()).orElse(null);
                if (entity == null) {
                    entity = EdgeProcessRun.builder().runId(item.runId()).build();
                } else {
                    updatedRuns++;
                }
                apply(entity, request.edgeId(), item);
                runs.add(entity);
            }
        }
        runRepository.saveAll(runs);

        touchDevice(request.edgeId());
        if (rejected[0] > 0) {
            log.warn("场边遥测有 {} 条未入库 edgeId={} 例如: {}", rejected[0], request.edgeId(), reasons);
        }

        return new EdgeTelemetryAck(
                request.edgeId(),
                logs.size() - duplicatedLogs, duplicatedLogs + repeatedLogs,
                metrics.size() - duplicatedMetrics, duplicatedMetrics + repeatedMetrics,
                runs.size() - updatedRuns, updatedRuns,
                rejected[0], List.copyOf(reasons));
    }

    private static void reject(int[] rejected, List<String> reasons, String reason) {
        rejected[0]++;
        if (reasons.size() < MAX_REJECT_REASONS) {
            reasons.add(reason);
        }
    }

    private void touchDevice(String edgeId) {
        try {
            presence.touch(edgeId, OffsetDateTime.now());
        } catch (RuntimeException e) {
            // 与心跳同时首次登记时可能撞唯一约束;下一批遥测会再试,不影响本批入库
            log.debug("按遥测刷新设备在线时间失败 edgeId={}: {}", edgeId, e.toString());
        }
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<EdgeTelemetryLogResponse> logs(
            String edgeId, String level, String source, String processType, String processName,
            UUID runId, String sessionId, UUID lessonId, String cameraId, String keyword,
            OffsetDateTime from, OffsetDateTime to, int page, int size) {
        return PageResponses.from(
                logRepository.findAll(
                        logSpec(edgeId, level, source, processType, processName, runId,
                                sessionId, lessonId, cameraId, keyword, from, to),
                        PageResponses.toPageable(page, size, Sort.by(Sort.Direction.DESC, "occurredAt"))),
                this::toLogDto);
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<EdgeTelemetryMetricResponse> metrics(
            String edgeId, String metricName, String sessionId, UUID lessonId, String cameraId,
            String processType, String processName, OffsetDateTime from, OffsetDateTime to,
            int page, int size) {
        return PageResponses.from(
                metricRepository.findAll(
                        metricSpec(edgeId, metricName, sessionId, lessonId, cameraId,
                                processType, processName, from, to),
                        PageResponses.toPageable(page, size, Sort.by(Sort.Direction.DESC, "occurredAt"))),
                this::toMetricDto);
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<EdgeProcessRunResponse> runs(
            String edgeId, String processType, String processName, String status,
            OffsetDateTime from, OffsetDateTime to, int page, int size) {
        return PageResponses.from(
                runRepository.findAll(
                        runSpec(edgeId, processType, processName, status, from, to),
                        PageResponses.toPageable(page, size, Sort.by(Sort.Direction.DESC, "startedAt"))),
                this::toRunDto);
    }

    @Override
    @Transactional(readOnly = true)
    public EdgeTelemetrySummaryResponse summary(String edgeId, int windowHours) {
        String edge = blankToNull(edgeId);
        int window = clampWindow(windowHours);
        OffsetDateTime since = OffsetDateTime.now().minusHours(window);
        Specification<EdgeTelemetryLog> logSpec = logSpec(edge, null, null, null, null,
                null, null, null, null, null, since, null);
        Specification<EdgeTelemetryMetric> metricSpec = metricSpec(edge, null, null,
                null, null, null, null, since, null);
        Specification<EdgeProcessRun> runSpec = runSpec(edge, null, null, null, since, null);
        // 仍在运行的进程不受窗口限制:CV 进程可能在几天前启动,一直在跑
        Specification<EdgeProcessRun> activeSpec = runSpec(edge, null, null, null, null, null)
                .and(statusIn(EdgeTelemetryQueries.ACTIVE_RUN_STATUSES));

        List<EdgeProcessRun> latestRuns = runRepository.findAll(runSpec,
                PageRequest.of(0, 5, Sort.by(Sort.Direction.DESC, "startedAt"))).getContent();
        List<EdgeTelemetryLog> latestErrors = logRepository.findAll(
                logSpec.and((root, query, cb) -> cb.equal(root.get("level"), "ERROR")),
                PageRequest.of(0, 5, Sort.by(Sort.Direction.DESC, "occurredAt"))).getContent();
        List<EdgeProcessRun> active = runRepository.findAll(activeSpec,
                PageRequest.of(0, 20, Sort.by(Sort.Direction.DESC, "startedAt"))).getContent();

        List<EdgeStat> byEdge = queries.edgeStats(edge, since);
        return new EdgeTelemetrySummaryResponse(
                OffsetDateTime.now(), since, edge,
                logRepository.count(logSpec),
                logRepository.count(logSpec.and((root, query, cb) -> cb.equal(root.get("level"), "ERROR"))),
                logRepository.count(logSpec.and((root, query, cb) -> cb.equal(root.get("level"), "WARN"))),
                logRepository.count(logSpec.and((root, query, cb) -> cb.equal(root.get("level"), "INFO"))),
                metricRepository.count(metricSpec),
                runRepository.count(runSpec),
                runRepository.count(activeSpec),
                runRepository.count(runSpec.and(statusIn(EdgeTelemetryQueries.FAILED_RUN_STATUSES))),
                latestRuns.stream().map(this::toRunDto).toList(),
                latestErrors.stream().map(this::toLogDto).toList(),
                active.stream().map(this::toRunDto).toList(),
                queries.topErrors(edge, "ERROR", since, 5),
                byEdge,
                lastTelemetryAt(byEdge));
    }

    @Override
    @Transactional(readOnly = true)
    public EdgeTelemetryBrief brief(int windowHours) {
        int window = clampWindow(windowHours);
        OffsetDateTime since = OffsetDateTime.now().minusHours(window);
        List<EdgeStat> byEdge = queries.edgeStats(null, since);
        long errors = 0, warns = 0, failed = 0;
        for (EdgeStat e : byEdge) {
            errors += e.errorLogs();
            warns += e.warnLogs();
            failed += e.failedRuns();
        }
        long active = runRepository.count(runSpec(null, null, null, null, null, null)
                .and(statusIn(EdgeTelemetryQueries.ACTIVE_RUN_STATUSES)));
        return new EdgeTelemetryBrief(window, byEdge.size(), errors, warns, failed, active, lastTelemetryAt(byEdge));
    }

    @Override
    @Transactional(readOnly = true)
    public EdgeTelemetryLogResponse log(UUID id) {
        return logRepository.findById(id).map(this::toLogDto).orElse(null);
    }

    @Override
    @Transactional(readOnly = true)
    public EdgeProcessRunDetailResponse run(UUID runId, int recentLogs) {
        EdgeProcessRun run = runRepository.findByRunId(runId).orElse(null);
        if (run == null) {
            return null;
        }
        Specification<EdgeTelemetryLog> spec = logSpec(null, null, null, null, null,
                runId, null, null, null, null, null, null);
        int size = Math.min(Math.max(recentLogs, 0), PageResponses.MAX_PAGE_SIZE);
        List<EdgeTelemetryLog> recent = size == 0 ? List.of() : logRepository.findAll(spec,
                PageRequest.of(0, size, Sort.by(Sort.Direction.DESC, "occurredAt"))).getContent();
        return new EdgeProcessRunDetailResponse(
                toRunDto(run),
                logRepository.count(spec.and((root, query, cb) -> cb.equal(root.get("level"), "ERROR"))),
                logRepository.count(spec.and((root, query, cb) -> cb.equal(root.get("level"), "WARN"))),
                logRepository.count(spec),
                recent.stream().map(this::toLogDto).toList());
    }

    @Override
    @Transactional(readOnly = true)
    public ErrorGroupListResponse topErrors(String edgeId, String level, int windowHours, int limit) {
        String edge = blankToNull(edgeId);
        String lv = blankToNull(level) == null ? "ERROR" : level.trim().toUpperCase();
        OffsetDateTime since = OffsetDateTime.now().minusHours(clampWindow(windowHours));
        int max = Math.min(Math.max(limit, 1), PageResponses.MAX_PAGE_SIZE);
        return new ErrorGroupListResponse(since, edge, lv, queries.topErrors(edge, lv, since, max));
    }

    @Override
    @Transactional(readOnly = true)
    public MetricLatestResponse latestMetrics(String edgeId, int windowMinutes) {
        String edge = blankToNull(edgeId);
        int minutes = Math.min(Math.max(windowMinutes, 1), MAX_WINDOW_HOURS * 60);
        OffsetDateTime since = OffsetDateTime.now().minusMinutes(minutes);
        return new MetricLatestResponse(since, edge, queries.latestMetrics(edge, since));
    }

    @Override
    @Transactional(readOnly = true)
    public MetricSeriesResponse metricSeries(String edgeId, String metricName, String dimKey, String dimValue,
                                             OffsetDateTime from, OffsetDateTime to, int bucketSeconds) {
        if (blankToNull(metricName) == null) {
            throw new com.cnsportiot.contracts.error.BusinessException(
                    com.cnsportiot.contracts.error.ErrorCode.PARAM_INVALID, "metricName 必填");
        }
        String edge = blankToNull(edgeId);
        OffsetDateTime until = to == null ? OffsetDateTime.now() : to;
        OffsetDateTime start = from == null ? until.minusHours(6) : from;
        if (!start.isBefore(until)) {
            throw new com.cnsportiot.contracts.error.BusinessException(
                    com.cnsportiot.contracts.error.ErrorCode.PARAM_INVALID, "from 必须早于 to");
        }
        if (Duration.between(start, until).compareTo(MAX_SERIES_SPAN) > 0) {
            start = until.minus(MAX_SERIES_SPAN);
        }
        int bucket = chooseBucket(Duration.between(start, until).getSeconds(), bucketSeconds);
        String key = blankToNull(dimKey);
        return new MetricSeriesResponse(metricName.trim(),
                queries.metricUnit(edge, metricName.trim(), start),
                start, until, bucket,
                queries.series(edge, metricName.trim(), key, key == null ? null : dimValue,
                        start, until, bucket, zoneId()));
    }

    /**
     * 桶宽:未指定时取跨度的约 1/120 并向上取到常用值(10 秒到 1 天);
     * 指定的桶宽会让点数超过上限时自动放大。
     */
    static int chooseBucket(long spanSeconds, int requested) {
        long minForCap = (spanSeconds + MAX_SERIES_POINTS - 1) / MAX_SERIES_POINTS;
        if (requested > 0) {
            return (int) Math.max(requested, Math.max(minForCap, 1));
        }
        long target = Math.max(spanSeconds / 120, minForCap);
        for (int b : NICE_BUCKETS) {
            if (b >= target) {
                return b;
            }
        }
        return NICE_BUCKETS[NICE_BUCKETS.length - 1];
    }

    private ZoneId zoneId() {
        try {
            return ZoneId.of(zone);
        } catch (RuntimeException e) {
            return ZoneId.systemDefault();
        }
    }

    private static int clampWindow(int windowHours) {
        return Math.min(Math.max(windowHours, 1), MAX_WINDOW_HOURS);
    }

    private static OffsetDateTime lastTelemetryAt(List<EdgeStat> byEdge) {
        OffsetDateTime last = null;
        for (EdgeStat e : byEdge) {
            for (OffsetDateTime t : new OffsetDateTime[]{e.lastLogAt(), e.lastMetricAt()}) {
                if (t != null && (last == null || t.isAfter(last))) {
                    last = t;
                }
            }
        }
        return last;
    }

    private static Specification<EdgeProcessRun> statusIn(List<String> statuses) {
        return (root, query, cb) -> root.get("status").in(statuses);
    }

    private Specification<EdgeTelemetryLog> logSpec(
            String edgeId, String level, String source, String processType, String processName,
            UUID runId, String sessionId, UUID lessonId, String cameraId, String keyword,
            OffsetDateTime from, OffsetDateTime to) {
        String search = blankToNull(keyword);
        String lowerSearch = search == null ? null : search.toLowerCase();
        return (root, query, cb) -> {
            List<jakarta.persistence.criteria.Predicate> predicates = new ArrayList<>();
            if (blankToNull(edgeId) != null) predicates.add(cb.equal(root.get("edgeId"), edgeId));
            if (blankToNull(level) != null) predicates.add(cb.equal(root.get("level"), level.trim().toUpperCase()));
            if (blankToNull(source) != null) predicates.add(cb.equal(root.get("source"), source.trim().toUpperCase()));
            if (blankToNull(processType) != null) predicates.add(cb.equal(root.get("processType"), processType));
            if (blankToNull(processName) != null) predicates.add(cb.equal(root.get("processName"), processName));
            if (runId != null) predicates.add(cb.equal(root.get("runId"), runId));
            if (blankToNull(sessionId) != null) predicates.add(cb.equal(root.get("sessionId"), sessionId));
            if (lessonId != null) predicates.add(cb.equal(root.get("lessonId"), lessonId));
            if (blankToNull(cameraId) != null) predicates.add(cb.equal(root.get("cameraId"), cameraId));
            if (from != null) predicates.add(cb.greaterThanOrEqualTo(root.get("occurredAt"), from));
            if (to != null) predicates.add(cb.lessThanOrEqualTo(root.get("occurredAt"), to));
            if (lowerSearch != null) {
                String pattern = "%" + lowerSearch + "%";
                predicates.add(cb.or(
                        cb.like(cb.lower(root.get("message")), pattern),
                        cb.like(cb.lower(root.get("logger")), pattern),
                        cb.like(cb.lower(root.get("errorClass")), pattern),
                        cb.like(cb.lower(root.get("errorMessage")), pattern)));
            }
            return cb.and(predicates.toArray(new jakarta.persistence.criteria.Predicate[0]));
        };
    }

    private Specification<EdgeTelemetryMetric> metricSpec(
            String edgeId, String metricName, String sessionId, UUID lessonId, String cameraId,
            String processType, String processName, OffsetDateTime from, OffsetDateTime to) {
        return (root, query, cb) -> {
            List<jakarta.persistence.criteria.Predicate> predicates = new ArrayList<>();
            if (blankToNull(edgeId) != null) predicates.add(cb.equal(root.get("edgeId"), edgeId));
            if (blankToNull(metricName) != null) predicates.add(cb.equal(root.get("metricName"), metricName));
            if (blankToNull(sessionId) != null) predicates.add(cb.equal(root.get("sessionId"), sessionId));
            if (lessonId != null) predicates.add(cb.equal(root.get("lessonId"), lessonId));
            if (blankToNull(cameraId) != null) predicates.add(cb.equal(root.get("cameraId"), cameraId));
            if (blankToNull(processType) != null) predicates.add(cb.equal(root.get("processType"), processType));
            if (blankToNull(processName) != null) predicates.add(cb.equal(root.get("processName"), processName));
            if (from != null) predicates.add(cb.greaterThanOrEqualTo(root.get("occurredAt"), from));
            if (to != null) predicates.add(cb.lessThanOrEqualTo(root.get("occurredAt"), to));
            return cb.and(predicates.toArray(new jakarta.persistence.criteria.Predicate[0]));
        };
    }

    private Specification<EdgeProcessRun> runSpec(
            String edgeId, String processType, String processName, String status,
            OffsetDateTime from, OffsetDateTime to) {
        return (root, query, cb) -> {
            List<jakarta.persistence.criteria.Predicate> predicates = new ArrayList<>();
            if (blankToNull(edgeId) != null) predicates.add(cb.equal(root.get("edgeId"), edgeId));
            if (blankToNull(processType) != null) predicates.add(cb.equal(root.get("processType"), processType));
            if (blankToNull(processName) != null) predicates.add(cb.equal(root.get("processName"), processName));
            if (blankToNull(status) != null) {
                // 支持逗号分隔的多个状态,例如 FAILED,TIMEOUT
                List<String> statuses = java.util.Arrays.stream(status.split(","))
                        .map(String::trim).filter(v -> !v.isEmpty()).map(String::toUpperCase).toList();
                predicates.add(statuses.size() == 1 ? cb.equal(root.get("status"), statuses.get(0))
                        : root.get("status").in(statuses));
            }
            if (from != null) predicates.add(cb.greaterThanOrEqualTo(root.get("startedAt"), from));
            if (to != null) predicates.add(cb.lessThanOrEqualTo(root.get("startedAt"), to));
            return cb.and(predicates.toArray(new jakarta.persistence.criteria.Predicate[0]));
        };
    }

    private EdgeTelemetryLogResponse toLogDto(EdgeTelemetryLog entity) {
        return new EdgeTelemetryLogResponse(
                entity.getId(), entity.getEventId(), entity.getEdgeId(), entity.getOccurredAt(),
                entity.getLevel(), entity.getSource(), entity.getLogger(), entity.getMessage(),
                entity.getErrorClass(), entity.getErrorMessage(), entity.getStackTrace(),
                entity.getProcessType(), entity.getProcessName(), entity.getRunId(), entity.getPid(),
                entity.getSessionId(), entity.getLessonId(), entity.getCameraId(), entity.getOperation(),
                entity.getAttrs(), entity.getCreatedAt(), entity.getUpdatedAt());
    }

    private EdgeTelemetryMetricResponse toMetricDto(EdgeTelemetryMetric entity) {
        return new EdgeTelemetryMetricResponse(
                entity.getId(), entity.getEventId(), entity.getEdgeId(), entity.getOccurredAt(),
                entity.getMetricName(), entity.getValue(), entity.getUnit(), entity.getSessionId(),
                entity.getLessonId(), entity.getCameraId(), entity.getProcessType(), entity.getProcessName(),
                entity.getDims(), entity.getCreatedAt(), entity.getUpdatedAt());
    }

    private EdgeProcessRunResponse toRunDto(EdgeProcessRun entity) {
        return new EdgeProcessRunResponse(
                entity.getId(), entity.getRunId(), entity.getEdgeId(), entity.getProcessType(),
                entity.getProcessName(), entity.getCommand(), entity.getWorkDir(), entity.getStartedAt(),
                entity.getFinishedAt(), entity.getDurationMs(), entity.getPid(), entity.getExitCode(),
                entity.getStatus(), entity.getTimeoutMs(), entity.getRestartCount(), entity.getAttrs(),
                entity.getCreatedAt(), entity.getUpdatedAt());
    }

    private void apply(EdgeTelemetryLog entity, String edgeId, EdgeTelemetryRequest.LogItem item) {
        entity.setEdgeId(edgeId);
        entity.setOccurredAt(item.occurredAt());
        entity.setLevel(normalize(item.level()));
        entity.setSource(normalize(item.source()));
        entity.setLogger(item.logger());
        entity.setMessage(item.message());
        entity.setErrorClass(item.errorClass());
        entity.setErrorMessage(item.errorMessage());
        entity.setStackTrace(item.stackTrace());
        entity.setProcessType(item.processType());
        entity.setProcessName(item.processName());
        entity.setRunId(item.runId());
        entity.setPid(item.pid());
        entity.setSessionId(item.sessionId());
        entity.setLessonId(item.lessonId());
        entity.setCameraId(item.cameraId());
        entity.setOperation(item.operation());
        entity.setAttrs(orEmpty(item.attrs()));
    }

    private void apply(EdgeTelemetryMetric entity, String edgeId, EdgeTelemetryRequest.MetricItem item) {
        entity.setEdgeId(edgeId);
        entity.setOccurredAt(item.occurredAt());
        entity.setMetricName(item.metricName());
        entity.setValue(item.value());
        entity.setUnit(item.unit());
        entity.setSessionId(item.sessionId());
        entity.setLessonId(item.lessonId());
        entity.setCameraId(item.cameraId());
        entity.setProcessType(item.processType());
        entity.setProcessName(item.processName());
        entity.setDims(orEmpty(item.dims()));
    }

    private void apply(EdgeProcessRun entity, String edgeId, EdgeTelemetryRequest.RunItem item) {
        entity.setEdgeId(edgeId);
        entity.setProcessType(item.processType());
        entity.setProcessName(item.processName());
        entity.setCommand(item.command());
        entity.setWorkDir(item.workDir());
        entity.setStartedAt(item.startedAt());
        entity.setFinishedAt(item.finishedAt());
        entity.setDurationMs(item.durationMs());
        entity.setPid(item.pid());
        entity.setExitCode(item.exitCode());
        entity.setStatus(normalize(item.status()));
        entity.setTimeoutMs(item.timeoutMs());
        entity.setRestartCount(item.restartCount());
        entity.setAttrs(orEmpty(item.attrs()));
    }

    private static String normalize(String value) {
        return value == null ? null : value.trim().toUpperCase();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static Map<String, Object> orEmpty(Map<String, Object> value) {
        return value == null ? Map.of() : value;
    }
}
