package com.cnsportiot.cloud.ops.tool;

import com.cnsportiot.cloud.harness.tool.AgentTool;
import com.cnsportiot.cloud.harness.tool.ScopeKind;
import com.cnsportiot.cloud.harness.tool.ToolContext;
import com.cnsportiot.cloud.harness.tool.ToolSpec;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.EdgeTelemetryLogResponse;
import com.cnsportiot.cloud.ops.service.EdgeTelemetryService;
import com.cnsportiot.contracts.common.PageResponse;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 运维工具(scope=OPS,只读):检索场边日志,按时间倒序。长文本截断,堆栈默认不返回。
 */
@Component
public class SearchEdgeLogsTool implements AgentTool {

    static final int MAX_LIMIT = 30;
    static final int MAX_STACKS = 5;

    private static final ToolSpec SPEC = ToolSpec.readOnly(
            "search_edge_logs",
            "检索场边日志(Java 程序、算法与采集进程的输出),按时间倒序。可按 edgeId、level(ERROR/WARN/INFO)、"
                    + "processType(cv/batch/enroll/calibration)、keyword(匹配内容、logger、异常类与异常信息)、"
                    + "sessionId(录制 id)、runId(进程运行 id)过滤。windowHours 默认 24、最大 168;limit 默认 20、最大 30。"
                    + "includeStack=true 时前 5 条附带截断后的堆栈。看到错误归并结果后,用 keyword 或 runId 取原文。",
            "正在检索场边日志…",
            """
            {"type":"object","properties":{
              "edgeId":{"type":"string"},
              "level":{"type":"string","enum":["ERROR","WARN","INFO"]},
              "processType":{"type":"string","description":"cv / batch / enroll / calibration"},
              "keyword":{"type":"string","description":"不区分大小写的子串"},
              "sessionId":{"type":"string","description":"录制 id"},
              "runId":{"type":"string","description":"进程运行 id(UUID)"},
              "windowHours":{"type":"integer","description":"默认 24,最大 168"},
              "limit":{"type":"integer","description":"默认 20,最大 30"},
              "includeStack":{"type":"boolean","description":"默认 false"}
            }}""");

    private final EdgeTelemetryService telemetry;

    public SearchEdgeLogsTool(EdgeTelemetryService telemetry) {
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
        int window = OpsToolArgs.getInt(args, "windowHours", 24, 1, 168);
        int limit = OpsToolArgs.getInt(args, "limit", 20, 1, MAX_LIMIT);
        boolean withStack = OpsToolArgs.getBool(args, "includeStack", false);
        UUID runId = OpsToolArgs.getUuid(args, "runId");
        OffsetDateTime since = OffsetDateTime.now().minusHours(window);
        PageResponse<EdgeTelemetryLogResponse> page = telemetry.logs(
                OpsToolArgs.getString(args, "edgeId"), OpsToolArgs.getString(args, "level"), null,
                OpsToolArgs.getString(args, "processType"), null, runId,
                OpsToolArgs.getString(args, "sessionId"), null, null,
                OpsToolArgs.getString(args, "keyword"), since, null, 0, limit);
        List<TelemetryViews.LogView> items = new ArrayList<>();
        for (EdgeTelemetryLogResponse l : page.items()) {
            items.add(TelemetryViews.log(l, withStack && items.size() < MAX_STACKS));
        }
        return new Result(window, page.totalElements(), items.size(), items);
    }

    /** @param total 符合条件的总条数;items 只返回最新的若干条 */
    public record Result(int windowHours, long total, int returned, List<TelemetryViews.LogView> items) {}
}
