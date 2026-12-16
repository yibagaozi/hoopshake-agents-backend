package com.cnsportiot.cloud.ops.service;

import com.cnsportiot.cloud.ops.config.OpsProperties;
import com.cnsportiot.cloud.ops.repository.EdgeProcessRunRepository;
import com.cnsportiot.cloud.ops.repository.EdgeTelemetryLogRepository;
import com.cnsportiot.cloud.ops.repository.EdgeTelemetryMetricRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.function.BiFunction;

/**
 * 场边遥测保留期清理:每天定时删除过期的日志、指标与进程运行记录。
 *
 * <p>分批删除,每批一个短事务,不长时间持锁;单次每张表有批数上限,删不完的留到下一次。
 * 多实例部署时各实例都会执行,彼此只是多删或少删几批,没有正确性问题。任何异常只记日志。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EdgeTelemetryRetentionJob {

    private final EdgeTelemetryLogRepository logRepository;
    private final EdgeTelemetryMetricRepository metricRepository;
    private final EdgeProcessRunRepository runRepository;
    private final OpsProperties props;

    @Scheduled(cron = "${hoopshake.ops.telemetry.cleanup-cron:0 30 3 * * *}")
    public void cleanup() {
        OpsProperties.Telemetry cfg = props.getTelemetry();
        if (!cfg.isRetentionEnabled()) {
            return;
        }
        OffsetDateTime now = OffsetDateTime.now();
        long logs = purge("edge_telemetry_log", cfg.getLogRetentionDays(), now, logRepository::deleteOlderThan);
        long metrics = purge("edge_telemetry_metric", cfg.getMetricRetentionDays(), now, metricRepository::deleteOlderThan);
        long runs = purge("edge_process_run", cfg.getRunRetentionDays(), now, runRepository::deleteOlderThan);
        if (logs + metrics + runs > 0) {
            log.info("场边遥测保留期清理完成:日志 {} 行,指标 {} 行,进程运行记录 {} 行", logs, metrics, runs);
        }
    }

    private long purge(String table, int retentionDays, OffsetDateTime now,
                       BiFunction<OffsetDateTime, Integer, Integer> deleter) {
        if (retentionDays <= 0) {
            return 0;
        }
        OpsProperties.Telemetry cfg = props.getTelemetry();
        int batch = Math.max(100, cfg.getDeleteBatchSize());
        int maxBatches = Math.max(1, cfg.getMaxBatchesPerRun());
        OffsetDateTime cutoff = now.minusDays(retentionDays);
        long total = 0;
        try {
            for (int i = 0; i < maxBatches; i++) {
                int n = deleter.apply(cutoff, batch);
                total += n;
                if (n < batch) {
                    return total;
                }
            }
            log.warn("{} 过期数据较多,本次已删 {} 行,其余留到下一次清理", table, total);
        } catch (RuntimeException e) {
            log.warn("{} 保留期清理失败(已删 {} 行): {}", table, total, e.toString());
        }
        return total;
    }
}
