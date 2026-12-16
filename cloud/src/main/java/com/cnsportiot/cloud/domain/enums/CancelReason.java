package com.cnsportiot.cloud.domain.enums;

/** 课次取消原因 */
public enum CancelReason {
    /** 法定假日停课,由同步自动标记;节假日数据撤销后会自动恢复 */
    HOLIDAY,
    /** 教师手动取消(含结课后取消剩余课次);不会被自动恢复 */
    TEACHER
}
