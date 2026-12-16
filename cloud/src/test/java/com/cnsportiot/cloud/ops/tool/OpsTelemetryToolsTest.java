package com.cnsportiot.cloud.ops.tool;

import com.cnsportiot.cloud.harness.llm.Tier;
import com.cnsportiot.cloud.harness.tool.ScopeKind;
import com.cnsportiot.cloud.harness.tool.ToolContext;
import com.cnsportiot.cloud.harness.usage.TokenUsageService;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.*;
import com.cnsportiot.cloud.ops.service.EdgeTelemetryService;
import com.cnsportiot.contracts.common.PageResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 运维遥测工具:委托参数、体量控制、空数据提示、状态别名 */
class OpsTelemetryToolsTest {

    private EdgeTelemetryService telemetry;
    private final OffsetDateTime now = OffsetDateTime.now();

    private ToolContext ctx() {
        return ToolContext.ops(UUID.randomUUID(), UUID.randomUUID(), Tier.STANDARD);
    }

    @BeforeEach
    void setup() {
        telemetry = mock(EdgeTelemetryService.class);
    }

    private EdgeTelemetryLogResponse log(String message, String stack) {
        return new EdgeTelemetryLogResponse(UUID.randomUUID(), "e1", "edge-01", now, "ERROR", "PYTHON", null,
                message, "ValueError", "bad", stack, "cv", "cv", UUID.randomUUID(), 1L, "s1", null, null, null,
                Map.of(), now, now);
    }

    private EdgeProcessRunResponse run(String status) {
        return new EdgeProcessRunResponse(UUID.randomUUID(), UUID.randomUUID(), "edge-01", "cv", "cv",
                "python " + "x".repeat(1000), null, now, null, null, 1L, null, status, null, 2, Map.of(), now, now);
    }

    @Test
    void allTools_areOpsScopedAndReadOnly() {
        var tools = List.of(new GetEdgeTelemetrySummaryTool(telemetry), new SearchEdgeLogsTool(telemetry),
                new GetEdgeMetricsTool(telemetry), new GetEdgeProcessRunsTool(telemetry),
                new GetTokenUsageTool(mock(TokenUsageService.class)));
        for (var t : tools) {
            assertThat(t.scope()).isEqualTo(ScopeKind.OPS);
            assertThat(t.spec().readOnly()).isTrue();
            assertThat(t.spec().description()).isNotBlank();
        }
        assertThat(tools.stream().map(t -> t.spec().name()).distinct()).hasSize(5);
    }

    @Test
    void summary_clampsWindow_andExplainsEmptyData() {
        when(telemetry.summary(any(), anyInt())).thenReturn(new EdgeTelemetrySummaryResponse(
                now, now.minusHours(168), null, 0, 0, 0, 0, 0, 0, 0, 0, List.of(), List.of()));

        var out = (GetEdgeTelemetrySummaryTool.Summary) new GetEdgeTelemetrySummaryTool(telemetry)
                .execute(Map.of("windowHours", 9999), ctx());

        verify(telemetry).summary(null, 168);
        assertThat(out.note()).contains("没有任何场边遥测");
    }

    @Test
    void summary_truncatesCommandsAndErrorSamples() {
        ErrorGroup g = new ErrorGroup("edge-01", "cv", "ValueError", "sig", 12, now, now, UUID.randomUUID(),
                "m".repeat(1000));
        when(telemetry.summary("edge-01", 24)).thenReturn(new EdgeTelemetrySummaryResponse(
                now, now, "edge-01", 10, 3, 1, 6, 100, 2, 1, 1, List.of(run("FAILED")), List.of(),
                List.of(run("RUNNING")), List.of(g),
                List.of(new EdgeStat("edge-01", 10, 3, 1, now, 100, now, 2, 1)), now));

        var out = (GetEdgeTelemetrySummaryTool.Summary) new GetEdgeTelemetrySummaryTool(telemetry)
                .execute(Map.of("edgeId", "edge-01"), ctx());

        assertThat(out.note()).isNull();
        assertThat(out.topErrors().get(0).sampleMessage()).hasSizeLessThan(260).contains("已截断");
        assertThat(out.activeRuns().get(0).command()).hasSizeLessThan(360);
        assertThat(out.failedRuns()).isEqualTo(1);
    }

