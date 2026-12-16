package com.cnsportiot.cloud.ops.controller;

import com.cnsportiot.cloud.ops.dto.EdgeTelemetryAck;
import com.cnsportiot.cloud.ops.service.EdgeTelemetryService;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 遥测上报不做整批的条目校验:一条坏数据若让整批返回 400,场边会把整批放回队列反复重发。
 * 条目由服务层逐条检查;批次本身缺 edgeId 或 reportedAt 仍然拒绝。
 */
class EdgeTelemetryControllerTest {

    private final EdgeTelemetryService service = mock(EdgeTelemetryService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new EdgeTelemetryController(service)).build();

    @Test
    void itemWithMissingFields_doesNotRejectTheBatch() throws Exception {
        when(service.ingest(any())).thenReturn(new EdgeTelemetryAck("edge-01", 1, 0, 0, 0, 0, 0));
        String body = """
                {"edgeId":"edge-01","reportedAt":"2026-12-02T10:00:00+08:00",
                 "logs":[{"eventId":"a","occurredAt":"2026-12-02T10:00:00+08:00","level":"ERROR","source":"java"},
                         {"eventId":"","level":"","source":"","errorMessage":"%s"}]}
                """.formatted("e".repeat(5000));
        mvc.perform(post("/api/ingest/edge/telemetry").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        verify(service).ingest(any());
    }

    @Test
    void batchWithoutEdgeId_isStillRejected() throws Exception {
        mvc.perform(post("/api/ingest/edge/telemetry").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reportedAt\":\"2026-12-02T10:00:00+08:00\",\"logs\":[]}"))
                .andExpect(status().isBadRequest());
        verify(service, never()).ingest(any());
    }
}
