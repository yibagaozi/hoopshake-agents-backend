package com.cnsportiot.cloud.ops.tool;

import com.cnsportiot.cloud.harness.tool.AgentTool;
import com.cnsportiot.cloud.harness.tool.ScopeKind;
import com.cnsportiot.cloud.harness.tool.ToolContext;
import com.cnsportiot.cloud.harness.tool.ToolSpec;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.MetricLatestItem;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.MetricSeries;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.MetricSeriesPoint;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.MetricSeriesResponse;
import com.cnsportiot.cloud.ops.service.EdgeTelemetryService;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 运维工具(scope=OPS,只读):场边指标。不给 metricName 时返回各指标的最新值;
 * 给了 metricName 时返回窗口内的统计与最多 24 个点的走势。
 */
@Component
public class GetEdgeMetricsTool implements AgentTool {

    static final int MAX_LATEST = 80;
    static final int SERIES_POINTS = 24;

    private static final ToolSpec SPEC = ToolSpec.readOnly(
            "get_edge_metrics",
            "查场边指标。不传 metricName:返回最近 60 分钟内各指标的最新值(磁盘、CPU、JVM 内存、CV 进程与推流连接、"
                    + "遥测队列、待发队列等)。传 metricName:返回 windowHours(默认 6、最大 168)内按设备的最小、最大、"
                    + "平均、最新值和最多 24 个点的走势。常用指标:disk.free.ratio(磁盘剩余百分比)、process.cpu.ratio、"
                    + "jvm.heap.used.bytes、cv.process.running(1 运行 0 未运行)、cv.ws.connected、cv.process.restart.count、"
                    + "cv.ws.last.event.age.ms(距最近一条算法事件的毫秒数)、telemetry.queue.pending、telemetry.queue.dropped。"
                    + "名字以 .total 或 .count 结尾的是累计值,看 last 与走势的增量。",
            "正在查看场边指标…",
            """
            {"type":"object","properties":{
              "edgeId":{"type":"string"},
              "metricName":{"type":"string","description":"不传则返回各指标最新值"},
              "windowHours":{"type":"integer","description":"走势的回看小时数,默认 6,最大 168"},
              "dimKey":{"type":"string","description":"只看某个维度,如 type"},
              "dimValue":{"type":"string","description":"维度取值,如 action_finalized"}
            }}""");

    private final EdgeTelemetryService telemetry;

    public GetEdgeMetricsTool(EdgeTelemetryService telemetry) {
        this.telemetry = telemetry;
    }

    @Override
    public ToolSpec spec() {
        return SPEC;
    }

    @Override
    public ScopeKind scope() {
        return ScopeKind.OPS;
    }

    @Override
    public Object execute(Map<String, Object> args, ToolContext ctx) {
        String edgeId = OpsToolArgs.getString(args, "edgeId");
        String metricName = OpsToolArgs.getString(args, "metricName");
        if (metricName == null) {
            List<MetricLatestItem> items = telemetry.latestMetrics(edgeId, 60).items();
            List<Latest> out = items.stream().limit(MAX_LATEST)
                    .map(i -> new Latest(i.edgeId(), i.metricName(), i.dims().isEmpty() ? null : i.dims(),
                            i.value() == null ? null : TelemetryViews.round(i.value()), i.unit(), i.occurredAt()))
                    .toList();
            return new LatestResult(items.size(), out,
                    items.isEmpty() ? "最近 60 分钟没有指标上报" : null);
        }
        int window = OpsToolArgs.getInt(args, "windowHours", 6, 1, 168);
        OffsetDateTime to = OffsetDateTime.now();
        OffsetDateTime from = to.minusHours(window);
        int bucket = (int) Math.ceil(window * 3600.0 / SERIES_POINTS);
        MetricSeriesResponse r = telemetry.metricSeries(edgeId, metricName,
                OpsToolArgs.getString(args, "dimKey"), OpsToolArgs.getString(args, "dimValue"), from, to, bucket);
        List<SeriesStats> stats = new ArrayList<>();
        for (MetricSeries s : r.series()) {
            stats.add(stats(s));
        }
        return new SeriesResult(r.metricName(), r.unit(), window, r.bucketSeconds(), stats,
                stats.isEmpty() ? "窗口内没有该指标的数据,核对指标名或扩大窗口" : null);
    }

    private static SeriesStats stats(MetricSeries s) {
        double min = Double.MAX_VALUE, max = -Double.MAX_VALUE, sum = 0;
        long count = 0;
        List<Point> points = new ArrayList<>();
        for (MetricSeriesPoint p : s.points()) {
            min = Math.min(min, p.min());
            max = Math.max(max, p.max());
            sum += p.avg() * p.count();
            count += p.count();
            points.add(new Point(p.t(), TelemetryViews.round(p.avg()), TelemetryViews.round(p.max()),
                    TelemetryViews.round(p.last())));
        }
        MetricSeriesPoint last = s.points().isEmpty() ? null : s.points().get(s.points().size() - 1);
        return new SeriesStats(s.edgeId(), count,
                count == 0 ? null : TelemetryViews.round(min), count == 0 ? null : TelemetryViews.round(max),
                count == 0 ? null : TelemetryViews.round(sum / count),
                last == null ? null : TelemetryViews.round(last.last()), last == null ? null : last.t(), points);
    }

    public record Latest(String edgeId, String metricName, Map<String, Object> dims, Double value, String unit,
                         OffsetDateTime occurredAt) {}

    public record LatestResult(int total, List<Latest> items, String note) {}

    public record Point(OffsetDateTime t, double avg, double max, double last) {}

    /** @param lastAt 最后一个点的桶起始时间 */
    public record SeriesStats(String edgeId, long samples, Double min, Double max, Double avg,
                              Double last, OffsetDateTime lastAt, List<Point> points) {}

    public record SeriesResult(String metricName, String unit, int windowHours, int bucketSeconds,
                               List<SeriesStats> byEdge, String note) {}
}