    @Test
    void searchLogs_capsLimit_truncatesText_andStacksOnlyFirstFive() {
        List<EdgeTelemetryLogResponse> items = java.util.stream.IntStream.range(0, 8)
                .mapToObj(i -> log("x".repeat(5000), "s".repeat(20000))).toList();
        when(telemetry.logs(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                anyInt(), anyInt())).thenReturn(new PageResponse<>(items, 0, 30, 120, 4, true));

        var out = (SearchEdgeLogsTool.Result) new SearchEdgeLogsTool(telemetry).execute(
                Map.of("limit", "500", "includeStack", "true", "level", "ERROR", "runId", "not-a-uuid"), ctx());

        verify(telemetry).logs(isNull(), eq("ERROR"), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(),
                isNull(), isNull(), notNull(), isNull(), eq(0), eq(SearchEdgeLogsTool.MAX_LIMIT));
        assertThat(out.total()).isEqualTo(120);
        assertThat(out.items()).hasSize(8);
        assertThat(out.items().get(0).message().length()).isLessThan(500);
        assertThat(out.items().stream().filter(l -> l.stackTrace() != null)).hasSize(SearchEdgeLogsTool.MAX_STACKS);
        assertThat(out.items().get(0).stackTrace().length()).isLessThan(1600);
    }

    @Test
    void metrics_withoutName_returnsLatestSnapshot() {
        when(telemetry.latestMetrics(null, 60)).thenReturn(new MetricLatestResponse(now, null, List.of(
                new MetricLatestItem("edge-01", "disk.free.ratio", Map.of(), 12.34567, "percent", now))));

        var out = (GetEdgeMetricsTool.LatestResult) new GetEdgeMetricsTool(telemetry).execute(Map.of(), ctx());

        assertThat(out.items()).singleElement().satisfies(i -> {
            assertThat(i.value()).isEqualTo(12.346);
            assertThat(i.dims()).isNull();
        });
    }

    @Test
    void metrics_withName_summarizesSeriesPerEdge() {
        when(telemetry.metricSeries(eq("edge-01"), eq("disk.free.ratio"), isNull(), isNull(), any(), any(), eq(900)))
                .thenReturn(new MetricSeriesResponse("disk.free.ratio", "percent", now.minusHours(6), now, 900,
                        List.of(new MetricSeries("edge-01", List.of(
                                new MetricSeriesPoint(now.minusHours(1), 20, 19, 21, 19, 4),
                                new MetricSeriesPoint(now, 10, 9, 11, 9, 4))))));

        var out = (GetEdgeMetricsTool.SeriesResult) new GetEdgeMetricsTool(telemetry)
                .execute(Map.of("edgeId", "edge-01", "metricName", "disk.free.ratio"), ctx());

        var s = out.byEdge().get(0);
        assertThat(s.min()).isEqualTo(9.0);
        assertThat(s.max()).isEqualTo(21.0);
        assertThat(s.avg()).isEqualTo(15.0);
        assertThat(s.last()).isEqualTo(9.0);
        assertThat(s.samples()).isEqualTo(8);
        assertThat(s.points()).hasSize(2);
    }

    @Test
    void runs_statusAliases_expandToConcreteStatuses() {
        when(telemetry.runs(any(), any(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(new PageResponse<>(List.of(run("RUNNING")), 0, 10, 1, 1, false));
        var tool = new GetEdgeProcessRunsTool(telemetry);

        var active = (GetEdgeProcessRunsTool.ListResult) tool.execute(Map.of("status", "active"), ctx());
        verify(telemetry).runs(isNull(), isNull(), isNull(), eq("STARTING,RUNNING"), isNull(), isNull(), eq(0), eq(10));
        assertThat(active.windowHours()).isNull();

        tool.execute(Map.of("status", "FAILED", "processType", "batch"), ctx());
        verify(telemetry).runs(isNull(), eq("batch"), isNull(), eq("FAILED,TIMEOUT,START_FAILED,INTERRUPTED"),
                notNull(), isNull(), eq(0), eq(10));
    }

    @Test
    void runs_detailByRunId_andNotFound() {
        UUID id = UUID.randomUUID();
        when(telemetry.run(id, GetEdgeProcessRunsTool.DETAIL_LOGS)).thenReturn(
                new EdgeProcessRunDetailResponse(run("FAILED"), 2, 1, 30, List.of(log("boom", "trace"))));
        var d = (GetEdgeProcessRunsTool.Detail) new GetEdgeProcessRunsTool(telemetry)
                .execute(Map.of("runId", id.toString()), ctx());
        assertThat(d.errorLogs()).isEqualTo(2);
        assertThat(d.recentLogs().get(0).stackTrace()).isNull();

        Object missing = new GetEdgeProcessRunsTool(telemetry).execute(Map.of("runId", UUID.randomUUID().toString()), ctx());
        assertThat(missing).isInstanceOf(GetEdgeProcessRunsTool.NotFound.class);
    }

    @Test
    void tokenUsage_clampsArguments() {
        TokenUsageService usage = mock(TokenUsageService.class);
        new GetTokenUsageTool(usage).execute(Map.of("windowDays", 365, "topN", 0), ctx());
        verify(usage).overview(90, 1);
    }

    @Test
    void views_cutMarksTruncation() {
        assertThat(TelemetryViews.cut("abc", 5)).isEqualTo("abc");
        assertThat(TelemetryViews.cut("abcdef", 3)).startsWith("abc").contains("共 6 字符");
        assertThat(TelemetryViews.cut(null, 3)).isNull();
    }
}
