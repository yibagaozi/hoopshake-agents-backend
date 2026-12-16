package com.cnsportiot.cloud.dto.request;

import com.cnsportiot.cloud.domain.enums.HolidayKind;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

/** 学期、节假日、课次相关请求体 */
public final class ScheduleRequests {

    private ScheduleRequests() {}

    public record TermRequest(
            @NotBlank @Size(max = 64) String name,
            @NotNull LocalDate startDate,
            @NotNull LocalDate endDate) {}

    /**
     * 一天的节假日数据。
     *
     * @param followsWeekday 只对调休上班日有效:当天按周几的课表上课(1=周一 … 7=周日),不填表示不上课
     */
    public record HolidayItem(
            @NotNull LocalDate day,
            @NotNull HolidayKind kind,
            @NotBlank @Size(max = 32) String name,
            @Min(1) @Max(7) Integer followsWeekday) {}

    /**
     * 批量导入节假日。
     *
     * @param replaceYear 填了年份时,该年里库中已有、但本次未提供的日期会被删除,
     *                    用于整年重新导入以更正错误;不填则只新增或覆盖本次提供的日期
     */
    public record HolidayImportRequest(
            @NotEmpty @Valid List<HolidayItem> items,
            @Size(max = 128) String source,
            Integer replaceYear) {}

    public record CancelOccurrenceRequest(@Size(max = 128) String note) {}

    public record MakeupOccurrenceRequest(
            @NotNull LocalDate date,
            LocalTime startTime,
            @Size(max = 128) String note) {}
}
