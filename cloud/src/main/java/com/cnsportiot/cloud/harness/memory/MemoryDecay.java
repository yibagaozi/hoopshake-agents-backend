package com.cnsportiot.cloud.harness.memory;

import com.cnsportiot.cloud.domain.entity.StudentMemory;
import com.cnsportiot.cloud.domain.enums.MemoryKind;
import com.cnsportiot.cloud.domain.enums.MemorySource;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;

/**
 * 学情记忆的召回打分。纯函数,便于单测。
 *
 * <pre>score = importance × 0.5^(距上次确认的天数 / 类别半衰期) × 来源权重</pre>
 *
 * <p>以"上次确认"而不是"创建时间"为起点:一条弱点记忆在后续测量里又被印证,
 * 系统会刷新确认时间,它就不会因为创建得早而被遗忘。时间倒挂(确认时间晚于现在)按零天处理。
 */
public final class MemoryDecay {

    /** 未填重要度时的默认值 */
    public static final double DEFAULT_IMPORTANCE = 0.5;

    private MemoryDecay() {}

    public static double score(StudentMemory m, OffsetDateTime now) {
        return score(m.getKind(), m.getSource(), m.getImportance(), m.getLastConfirmedAt(), now);
    }

    public static double score(MemoryKind kind, MemorySource source, BigDecimal importance,
                               OffsetDateTime lastConfirmedAt, OffsetDateTime now) {
        double base = importance == null ? DEFAULT_IMPORTANCE : clamp(importance.doubleValue());
        double ageDays = lastConfirmedAt == null || now == null ? 0.0
                : Math.max(0.0, Duration.between(lastConfirmedAt, now).toMinutes() / 1440.0);
        int halfLife = kind == null ? MemoryKind.NOTE.halfLifeDays() : kind.halfLifeDays();
        double decay = Math.pow(0.5, ageDays / halfLife);
        double weight = source == null ? MemorySource.STUDENT.weight() : source.weight();
        return base * decay * weight;
    }

    static double clamp(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }
}
