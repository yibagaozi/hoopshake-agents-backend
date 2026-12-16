package com.cnsportiot.cloud.ops.repository;

import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.EdgeStat;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.ErrorGroup;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.MetricLatestItem;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.MetricSeries;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.MetricSeriesPoint;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Query;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * 场边遥测的聚合查询(PostgreSQL 原生 SQL)。分页明细仍由各 JPA 仓储的 Specification 查询负责,
 * 这里只放按设备统计、错误归并、指标最新值与时间序列这类需要 GROUP BY / DISTINCT ON 的查询。
 *
 * <p>可选条件按需拼接 SQL,不用 {@code (:p IS NULL OR col = :p)} 的写法:
 * 空参数在 PostgreSQL 上无法推断类型,会直接报错。
 */
@Slf4j
@Repository
public class EdgeTelemetryQueries {

    /** 视为失败的进程运行结束状态 */
    public static final List<String> FAILED_RUN_STATUSES = List.of("FAILED", "TIMEOUT", "START_FAILED", "INTERRUPTED");
    /** 视为仍在运行的状态 */
    public static final List<String> ACTIVE_RUN_STATUSES = List.of("STARTING", "RUNNING");

    private static final int LATEST_LIMIT = 500;

    @PersistenceContext
    private EntityManager em;

    private final ObjectMapper objectMapper;

