package com.cnsportiot.cloud.ops;

import com.cnsportiot.cloud.ops.config.OpsProperties;
import com.cnsportiot.cloud.ops.repository.EdgeProcessRunRepository;
import com.cnsportiot.cloud.ops.repository.EdgeTelemetryLogRepository;
import com.cnsportiot.cloud.ops.repository.EdgeTelemetryMetricRepository;
import com.cnsportiot.cloud.ops.service.EdgeTelemetryRetentionJob;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 遥测保留期清理:分批删到删完为止,各表保留期独立,可整体关闭 */
class EdgeTelemetryRetentionJobTest {

    private EdgeTelemetryLogRepository logs;
    private EdgeTelemetryMetricRepository metrics;
    private EdgeProcessRunRepository runs;
    private OpsProperties props;
    private EdgeTelemetryRetentionJob job;

    @BeforeEach
    void setUp() {
        logs = mock(EdgeTelemetryLogRepository.class);
        metrics = mock(EdgeTelemetryMetricRepository.class);
        runs = mock(EdgeProcessRunRepository.class);
        props = new OpsProperties();
        props.getTelemetry().setDeleteBatchSize(1000);
        job = new EdgeTelemetryRetentionJob(logs, metrics, runs, props);
    }

    @Test
    void deletesInBatches_untilLastPartialBatch_withPerTableCutoff() {
        when(logs.deleteOlderThan(any(), anyInt())).thenReturn(1000, 1000, 120);
        when(metrics.deleteOlderThan(any(), anyInt())).thenReturn(0);
        when(runs.deleteOlderThan(any(), anyInt())).thenReturn(7);

        job.cleanup();

        ArgumentCaptor<OffsetDateTime> logCut = ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(logs, times(3)).deleteOlderThan(logCut.capture(), eq(1000));
        verify(metrics, times(1)).deleteOlderThan(any(), eq(1000));
        ArgumentCaptor<OffsetDateTime> runCut = ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(runs, times(1)).deleteOlderThan(runCut.capture(), eq(1000));
        OffsetDateTime now = OffsetDateTime.now();
        assertThat(Duration.between(logCut.getValue(), now).toDays()).isEqualTo(30);
        assertThat(Duration.between(runCut.getValue(), now).toDays()).isEqualTo(180);
    }

    @Test
    void zeroDays_skipsThatTable_andDisabledSkipsAll() {
        props.getTelemetry().setMetricRetentionDays(0);
        job.cleanup();
        verify(metrics, never()).deleteOlderThan(any(), anyInt());
        verify(logs).deleteOlderThan(any(), anyInt());

        props.getTelemetry().setRetentionEnabled(false);
        clearInvocations(logs, runs);
        job.cleanup();
        verifyNoInteractions(logs, runs);
    }

    @Test
    void stopsAtBatchLimit_andSwallowsFailures() {
        props.getTelemetry().setMaxBatchesPerRun(3);
        when(logs.deleteOlderThan(any(), anyInt())).thenReturn(1000);
        when(metrics.deleteOlderThan(any(), anyInt())).thenThrow(new IllegalStateException("db down"));

        job.cleanup();

        verify(logs, times(3)).deleteOlderThan(any(), anyInt());
        verify(runs).deleteOlderThan(any(), anyInt());   // 一张表失败不影响其他表
    }
}
