package com.cnsportiot.cloud.domain.entity;

import com.cnsportiot.cloud.domain.common.AuditableEntity;
import com.cnsportiot.cloud.domain.enums.LessonStatus;
import com.cnsportiot.cloud.domain.enums.ScheduleType;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 课程:学期内不变的定义,包括名单、训练动作、检查点,以及边缘端的人脸库与标定作用域。
 * 一门周期课在日历上展开为多个课次({@link LessonOccurrence}),每个课次可以有多段录制。
 */
@Entity
@Table(name = "lesson")
@Getter @Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class Lesson extends AuditableEntity {

    @Column(name = "teacher_id", nullable = false)
    private UUID teacherId;

    @Column(nullable = false, length = 128)
    private String title;

    /** 本节练的动作,如 ["shot","layup"]。用 Hibernate 原生 JSON 映射 List。 */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "action_types", nullable = false, columnDefinition = "jsonb")
    @Builder.Default
    private List<String> actionTypes = List.of();

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "enabled_checkpoints", nullable = false, columnDefinition = "jsonb")
    @Builder.Default
    private List<String> enabledCheckpoints = List.of();

    @Column(name = "zone_config_ref", length = 255)
    private String zoneConfigRef;

    @Column(name = "grade_band", length = 16)
    private String gradeBand;

    @Column(name = "scheduled_at")
    private OffsetDateTime scheduledAt;

    @Column(name = "class_code", length = 64)
    private String classCode;

    @Column(name = "duration_minutes")
    private Integer durationMinutes;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    @Builder.Default
    private LessonStatus status = LessonStatus.PLANNED;

    // ---- 排课 ----
    // 单次课只用 scheduledAt;周期课用下面这组字段,课次由 OccurrenceService 按规则展开并落表。
    // 对周期课,scheduledAt 冗余存第一次课的开始时间,让按 scheduledAt 排序的旧列表与旧前端照常工作。

    @Enumerated(EnumType.STRING)
    @Column(name = "schedule_type", nullable = false, length = 16)
    @Builder.Default
    private ScheduleType scheduleType = ScheduleType.ONCE;

    /** 所属学期。周期课必填,用于限定起止日期 */
    @Column(name = "term_id")
    private UUID termId;

    /** 每周上课的星期,1=周一 … 7=周日(ISO 8601) */
    @Column(name = "weekday")
    private Integer weekday;

    /** 上课开始时间(学校所在时区的本地时间) */
    @Column(name = "start_time")
    private LocalTime startTime;

    /** 周期起始日期(含),默认取学期开始日;课程晚于学期开始时可单独设置 */
    @Column(name = "start_date")
    private LocalDate startDate;

    /** 周期结束日期(含),默认取学期结束日 */
    @Column(name = "end_date")
    private LocalDate endDate;

    public boolean isWeekly() {
        return scheduleType == ScheduleType.WEEKLY;
    }
}