    public EdgeTelemetryQueries(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** 窗口内各设备的日志、指标、进程运行统计,按最近活动时间倒序 */
    public List<EdgeStat> edgeStats(String edgeId, OffsetDateTime since) {
        String edgeFilter = edgeId == null ? "" : " AND edge_id = :edgeId";
        // counts: 日志总数、ERROR、WARN、指标数、运行数、失败运行数
        Map<String, long[]> counts = new LinkedHashMap<>();
        Map<String, OffsetDateTime[]> times = new LinkedHashMap<>();

        for (Object[] r : rows(query("""
                SELECT edge_id, count(*),
                       count(*) FILTER (WHERE level = 'ERROR'),
                       count(*) FILTER (WHERE level = 'WARN'),
                       max(occurred_at)
                FROM edge_telemetry_log
                WHERE occurred_at >= :since""" + edgeFilter + " GROUP BY edge_id", edgeId, since))) {
            String e = (String) r[0];
            long[] c = counts.computeIfAbsent(e, k -> new long[6]);
            c[0] = lng(r[1]);
            c[1] = lng(r[2]);
            c[2] = lng(r[3]);
            times.computeIfAbsent(e, k -> new OffsetDateTime[2])[0] = time(r[4]);
        }
        for (Object[] r : rows(query("""
                SELECT edge_id, count(*), max(occurred_at)
                FROM edge_telemetry_metric
                WHERE occurred_at >= :since""" + edgeFilter + " GROUP BY edge_id", edgeId, since))) {
            String e = (String) r[0];
            counts.computeIfAbsent(e, k -> new long[6])[3] = lng(r[1]);
            times.computeIfAbsent(e, k -> new OffsetDateTime[2])[1] = time(r[2]);
        }
        Query runs = query("""
                SELECT edge_id, count(*), count(*) FILTER (WHERE status IN (:failed))
                FROM edge_process_run
                WHERE started_at >= :since""" + edgeFilter + " GROUP BY edge_id", edgeId, since);
        runs.setParameter("failed", FAILED_RUN_STATUSES);
        for (Object[] r : rows(runs)) {
            long[] c = counts.computeIfAbsent((String) r[0], k -> new long[6]);
            c[4] = lng(r[1]);
            c[5] = lng(r[2]);
        }

        List<EdgeStat> out = new ArrayList<>();
        for (var e : counts.entrySet()) {
            long[] c = e.getValue();
            OffsetDateTime[] t = times.getOrDefault(e.getKey(), new OffsetDateTime[2]);
            out.add(new EdgeStat(e.getKey(), c[0], c[1], c[2], t[0], c[3], t[1], c[4], c[5]));
        }
        out.sort((a, b) -> compareDesc(latest(a), latest(b)));
        return out;
    }

    /** 窗口内按(设备, 进程类型, 异常类, 错误内容)归并的日志,按条数倒序 */
    public List<ErrorGroup> topErrors(String edgeId, String level, OffsetDateTime since, int limit) {
        String edgeFilter = edgeId == null ? "" : " AND edge_id = :edgeId";
        Query q = query("""
                SELECT edge_id, coalesce(process_type, ''), coalesce(error_class, ''),
                       left(regexp_replace(coalesce(nullif(error_message, ''), message, ''), '[0-9]+', 'N', 'g'), 160) AS sig,
                       count(*), min(occurred_at), max(occurred_at),
                       (array_agg(CAST(id AS text) ORDER BY occurred_at DESC))[1],
                       (array_agg(left(coalesce(message, ''), 300) ORDER BY occurred_at DESC))[1]
                FROM edge_telemetry_log
                WHERE occurred_at >= :since AND level = :level""" + edgeFilter + """

                GROUP BY 1, 2, 3, 4
                ORDER BY count(*) DESC, max(occurred_at) DESC
                LIMIT :limit""", edgeId, since);
        q.setParameter("level", level);
        q.setParameter("limit", limit);
        List<ErrorGroup> out = new ArrayList<>();
        for (Object[] r : rows(q)) {
            out.add(new ErrorGroup((String) r[0], emptyToNull((String) r[1]), emptyToNull((String) r[2]),
                    (String) r[3], lng(r[4]), time(r[5]), time(r[6]),
                    r[7] == null ? null : UUID.fromString((String) r[7]), (String) r[8]));
        }
        return out;
    }

    /** 每台设备每个指标(含 dims)在窗口内的最后一个值 */
    public List<MetricLatestItem> latestMetrics(String edgeId, OffsetDateTime since) {
        String edgeFilter = edgeId == null ? "" : " AND edge_id = :edgeId";
        Query q = query("""
                SELECT DISTINCT ON (edge_id, metric_name, dims)
                       edge_id, metric_name, CAST(dims AS text), value, unit, occurred_at
                FROM edge_telemetry_metric
                WHERE occurred_at >= :since""" + edgeFilter + """

                ORDER BY edge_id, metric_name, dims, occurred_at DESC
                LIMIT :limit""", edgeId, since);
        q.setParameter("limit", LATEST_LIMIT);
        List<MetricLatestItem> out = new ArrayList<>();
        for (Object[] r : rows(q)) {
            out.add(new MetricLatestItem((String) r[0], (String) r[1], dims((String) r[2]),
                    r[3] == null ? null : ((Number) r[3]).doubleValue(), (String) r[4], time(r[5])));
        }
        return out;
    }

    /** 指标单位(取最近一条) */
    public String metricUnit(String edgeId, String metricName, OffsetDateTime since) {
        String edgeFilter = edgeId == null ? "" : " AND edge_id = :edgeId";
        Query q = query("""
                SELECT unit FROM edge_telemetry_metric
                WHERE occurred_at >= :since AND metric_name = :metric""" + edgeFilter + """

                ORDER BY occurred_at DESC LIMIT 1""", edgeId, since);
        q.setParameter("metric", metricName);
        List<?> r = q.getResultList();
        return r.isEmpty() ? null : (String) r.get(0);
    }

    /**
     * 指标时间序列,按设备分组,每 bucketSeconds 秒一个点。桶按 zone 的整点对齐
     * (例如 3600 秒的桶从当地整点开始,86400 秒的桶从当地零点开始)。
     *
     * @param dimKey   只取 dims 中该键等于 dimValue 的数据;为 null 时不过滤,同名不同 dims 的数据合在一起计算
     */
    public List<MetricSeries> series(String edgeId, String metricName, String dimKey, String dimValue,
                                     OffsetDateTime from, OffsetDateTime to, int bucketSeconds, ZoneId zone) {
        int offset = to.atZoneSameInstant(zone).getOffset().getTotalSeconds();
        StringBuilder sql = new StringBuilder("""
                SELECT edge_id,
                       CAST(floor((extract(epoch FROM occurred_at) + :offset) / :bucket) AS bigint) AS b,
                       avg(value), min(value), max(value),
                       (array_agg(value ORDER BY occurred_at DESC))[1],
                       count(*)
                FROM edge_telemetry_metric
                WHERE metric_name = :metric AND occurred_at >= :since AND occurred_at < :until""");
        if (edgeId != null) {
            sql.append(" AND edge_id = :edgeId");
        }
        if (dimKey != null) {
            sql.append(" AND dims ->> :dimKey = :dimValue");
        }
        sql.append(" GROUP BY edge_id, b ORDER BY edge_id, b");
        Query q = em.createNativeQuery(sql.toString());
        q.setParameter("offset", offset);
        q.setParameter("bucket", bucketSeconds);
        q.setParameter("metric", metricName);
        q.setParameter("since", from);
        q.setParameter("until", to);
        if (edgeId != null) {
            q.setParameter("edgeId", edgeId);
        }
        if (dimKey != null) {
            q.setParameter("dimKey", dimKey);
            q.setParameter("dimValue", dimValue == null ? "" : dimValue);
        }
        Map<String, List<MetricSeriesPoint>> byEdge = new TreeMap<>();
        for (Object[] r : rows(q)) {
            long bucketIndex = lng(r[1]);
            Instant start = Instant.ofEpochSecond(bucketIndex * bucketSeconds - offset);
            byEdge.computeIfAbsent((String) r[0], k -> new ArrayList<>()).add(new MetricSeriesPoint(
                    OffsetDateTime.ofInstant(start, zone),
                    dbl(r[2]), dbl(r[3]), dbl(r[4]), dbl(r[5]), lng(r[6])));
        }
        List<MetricSeries> out = new ArrayList<>();
        byEdge.forEach((e, points) -> out.add(new MetricSeries(e, points)));
        return out;
    }

    // 辅助

    private Query query(String sql, String edgeId, OffsetDateTime since) {
        Query q = em.createNativeQuery(sql);
        q.setParameter("since", since);
        if (edgeId != null) {
            q.setParameter("edgeId", edgeId);
        }
        return q;
    }

    @SuppressWarnings("unchecked")
    private static List<Object[]> rows(Query q) {
        return (List<Object[]>) q.getResultList();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> dims(String json) {
        if (json == null || json.isBlank() || "{}".equals(json)) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, Map.class);
        } catch (RuntimeException e) {
            log.debug("dims 解析失败: {}", json);
            return Map.of("raw", json);
        }
    }

