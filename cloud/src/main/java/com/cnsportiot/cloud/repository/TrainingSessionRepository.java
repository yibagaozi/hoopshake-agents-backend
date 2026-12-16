package com.cnsportiot.cloud.repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.cnsportiot.cloud.domain.entity.TrainingSession;
import com.cnsportiot.contracts.enums.SessionStatus;

/** 训练会话仓储 */
public interface TrainingSessionRepository extends JpaRepository<TrainingSession, UUID> {

    Optional<TrainingSession> findFirstByLessonIdAndStatusNotOrderByRecordedAtDesc(UUID lessonId, SessionStatus status);

    /**
     * 以边缘端给定的录制 id 插入一条骨架行,其余字段随后由受管实体补齐。
     *
     * <p>实体主键是 {@code @GeneratedValue}。给新实体预先设好 id 再 save,Spring Data 会判定为已存在而走 merge,
     * Hibernate 7 查不到这一行时直接抛乐观锁异常,首次上报因此必然失败。这里改为先原生插入。
     * ON CONFLICT DO NOTHING:同一录制的两条首报并发到达时只插入一次,返回 0 的一方按"已存在"处理。
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            INSERT INTO training_session (id, created_at, updated_at, lesson_id, occurrence_id, status)
            VALUES (:id, now(), now(), :lessonId, :occurrenceId, :status)
            ON CONFLICT (id) DO NOTHING
            """, nativeQuery = true)
    int insertShell(@Param("id") UUID id, @Param("lessonId") UUID lessonId,
                    @Param("occurrenceId") UUID occurrenceId, @Param("status") String status);

    /** 某课次下最近一段未出报告的录制。周期课的实况只看当天课次,不能像单次课那样取整门课最近一段 */
    Optional<TrainingSession> findFirstByOccurrenceIdAndStatusNotOrderByRecordedAtDesc(UUID occurrenceId,
                                                                                        SessionStatus status);

    /** 课次是否已有录制:有录制的课次属于历史事实,规则变更时不得删除 */
    boolean existsByOccurrenceId(UUID occurrenceId);

    /** 课次下是否仍有未结束的录制(还停在 CREATED) */
    boolean existsByOccurrenceIdAndStatus(UUID occurrenceId, SessionStatus status);

    @Query("SELECT DISTINCT ts.occurrenceId FROM TrainingSession ts WHERE ts.occurrenceId IN :ids")
    List<UUID> findOccurrenceIdsWithSessions(@Param("ids") java.util.Collection<UUID> occurrenceIds);

    @Query("SELECT MAX(s.recordedAt) FROM TrainingSession s JOIN ActionClip c ON c.sessionId = s.id WHERE c.studentId = :studentId")
    Optional<OffsetDateTime> findLastRecordedAtByStudentId(@Param("studentId") UUID studentId);

    Optional<TrainingSession> findByIdAndLessonId(UUID id, UUID lessonId);

    List<TrainingSession> findByLessonId(UUID lessonId);

    @Query("SELECT ts FROM TrainingSession ts WHERE ts.lessonId = :lessonId AND ts.status = :status ORDER BY ts.recordedAt DESC")
    List<TrainingSession> findByLessonIdAndStatus(@Param("lessonId") UUID lessonId, @Param("status") SessionStatus status);

    @Query("SELECT ts FROM TrainingSession ts WHERE ts.lessonId = :lessonId ORDER BY ts.recordedAt DESC LIMIT 1")
    Optional<TrainingSession> findLatestByLessonId(@Param("lessonId") UUID lessonId);

    // 学生训练数据端点:某学生参与过的会话(有其片段),按生成时间倒序,可选日期过滤
    @Query("""
            SELECT DISTINCT s FROM TrainingSession s JOIN ActionClip c ON c.sessionId = s.id
            WHERE c.studentId = :sid
              AND (cast(:from as java.time.OffsetDateTime) IS NULL OR s.generatedAt >= :from)
              AND (cast(:to as java.time.OffsetDateTime) IS NULL OR s.generatedAt <= :to)
            ORDER BY s.generatedAt DESC
            """)
    Page<TrainingSession> findSessionsByStudent(
            @Param("sid") UUID sid,
            @Param("from") OffsetDateTime from,
            @Param("to") OffsetDateTime to,
            Pageable pageable);
}
