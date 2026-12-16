package com.cnsportiot.cloud.ops.tool;

import com.cnsportiot.cloud.harness.tool.AgentTool;
import com.cnsportiot.cloud.harness.tool.ScopeKind;
import com.cnsportiot.cloud.harness.tool.ToolContext;
import com.cnsportiot.cloud.harness.tool.ToolSpec;
import com.cnsportiot.cloud.harness.usage.TokenUsageService;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 运维工具(scope=OPS,只读):大模型用量总览。与运维台 GET /api/ops/token-usage/overview 同源。
 */
@Component
public class GetTokenUsageTool implements AgentTool {

    private static final ToolSpec SPEC = ToolSpec.readOnly(
            "get_token_usage",
            "大模型用量总览:窗口内总 token(输入、输出)、调用次数、活跃账号数、按来源(学生对话、教师对话、运维助手等)"
                    + "拆分,以及用量最高的账号。windowDays 默认 7、最大 90;topN 默认 5、最大 20。"
                    + "用于成本、配额与异常用量的问题。",
            "正在查看模型用量…",
            """
            {"type":"object","properties":{
              "windowDays":{"type":"integer","description":"默认 7,最大 90"},
              "topN":{"type":"integer","description":"默认 5,最大 20"}
            }}""");

    private final TokenUsageService usage;

    public GetTokenUsageTool(TokenUsageService usage) {
        this.usage = usage;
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
        return usage.overview(OpsToolArgs.getInt(args, "windowDays", 7, 1, 90),
                OpsToolArgs.getInt(args, "topN", 5, 1, 20));
    }
}
