package com.cnsportiot.cloud.ops.service.impl;

import com.cnsportiot.cloud.ops.dto.EdgeTelemetryRequest.LogItem;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryRequest.MetricItem;
import com.cnsportiot.cloud.ops.dto.EdgeTelemetryRequest.RunItem;

import java.util.Locale;
import java.util.function.Consumer;

/**
 * 遥测条目的逐条检查。
 *
 * <p>缺少无法补齐的字段(事件 id、发生时间、指标名、指标值、运行 id、开始时间)的条目丢弃,
 * 原因交给 {@code onReject};其余字段超长时截断到列宽,级别等枚举类字段规范化。
 * 这样一条坏数据只影响它自己,不会让整批上报失败。
 */
final class TelemetrySanitizer {

    static final int MESSAGE_MAX = 8192;
    static final int ERROR_MESSAGE_MAX = 4096;
    static final int STACK_MAX = 16384;
    static final int COMMAND_MAX = 4096;
    static final int WORK_DIR_MAX = 1024;

    private TelemetrySanitizer() {
    }

    static LogItem log(LogItem i, Consumer<String> onReject) {
        if (i == null) {
            onReject.accept("log: 空条目");
            return null;
        }
        if (blank(i.eventId()) || i.eventId().length() > 64) {
            onReject.accept("log: eventId 缺失或超过 64 字符");
            return null;
        }
        if (i.occurredAt() == null) {
            onReject.accept("log " + i.eventId() + ": 缺少 occurredAt");
            return null;
        }
        return new LogItem(i.eventId(), i.occurredAt(), level(i.level()),
                blank(i.source()) ? "UNKNOWN" : cut(i.source().trim().toUpperCase(Locale.ROOT), 16),
                cut(i.logger(), 255), cut(i.message(), MESSAGE_MAX),
                cut(i.errorClass(), 255), cut(i.errorMessage(), ERROR_MESSAGE_MAX), cut(i.stackTrace(), STACK_MAX),
                cut(i.processType(), 32), cut(i.processName(), 64), i.runId(), i.pid(),
                cut(i.sessionId(), 64), i.lessonId(), cut(i.cameraId(), 32), cut(i.operation(), 64), i.attrs());
    }

    static MetricItem metric(MetricItem i, Consumer<String> onReject) {
        if (i == null) {
            onReject.accept("metric: 空条目");
            return null;
        }
        if (blank(i.eventId()) || i.eventId().length() > 64) {
            onReject.accept("metric: eventId 缺失或超过 64 字符");
            return null;
        }
        if (i.occurredAt() == null || blank(i.metricName())) {
            onReject.accept("metric " + i.eventId() + ": 缺少 occurredAt 或 metricName");
            return null;
        }
        if (i.metricName().length() > 128) {
            onReject.accept("metric " + i.eventId() + ": metricName 超过 128 字符");
            return null;
        }
        if (i.value() == null || i.value().isNaN() || i.value().isInfinite()) {
            onReject.accept("metric " + i.metricName() + ": 数值缺失或不是有限数");
            return null;
        }
        return new MetricItem(i.eventId(), i.occurredAt(), i.metricName(), i.value(), cut(i.unit(), 16),
                cut(i.sessionId(), 64), i.lessonId(), cut(i.cameraId(), 32),
                cut(i.processType(), 32), cut(i.processName(), 64), i.dims());
    }

    static RunItem run(RunItem i, Consumer<String> onReject) {
        if (i == null) {
            onReject.accept("run: 空条目");
            return null;
        }
        if (i.runId() == null || i.startedAt() == null) {
            onReject.accept("run: 缺少 runId 或 startedAt");
            return null;
        }
        String type = blank(i.processType()) ? "unknown" : cut(i.processType().trim(), 32);
        String name = blank(i.processName()) ? type : cut(i.processName().trim(), 64);
        String status = blank(i.status()) ? "UNKNOWN" : cut(i.status().trim().toUpperCase(Locale.ROOT), 24);
        return new RunItem(i.runId(), type, name, cut(i.command(), COMMAND_MAX), cut(i.workDir(), WORK_DIR_MAX),
                i.startedAt(), i.finishedAt(), i.durationMs(), i.pid(), i.exitCode(), status,
                i.timeoutMs(), i.restartCount(), i.attrs());
    }

    /** 级别统一成 ERROR / WARN / INFO / DEBUG / TRACE;Python 的 WARNING、CRITICAL 等一并归入 */
    static String level(String raw) {
        if (blank(raw)) {
            return "INFO";
        }
        String v = raw.trim().toUpperCase(Locale.ROOT);
        return switch (v) {
            case "WARNING" -> "WARN";
            case "CRITICAL", "FATAL", "SEVERE", "ERR" -> "ERROR";
            case "FINE", "FINER" -> "DEBUG";
            case "FINEST" -> "TRACE";
            default -> cut(v, 8);
        };
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
