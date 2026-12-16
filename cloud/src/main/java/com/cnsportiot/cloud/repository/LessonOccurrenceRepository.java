package com.cnsportiot.cloud.repository;

import com.cnsportiot.cloud.domain.entity.LessonOccurrence;
import com.cnsportiot.cloud.domain.enums.OccurrenceStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface LessonOccurrenceRepository extends JpaRepository<LessonOccurrence, UUID> {

    List<LessonOccurrence> findByLessonIdOrderByOccurrenceDateAsc(UUID lessonId);

    Optional<LessonOccurrence> findByLessonIdAndOccurrenceDate(UUID lessonId, LocalDate date);

    /**
     * 某门课从某天起最近的一次还没上完的课次(待上或进行中),列表页显示"下次上课"用。
     * 今天的课已经上完时,下次课是下一周的,而不是今天
     */
    Optional<LessonOccurrence> findFirstByLessonIdAndOccurrenceDateGreaterThanEqualAndStatusInOrderByOccurrenceDateAsc(
            UUID lessonId, LocalDate from, Collection<OccurrenceStatus> statuses);

    /** 批量取多门课的下次课次,避免列表页 N+1。口径同上 */
    @Query("""
            SELECT o FROM LessonOccurrence o
            WHERE o.lessonId IN :lessonIds
              AND o.occurrenceDate >= :from
              AND o.status IN :statuses
              AND o.occurrenceDate = (
                  SELECT MIN(o2.occurrenceDate) FROM LessonOccurrence o2
                  WHERE o2.lessonId = o.lessonId
                    AND o2.occurrenceDate >= :from
                    AND o2.status IN :statuses)
            """)
    List<LessonOccurrence> findNextForLessons(@Param("lessonIds") Collection<UUID> lessonIds,
                                              @Param("from") LocalDate from,
                                              @Param("statuses") Collection<OccurrenceStatus> statuses);
}
