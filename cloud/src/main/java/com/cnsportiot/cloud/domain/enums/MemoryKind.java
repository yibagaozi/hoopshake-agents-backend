package com.cnsportiot.cloud.domain.enums;

/**
 * 学情记忆的类别。类别决定衰减半衰期:伤病与目标影响训练安排,需要较长时间内仍被想起;
 * 一次性的备注很快就不再相关。
 */
public enum MemoryKind {
    /** 伤病、身体不适。涉及安全,半衰期较长 */
    INJURY(60),
    /** 训练目标,如"想把罚篮练到七成" */
    GOAL(90),
    /** 偏好,如"喜欢先看示范再练" */
    PREFERENCE(180),
    /** 技术弱点,通常挂检查点,可被客观测量推翻 */
    WEAKNESS(30),
    /** 其他备注 */
    NOTE(14);

    private final int halfLifeDays;

    MemoryKind(int halfLifeDays) {
        this.halfLifeDays = halfLifeDays;
    }

    public int halfLifeDays() {
        return halfLifeDays;
    }
}
