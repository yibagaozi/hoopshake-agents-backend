package com.cnsportiot.cloud.domain.entity;

import com.cnsportiot.cloud.domain.common.AuditableEntity;
import com.cnsportiot.cloud.domain.enums.MemoryKind;
import com.cnsportiot.cloud.domain.enums.MemorySource;
import com.cnsportiot.cloud.domain.enums.MemoryStatus;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * 长期学情记忆:跨会话保留的、关于某个学生的稳定事实。
 *
 * <p>召回时按 {@link com.cnsportiot.cloud.harness.memory.MemoryDecay} 打分:基础重要度随
 * 距上次确认的时间按类别半衰期折减,再乘来源权重。挂了检查点的弱点记忆,
 * 在即时反馈持续达标后由系统标记为已取代。
 */
@Entity
@Table(name = "student_memory", indexes = {
        @Index(name = "idx_student_memory_student", columnList = "student_id, status, last_confirmed_at"),
        @Index(name = "idx_student_memory_checkpoint", columnList = "student_id, checkpoint_id, status")
})
@Getter @Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class StudentMemory extends AuditableEntity {

    @Column(name = "student_id", nullable = false)
    private UUID studentId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private MemoryKind kind;

    @Column(nullable = false, columnDefinition = "text")
    private String content;

    @Column(name = "action_type", length = 24)
    private String actionType;

    /** 挂上检查点,这条记忆才可能被客观测量推翻 */
    @Column(name = "checkpoint_id", length = 64)
    private String checkpointId;

    /** 基础重要度 0..1;衰减在其上按时间折减,不改这个值 */
    @Column(nullable = false, precision = 4, scale = 3)
    private BigDecimal importance;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    @Builder.Default
    private MemoryStatus status = MemoryStatus.ACTIVE;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private MemorySource source;

    /** 佐证:创建时的测量、推翻时的反馈样本 */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    private Map<String, Object> evidence;

    @Column(name = "occurred_at", nullable = false)
    private OffsetDateTime occurredAt;

    /** 上次确认该事实仍成立的时刻,衰减从这里算起 */
    @Column(name = "last_confirmed_at", nullable = false)
    private OffsetDateTime lastConfirmedAt;

    @Column(name = "superseded_at")
    private OffsetDateTime supersededAt;

    @Column(name = "superseded_reason", length = 255)
    private String supersededReason;

    /** 录入人账号;系统归纳为空 */
    @Column(name = "created_by")
    private UUID createdBy;

    public boolean isActive() {
        return status == MemoryStatus.ACTIVE;
    }
}
