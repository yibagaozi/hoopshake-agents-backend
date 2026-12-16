package com.cnsportiot.cloud.domain.entity;

import com.cnsportiot.cloud.domain.enums.CancelReason;
import com.cnsportiot.cloud.domain.enums.OccurrenceOrigin;
import com.cnsportiot.cloud.domain.enums.OccurrenceStatus;
import jakarta.persistence.*;
import lombok.*;
import org.springframework.data.domain.Persistable;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * 课次:某门课在某一天的一次上课。
 *
 * <p>三层关系:课程(lesson)一对多课次,课次一对多录制。
 * 课次是日历上的一次具体上课,录制是边缘端一次开始到结束的采集(对应 {@code training_session})。
 *
 * <p>id 不由数据库生成,而是由课程 id 与日期确定性推导
 * (见 {@link com.cnsportiot.contracts.id.OccurrenceIds}),所以同一门课同一天最多一个课次,
 * 边缘端也能在不联网的情况下算出同一个 id。
 */
@Entity
@Table(name = "lesson_occurrence",
        uniqueConstraints = @UniqueConstraint(name = "uk_lesson_occurrence_day",
                columnNames = {"lesson_id", "occurrence_date"}),
        // 按课程取课次走唯一约束自带的 (lesson_id, occurrence_date) 索引;这里只补按日期查的
        indexes = @Index(name = "idx_lesson_occurrence_date", columnList = "occurrence_date, status"))
@Getter @Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class LessonOccurrence implements Persistable<UUID> {

    /** 由 OccurrenceIds 推导,不自动生成 */
    @Id
    @Column(updatable = false, nullable = false)
    private UUID id;

    /**
     * id 是预先赋值的,Spring Data 无法据此判断是新增还是更新,
     * 默认会先按 id 查一次再合并。这里自己标记:新建对象为新,从库里读出或保存过之后为旧
     */
    @Transient
    @Builder.Default
    private boolean fresh = true;

    @Override
    public boolean isNew() {
        return fresh;
    }

    @PostLoad
    @PostPersist
    void markPersisted() {
        this.fresh = false;
    }

    @Column(name = "lesson_id", nullable = false)
    private UUID lessonId;

    /** 上课日期(学校所在时区) */
    @Column(name = "occurrence_date", nullable = false)
    private LocalDate occurrenceDate;

    @Column(name = "starts_at", nullable = false)
    private OffsetDateTime startsAt;

    @Column(name = "ends_at", nullable = false)
    private OffsetDateTime endsAt;

    /** 第几次课,只给未取消的课次按日期顺序编号;取消的为空 */
    @Column(name = "seq_no")
    private Integer seqNo;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    @Builder.Default
    private OccurrenceStatus status = OccurrenceStatus.SCHEDULED;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private OccurrenceOrigin origin;

    @Enumerated(EnumType.STRING)
    @Column(name = "cancel_reason", length = 16)
    private CancelReason cancelReason;

    /** 取消说明(如"国庆节")或补课说明 */
    @Column(name = "cancel_note", length = 128)
    private String cancelNote;

    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    @PrePersist
    void onCreate() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = OffsetDateTime.now(ZoneOffset.UTC);
    }

    public boolean isCancelled() {
        return status == OccurrenceStatus.CANCELLED;
    }

    /** 取消:不再参与"第几次课"的编号 */
    public void cancel(CancelReason reason, String note) {
        this.status = OccurrenceStatus.CANCELLED;
        this.cancelReason = reason;
        this.cancelNote = note;
        this.seqNo = null;
    }

    /** 撤销取消,回到待上课。编号由调用方重排 */
    public void reinstate() {
        this.status = OccurrenceStatus.SCHEDULED;
        this.cancelReason = null;
        this.cancelNote = null;
    }
}
