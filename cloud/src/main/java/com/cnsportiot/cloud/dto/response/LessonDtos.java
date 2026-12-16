package com.cnsportiot.cloud.dto.response;

import com.cnsportiot.contracts.enums.FeedbackSeverity;
import com.cnsportiot.cloud.domain.enums.LessonStatus;
import com.cnsportiot.cloud.domain.enums.ScheduleType;
import com.cnsportiot.contracts.enums.SessionStatus;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 课程管理与课堂实况响应 DTO */
public final class LessonDtos {
    private LessonDtos() {}

    /**
     * 5.1/5.2/5.3 课程。
     *
     * <p>排课字段追加在末尾,旧前端忽略即可。周期课的 scheduledAt 是第一次课的开始时间;
     * 要显示"下次上课",读 nextOccurrence。
     *
     * @param nextOccurrence 今天及以后第一个未取消的课次,没有时为空
     */
    public record LessonResponse(
            UUID lessonId,
            UUID teacherId,
            String title,
            String classCode,
            List<String> actionTypes,
            List<String> enabledCheckpoints,
            String zoneConfigRef,
            String gradeBand,
            OffsetDateTime scheduledAt,
            Integer durationMinutes,
            LessonStatus status,
            int enrolledCount,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            ScheduleType scheduleType,
            UUID termId,
            Integer weekday,
            LocalTime startTime,
            LocalDate startDate,
            LocalDate endDate,
            ScheduleDtos.OccurrenceResponse nextOccurrence) {}

    /** 5.6/5.7 参课名单项 */
    public record EnrollmentResponse(
            UUID studentId,
            String studentNo,
            String displayName,
            boolean galleryReady,
            OffsetDateTime enrolledAt) {}

    /**
     * 5.9/5.10 课堂实况。
     *
     * @param occurrence 今天的课次;今天没有排课时为空。周期课的实况只统计这个课次下的录制
     */
    public record LessonLiveResponse(
            UUID lessonId,
            LessonStatus lessonStatus,
            ActiveSession activeSession,
            int presentStudentCount,
            Map<String, Long> clipCountByAction,
            List<LiveFeedbackItem> recentFeedback,
            List<SafetyAlertResponse> safetyAlerts,
            ScheduleDtos.OccurrenceResponse occurrence) {}

    public record ActiveSession(UUID sessionId, SessionStatus status, OffsetDateTime recordedAt) {}

    public record LiveFeedbackItem(
            UUID feedbackId,
            UUID studentId,
            String displayName,
            String actionType,
            String checkpointId,
            FeedbackSeverity severity,
            String cueText,
            OffsetDateTime occurredAt) {}

    /** 安全提醒 */
    public record SafetyAlertResponse(
            UUID feedbackId,
            UUID studentId,
            String displayName,
            String actionType,
            String checkpointId,
            FeedbackSeverity severity,
            String message,
            OffsetDateTime occurredAt) {}
}
