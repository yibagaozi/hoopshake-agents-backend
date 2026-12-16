package com.cnsportiot.cloud.domain.enums;

/** 学情记忆的来源,可信度依次降低 */
public enum MemorySource {
    /** 教师录入 */
    TEACHER(1.0),
    /** 系统按客观测量归纳 */
    SYSTEM(0.9),
    /** 学生自述 */
    STUDENT(0.7);

    private final double weight;

    MemorySource(double weight) {
        this.weight = weight;
    }

    /** 召回打分时的来源权重 */
    public double weight() {
        return weight;
    }
}
