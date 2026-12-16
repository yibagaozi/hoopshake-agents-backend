package com.cnsportiot.cloud.ops.tool;

import com.cnsportiot.cloud.harness.tool.AgentTool;
import com.cnsportiot.cloud.harness.tool.ScopeKind;
import com.cnsportiot.cloud.harness.tool.ToolContext;
import com.cnsportiot.cloud.harness.tool.ToolSpec;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.EdgeStat;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.EdgeTelemetrySummaryResponse;
import com.cnsportiot.cloud.ops.service.EdgeTelemetryService;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * 运维工具(scope=OPS,只读):场边遥测摘要。按设备统计日志、指标与进程运行,
 * 列出归并后最常见的错误、当前在运行的进程与最近失败的运行。场边排障的入口。
 */
@Component
public class GetEdgeTelemetrySummaryTool implements AgentTool {

    private static final ToolSpec SPEC = ToolSpec.readOnly(
            "get_edge_telemetry_summary",
            "场边遥测摘要:窗口内各设备的日志条数(ERROR/WARN)、指标条数、最近上报时间、进程运行与失败次数;"
                    + "归并后最常见的错误(含样例日志 id);当前处于 STARTING/RUNNING 的进程;最近的进程运行。"
                    + "edgeId 可选,不传看全部设备;windowHours 默认 24,最大 168。场边排障先调它,再按需用 "
                    + "search_edge_logs、get_edge_metrics、get_edge_process_runs 下钻。",
            "正在汇总场边遥测…",
            """
            {"type":"object","properties":{
              "edgeId":{"type":"string","description":"场边设备 id,如 edge-01;不传为全部设备"},
              "windowHours":{"type":"integer","description":"回看小时数,默认 24,最大 168"}
            }}""");

    private final EdgeTelemetryService telemetry;

    public GetEdgeTelemetrySummaryTool(EdgeTelemetryService telemetry) {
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
        int window = OpsToolArgs.getInt(args, "windowHours", 24, 1, 168);
        EdgeTelemetrySummaryResponse s = telemetry.summary(edgeId, window);
        String note = null;
        if (s.byEdge().isEmpty()) {
            note = edgeId == null
                    ? "窗口内没有任何场边遥测。可能场边未开启遥测、无法连到云端,或 edgeId 配置有误。"
                    : "窗口内没有设备 " + edgeId + " 的遥测。核对 edgeId(场边配置 hoopshake.edge.edge-id),或扩大窗口。";
        }
        return new Summary(window, s.since(), s.edgeId(), s.lastTelemetryAt(),
                s.totalLogs(), s.errorLogs(), s.warnLogs(), s.totalMetrics(),
                s.totalRuns(), s.runningRuns(), s.failedRuns(),
                s.byEdge().stream().limit(10).toList(),
                s.topErrors().stream().map(TelemetryViews::error).toList(),
                s.activeRuns().stream().limit(10).map(TelemetryViews::run).toList(),
                s.latestRuns().stream().map(TelemetryViews::run).toList(),
                note);
    }

    /**
     * @param runningRuns 当前 STARTING/RUNNING 的运行数,不受窗口限制;设备离线时这些记录的真实状态未知
     * @param failedRuns  窗口内以 FAILED/TIMEOUT/START_FAILED/INTERRUPTED 结束的运行数
     */
    public record Summary(
            int windowHours,
            OffsetDateTime since,
            String edgeId,
            OffsetDateTime lastTelemetryAt,
            long totalLogs,
            long errorLogs,
            long warnLogs,
            long totalMetrics,
            long totalRuns,
            long runningRuns,
            long failedRuns,
            List<EdgeStat> byEdge,
            List<TelemetryViews.ErrorView> topErrors,
            List<TelemetryViews.RunView> activeRuns,
            List<TelemetryViews.RunView> latestRuns,
            String note) {}
}
