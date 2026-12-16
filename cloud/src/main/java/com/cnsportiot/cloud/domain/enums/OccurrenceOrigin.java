package com.cnsportiot.cloud.domain.enums;

/** 课次的来源,决定重新同步时能否被自动改动 */
public enum OccurrenceOrigin {
    /** 单次课的那一次 */
    SINGLE,
    /** 由周期规则生成;规则或节假日变化时会被自动调整 */
    RULE,
    /** 教师添加的补课,或由放假取消恢复而来;不会被自动删除或取消 */
    MAKEUP,
    /** 未排课的日期上收到录制时补建的临时课次;不会被自动删除 */
    AD_HOC
}
