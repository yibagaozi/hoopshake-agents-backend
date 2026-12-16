package com.cnsportiot.cloud.ops.controller;

import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.MetricSeriesResponse;
import com.cnsportiot.cloud.ops.service.EdgeTelemetryService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.OffsetDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 遥测运维接口的参数绑定:带时区偏移的时间参数、可选参数 */
class EdgeTelemetryOpsControllerTest {

    private final EdgeTelemetryService service = mock(EdgeTelemetryService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new EdgeTelemetryOpsController(service)).build();

    @Test
    void series_parsesIsoOffsetDateTimes() throws Exception {
        when(service.metricSeries(any(), any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(new MetricSeriesResponse("cpu", null, null, null, 60, List.of()));

        mvc.perform(get("/api/ops/edge/telemetry/metrics/series")
                        .param("edgeId", "edge-01")
                        .param("metricName", "process.cpu.ratio")
                        .param("from", "2026-12-02T08:00:00+08:00")
                        .param("to", "2026-12-02T10:00:00+08:00"))
                .andExpect(status().isOk());

        verify(service).metricSeries(eq("edge-01"), eq("process.cpu.ratio"), isNull(), isNull(),
                eq(OffsetDateTime.parse("2026-12-02T08:00:00+08:00")),
                eq(OffsetDateTime.parse("2026-12-02T10:00:00+08:00")), eq(0));
    }

    @Test
    void logs_acceptsUtcTimes() throws Exception {
        mvc.perform(get("/api/ops/edge/telemetry/logs").param("from", "2026-12-02T00:00:00Z"))
                .andExpect(status().isOk());
        verify(service).logs(isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(),
                isNull(), isNull(), eq(OffsetDateTime.parse("2026-12-02T00:00:00Z")), isNull(), eq(0), eq(20));
    }
}