    private static OffsetDateTime latest(EdgeStat s) {
        if (s.lastLogAt() == null) {
            return s.lastMetricAt();
        }
        if (s.lastMetricAt() == null) {
            return s.lastLogAt();
        }
        return s.lastLogAt().isAfter(s.lastMetricAt()) ? s.lastLogAt() : s.lastMetricAt();
    }

    private static int compareDesc(OffsetDateTime a, OffsetDateTime b) {
        if (a == null && b == null) {
            return 0;
        }
        if (a == null) {
            return 1;
        }
        if (b == null) {
            return -1;
        }
        return b.compareTo(a);
    }

    private static String emptyToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    private static long lng(Object o) {
        return o == null ? 0L : ((Number) o).longValue();
    }

    /** 保留 6 位小数,去掉 avg 之类计算出的浮点尾数 */
    private static double dbl(Object o) {
        return o == null ? 0.0 : Math.round(((Number) o).doubleValue() * 1e6) / 1e6;
    }

    /** 原生查询的时间列可能以不同类型返回,统一转成 OffsetDateTime */
    static OffsetDateTime time(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof OffsetDateTime t) {
            return t;
        }
        if (o instanceof Instant i) {
            return OffsetDateTime.ofInstant(i, ZoneId.systemDefault());
        }
        if (o instanceof ZonedDateTime z) {
            return z.toOffsetDateTime();
        }
        if (o instanceof Timestamp ts) {
            return OffsetDateTime.ofInstant(ts.toInstant(), ZoneId.systemDefault());
        }
        if (o instanceof LocalDateTime l) {
            return l.atZone(ZoneId.systemDefault()).toOffsetDateTime();
        }
        throw new IllegalStateException("无法识别的时间类型: " + o.getClass());
    }
}
