package com.cnsportiot.cloud.controller;

import com.cnsportiot.cloud.annotation.RequireRole;
import com.cnsportiot.cloud.domain.enums.Role;
import com.cnsportiot.cloud.dto.request.ScheduleRequests.HolidayImportRequest;
import com.cnsportiot.cloud.dto.request.ScheduleRequests.TermRequest;
import com.cnsportiot.cloud.dto.response.ScheduleDtos.HolidayImportResponse;
import com.cnsportiot.cloud.dto.response.ScheduleDtos.HolidayResponse;
import com.cnsportiot.cloud.dto.response.ScheduleDtos.TermResponse;
import com.cnsportiot.cloud.schedule.ScheduleAdminService;
import com.cnsportiot.contracts.common.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** 管理员:学期与节假日维护 */
@RestController
@RequestMapping("/api/admin")
@RequireRole(Role.ADMIN)
public class ScheduleAdminController {

    private final ScheduleAdminService service;

    public ScheduleAdminController(ScheduleAdminService service) {
        this.service = service;
    }

    @GetMapping("/terms")
    public ApiResponse<List<TermResponse>> terms() {
        return ApiResponse.ok(service.listTerms().stream().map(TermResponse::of).toList());
    }

    @PostMapping("/terms")
    public ApiResponse<TermResponse> createTerm(@Valid @RequestBody TermRequest request) {
        return ApiResponse.ok(TermResponse.of(service.createTerm(request)));
    }

    /** 修改学期;起止日期与学期一致的周期课随之调整 */
    @PutMapping("/terms/{termId}")
    public ApiResponse<TermResponse> updateTerm(@PathVariable UUID termId, @Valid @RequestBody TermRequest request) {
        return ApiResponse.ok(TermResponse.of(service.updateTerm(termId, request)));
    }

    /** 仍被课程引用的学期不能删除 */
    @DeleteMapping("/terms/{termId}")
    public ApiResponse<Void> deleteTerm(@PathVariable UUID termId) {
        service.deleteTerm(termId);
        return ApiResponse.ok();
    }

    @GetMapping("/holidays")
    public ApiResponse<List<HolidayResponse>> holidays(@RequestParam int year) {
        return ApiResponse.ok(service.listHolidays(year));
    }

    /** 批量导入;只有实际变化的日期触发重新同步 */
    @PostMapping("/holidays/import")
    public ApiResponse<HolidayImportResponse> importHolidays(@Valid @RequestBody HolidayImportRequest request) {
        return ApiResponse.ok(service.importHolidays(request));
    }

    @DeleteMapping("/holidays/{day}")
    public ApiResponse<HolidayImportResponse> deleteHoliday(
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate day) {
        return ApiResponse.ok(service.deleteHoliday(day));
    }
}
