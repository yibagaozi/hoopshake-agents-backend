package com.cnsportiot.cloud.dto.request;

import com.cnsportiot.cloud.domain.enums.LessonStatus;
import com.cnsportiot.cloud.domain.enums.ScheduleType;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** 课程管理请求 DTO */
public final class LessonRequests {
    private LessonRequests() {}

    /**
     * 5.1 创建课程。
     *
     * <p>scheduleType 缺省为 ONCE,此时只看 scheduledAt,行为与改造前一致。
     * WEEKLY 时需要 weekday 与 startTime;termId 与 startDate/endDate 至少给一组:
     * 给了 termId 时起止日期默认取学期起止日,单独给出的起止日期必须落在学期内。
     * WEEKLY 时 scheduledAt 由系统填为第一次课的开始时间,请求里的值被忽略。
     */
    public record CreateLessonRequest(
            @NotBlank @Size(max = 128) String title,
            @Size(max = 32) String classCode,
            @NotEmpty(message = "训练动作不能为空") List<String> actionTypes,
            List<String> enabledCheckpoints,
            @Size(max = 255) String zoneConfigRef,
            @Size(max = 16) String gradeBand,
            OffsetDateTime scheduledAt,
            @Min(10) @Max(240) Integer durationMinutes,
            ScheduleType scheduleType,
            UUID termId,
            @Min(1) @Max(7) Integer weekday,
            LocalTime startTime,
            LocalDate startDate,
            LocalDate endDate) {}

    /**
     * 5.4 更新课程(字段均可选)。单次课仅 PLANNED 可改;周期课在结课(FINISHED)前都可以改,
     * 改动排课字段后课次会重新同步,只影响今天及以后、且没有录制的课次。
     */
    public record UpdateLessonRequest(
            @Size(max = 128) String title,
            @Size(max = 32) String classCode,
            List<String> actionTypes,
            List<String> enabledCheckpoints,
            @Size(max = 255) String zoneConfigRef,
            @Size(max = 16) String gradeBand,
            OffsetDateTime scheduledAt,
            @Min(10) @Max(240) Integer durationMinutes,
            ScheduleType scheduleType,
            UUID termId,
            @Min(1) @Max(7) Integer weekday,
            LocalTime startTime,
            LocalDate startDate,
            LocalDate endDate) {

        /** 是否涉及排课字段。只改标题、动作等时不必重新同步课次 */
        public boolean touchesSchedule() {
            return scheduledAt != null || durationMinutes != null || scheduleType != null || termId != null
                    || weekday != null || startTime != null || startDate != null || endDate != null;
        }
    }

    /** 5.5 状态推进 */
    public record UpdateLessonStatusRequest(
            @NotNull LessonStatus status) {}

    /** 5.7 批量报名 */
    public record EnrollStudentsRequest(
            @NotEmpty(message = "学生列表不能为空") List<UUID> studentIds) {}
}
