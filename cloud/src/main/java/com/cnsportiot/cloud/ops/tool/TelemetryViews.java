package com.cnsportiot.cloud.ops.tool;

import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.EdgeProcessRunResponse;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.EdgeTelemetryLogResponse;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryResponses.ErrorGroup;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * 给模型看的遥测精简视图。
 *
 * <p>工具框架不截断结果,而一条日志的堆栈最长 16000 字符、命令行可达数千字符,原样返回会很快占满上下文。
 * 这里只保留诊断需要的字段,长文本截断并标注原长度。前端查看全文走 REST 接口。
 */
final class TelemetryViews {

    static final int MESSAGE_CHARS = 400;
    static final int ERROR_MESSAGE_CHARS = 300;
    static final int STACK_CHARS = 1500;
    static final int COMMAND_CHARS = 300;

    private TelemetryViews() {
    }

    record LogView(
            UUID id,
            OffsetDateTime occurredAt,
            String edgeId,
            String level,
            String source,
            String processType,
            String processName,
            UUID runId,
            String sessionId,
            String cameraId,
            String message,
            String errorClass,
            String errorMessage,
            String stackTrace) {}

    record RunView(
            UUID runId,
            String edgeId,
            String processType,
            String processName,
            String status,
            Integer exitCode,
            OffsetDateTime startedAt,
            OffsetDateTime finishedAt,
            Long durationMs,
            Integer restartCount,
            String command) {}

    record ErrorView(
            String edgeId,
            String processType,
            String errorClass,
            long count,
            OffsetDateTime firstAt,
            OffsetDateTime lastAt,
            UUID sampleLogId,
            String sampleMessage) {}

    static LogView log(EdgeTelemetryLogResponse l, boolean withStack) {
        return new LogView(l.id(), l.occurredAt(), l.edgeId(), l.level(), l.source(), l.processType(),
                l.processName(), l.runId(), l.sessionId(), l.cameraId(),
                cut(l.message(), MESSAGE_CHARS), l.errorClass(), cut(l.errorMessage(), ERROR_MESSAGE_CHARS),
                withStack ? cut(l.stackTrace(), STACK_CHARS) : null);
    }

    static RunView run(EdgeProcessRunResponse r) {
        return new RunView(r.runId(), r.edgeId(), r.processType(), r.processName(), r.status(), r.exitCode(),
                r.startedAt(), r.finishedAt(), r.durationMs(), r.restartCount(), cut(r.command(), COMMAND_CHARS));
    }

    static ErrorView error(ErrorGroup g) {
        return new ErrorView(g.edgeId(), g.processType(), g.errorClass(), g.count(), g.firstAt(), g.lastAt(),
                g.sampleLogId(), cut(g.sampleMessage(), 200));
    }

    static String cut(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "…(共 " + s.length() + " 字符,已截断)";
    }

    static double round(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
