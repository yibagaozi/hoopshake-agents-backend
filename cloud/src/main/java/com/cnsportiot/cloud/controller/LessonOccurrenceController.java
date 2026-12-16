package com.cnsportiot.cloud.controller;

import com.cnsportiot.cloud.annotation.CurrentUser;
import com.cnsportiot.cloud.annotation.RequireRole;
import com.cnsportiot.cloud.domain.enums.Role;
import com.cnsportiot.cloud.dto.request.ScheduleRequests.CancelOccurrenceRequest;
import com.cnsportiot.cloud.dto.request.ScheduleRequests.MakeupOccurrenceRequest;
import com.cnsportiot.cloud.dto.response.ScheduleDtos.OccurrenceResponse;
import com.cnsportiot.cloud.dto.response.ScheduleDtos.TermResponse;
import com.cnsportiot.cloud.security.AuthUser;
import com.cnsportiot.cloud.service.LessonService;
import com.cnsportiot.contracts.common.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** 教师侧:可选学期与课次维护(补课、取消、恢复) */
@RestController
@RequestMapping("/api/teacher")
@RequireRole(Role.TEACHER)
public class LessonOccurrenceController {

    private final LessonService lessonService;

    public LessonOccurrenceController(LessonService lessonService) {
        this.lessonService = lessonService;
    }

    @GetMapping("/terms")
    public ApiResponse<List<TermResponse>> terms() {
        return ApiResponse.ok(lessonService.listTerms());
    }

    /** 全部课次,按日期升序,包含已取消的 */
    @GetMapping("/lessons/{lessonId}/occurrences")
    public ApiResponse<List<OccurrenceResponse>> list(@PathVariable UUID lessonId, @CurrentUser AuthUser me) {
        return ApiResponse.ok(lessonService.listOccurrences(lessonId, me.accountId()));
    }

    /** 添加补课 */
    @PostMapping("/lessons/{lessonId}/occurrences")
    public ApiResponse<OccurrenceResponse> addMakeup(@PathVariable UUID lessonId,
                                                     @Valid @RequestBody MakeupOccurrenceRequest request,
                                                     @CurrentUser AuthUser me) {
        return ApiResponse.ok(lessonService.addMakeup(lessonId, request, me.accountId()));
    }

    /** 取消某一次课。已有录制或已经过去的课次不能取消 */
    @PostMapping("/lessons/{lessonId}/occurrences/{occurrenceId}/cancel")
    public ApiResponse<OccurrenceResponse> cancel(@PathVariable UUID lessonId, @PathVariable UUID occurrenceId,
                                                  @Valid @RequestBody(required = false) CancelOccurrenceRequest request,
                                                  @CurrentUser AuthUser me) {
        String note = request == null ? null : request.note();
        return ApiResponse.ok(lessonService.cancelOccurrence(lessonId, occurrenceId, note, me.accountId()));
    }

    /** 恢复一次已取消的课 */
    @PostMapping("/lessons/{lessonId}/occurrences/{occurrenceId}/restore")
    public ApiResponse<OccurrenceResponse> restore(@PathVariable UUID lessonId, @PathVariable UUID occurrenceId,
                                                   @CurrentUser AuthUser me) {
        return ApiResponse.ok(lessonService.restoreOccurrence(lessonId, occurrenceId, me.accountId()));
    }
}
