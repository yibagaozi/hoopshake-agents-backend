package com.cnsportiot.cloud.harness.tool.impl;

import com.cnsportiot.cloud.harness.memory.StudentMemoryService;
import com.cnsportiot.cloud.harness.tool.AgentTool;
import com.cnsportiot.cloud.harness.tool.ScopeKind;
import com.cnsportiot.cloud.harness.tool.ToolContext;
import com.cnsportiot.cloud.harness.tool.ToolSpec;
import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.contracts.error.ErrorCode;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;

/** 教师侧:某学生的长期学情记忆。studentId 归属由教师闸校验 */
@Component
public class GetStudentMemoryForTeacherTool implements AgentTool {

    private static final ToolSpec SPEC = ToolSpec.readOnly(
            "get_student_learning_profile",
            "获取指定学生的长期学情记录:伤病、训练目标、偏好、由多次课测量归纳出的技术弱点(已纠正的不返回),"
                    + "每条带来源、最近确认时间与相关度。分析单个学生、安排个别指导前调用。",
            "正在查看该学生的学情档案…",
            """
            {"type":"object","properties":{
              "studentId":{"type":"string","description":"学生 id"}
            },"required":["studentId"]}""");

    private final StudentMemoryService memoryService;

    public GetStudentMemoryForTeacherTool(StudentMemoryService memoryService) {
        this.memoryService = memoryService;
    }

    @Override
    public ToolSpec spec() {
        return SPEC;
    }

    @Override
    public ScopeKind scope() {
        return ScopeKind.TEACHER;
    }

    @Override
    public Object execute(Map<String, Object> args, ToolContext ctx) {
        UUID studentId = ToolArgs.getUuid(args, "studentId");
        if (studentId == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "studentId 缺失或非法");
        }
        return memoryService.view(studentId);
    }
}
