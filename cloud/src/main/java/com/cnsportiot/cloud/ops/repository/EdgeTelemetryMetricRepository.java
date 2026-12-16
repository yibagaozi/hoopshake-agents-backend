package com.cnsportiot.cloud.ops.repository;

import java.time.OffsetDateTime;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.Modifying;
import com.cnsportiot.cloud.ops.entity.EdgeTelemetryMetric;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.util.Optional;

public interface EdgeTelemetryMetricRepository
        extends JpaRepository<EdgeTelemetryMetric, java.util.UUID>, JpaSpecificationExecutor<EdgeTelemetryMetric> {
    Optional<EdgeTelemetryMetric> findByEventId(String eventId);

    /**
     * 删除早于 cutoff 的一批记录,返回删除行数。分批调用直到返回值小于 limit。
     */
    @Transactional
    @Modifying
    @Query(value = "DELETE FROM edge_telemetry_metric WHERE id IN "
            + "(SELECT id FROM edge_telemetry_metric WHERE occurred_at < :cutoff LIMIT :limit)", nativeQuery = true)
    int deleteOlderThan(@Param("cutoff") OffsetDateTime cutoff, @Param("limit") int limit);
}
