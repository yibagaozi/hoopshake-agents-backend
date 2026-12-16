package com.cnsportiot.cloud.ops.tool;

import com.cnsportiot.cloud.harness.tool.AgentTool;
import com.cnsportiot.cloud.harness.tool.ScopeKind;
import com.cnsportiot.cloud.harness.tool.ToolContext;
import com.cnsportiot.cloud.harness.tool.ToolSpec;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.EdgeProcessRunDetailResponse;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.EdgeProcessRunResponse;
import com.cnsportiot.cloud.ops.repository.EdgeTelemetryQueries;
import com.cnsportiot.cloud.ops.service.EdgeTelemetryService;
import com.cnsportiot.contracts.common.PageResponse;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 运维工具(scope=OPS,只读):场边进程运行记录。CV 直播推理、课后批处理、人脸采集、球场标定
 * 每次启动都有一条运行记录,含状态、退出码、耗时与重启次数。给 runId 时返回该次运行的详情与最近日志。
 */
@Component
public class GetEdgeProcessRunsTool implements AgentTool {

    static final int MAX_LIMIT = 20;
    static final int DETAIL_LOGS = 10;

    private static final ToolSpec SPEC = ToolSpec.readOnly(
            "get_edge_process_runs",
            "查场边进程运行记录(cv 直播推理、batch 课后批处理、enroll 人脸采集、calibration 球场标定),按开始时间倒序。"
                    + "status 可选:ACTIVE(STARTING 或 RUNNING,不受时间窗口限制)、FAILED(含 TIMEOUT、START_FAILED、"
                    + "INTERRUPTED)、SUCCEEDED、STOPPED;也可直接给逗号分隔的状态。windowHours 默认 24、最大 168;"
                    + "limit 默认 10、最大 20。给 runId 时返回该次运行详情、各级别日志条数和最近 10 条日志。",
            "正在查看场边进程运行…",
            """
            {"type":"object","properties":{
              "runId":{"type":"string","description":"进程运行 id;给出时忽略其他条件"},
              "edgeId":{"type":"string"},
              "processType":{"type":"string","description":"cv / batch / enroll / calibration"},
              "status":{"type":"string","description":"ACTIVE / FAILED / SUCCEEDED / STOPPED 或逗号分隔的状态"},
              "windowHours":{"type":"integer"},
              "limit":{"type":"integer"}
            }}""");

    private final EdgeTelemetryService telemetry;

    public GetEdgeProcessRunsTool(EdgeTelemetryService telemetry) {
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
        UUID runId = OpsToolArgs.getUuid(args, "runId");
        if (runId != null) {
            EdgeProcessRunDetailResponse d = telemetry.run(runId, DETAIL_LOGS);
            if (d == null) {
                return new NotFound(runId.toString(), false, "没有这条进程运行记录");
            }
            return new Detail(TelemetryViews.run(d.run()), d.errorLogs(), d.warnLogs(), d.totalLogs(),
                    d.recentLogs().stream().map(l -> TelemetryViews.log(l, false)).toList());
        }
        String status = OpsToolArgs.getString(args, "status");
        int window = OpsToolArgs.getInt(args, "windowHours", 24, 1, 168);
        int limit = OpsToolArgs.getInt(args, "limit", 10, 1, MAX_LIMIT);
        OffsetDateTime from = OffsetDateTime.now().minusHours(window);
        if (status != null && status.equalsIgnoreCase("ACTIVE")) {
            status = String.join(",", EdgeTelemetryQueries.ACTIVE_RUN_STATUSES);
            from = null;
        } else if (status != null && status.equalsIgnoreCase("FAILED")) {
            status = String.join(",", EdgeTelemetryQueries.FAILED_RUN_STATUSES);
        }
        PageResponse<EdgeProcessRunResponse> page = telemetry.runs(OpsToolArgs.getString(args, "edgeId"),
                OpsToolArgs.getString(args, "processType"), null, status, from, null, 0, limit);
        return new ListResult(from == null ? null : window, page.totalElements(),
                page.items().stream().map(TelemetryViews::run).toList());
    }

    public record Detail(TelemetryViews.RunView run, long errorLogs, long warnLogs, long totalLogs,
                         List<TelemetryViews.LogView> recentLogs) {}

    /** @param windowHours 为 null 表示不限时间(查询 ACTIVE 时) */
    public record ListResult(Integer windowHours, long total, List<TelemetryViews.RunView> items) {}

    public record NotFound(String runId, boolean found, String note) {}
}
