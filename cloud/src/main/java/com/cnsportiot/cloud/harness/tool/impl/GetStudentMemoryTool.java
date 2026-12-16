package com.cnsportiot.cloud.harness.tool.impl;

import com.cnsportiot.cloud.harness.memory.StudentMemoryService;
import com.cnsportiot.cloud.harness.tool.AgentTool;
import com.cnsportiot.cloud.harness.tool.ToolContext;
import com.cnsportiot.cloud.harness.tool.ToolSpec;
import org.springframework.stereotype.Component;

import java.util.Map;

/** 学生侧:系统记录的、关于当前学生的长期学情。身份只取 ctx.studentId() */
@Component
public class GetStudentMemoryTool implements AgentTool {

    private static final ToolSpec SPEC = ToolSpec.readOnly(
            "get_my_learning_profile",
            "获取系统记录的关于当前学生的长期情况:伤病、训练目标、偏好、已知的技术弱点(弱点来自多次课的测量归纳,"
                    + "已经纠正的不会出现)。学生问'我还有哪些问题/之前说过的伤怎么样了/我的目标'时调用。"
                    + "系统提示词里已带入最相关的几条,需要完整列表时再调用。",
            "正在查看你的学习档案…",
            "{\"type\":\"object\",\"properties\":{}}");

    private final StudentMemoryService memoryService;

    public GetStudentMemoryTool(StudentMemoryService memoryService) {
        this.memoryService = memoryService;
    }

    @Override
    public ToolSpec spec() {
        return SPEC;
    }

    @Override
    public Object execute(Map<String, Object> args, ToolContext ctx) {
        return memoryService.view(ctx.studentId());
    }
}
