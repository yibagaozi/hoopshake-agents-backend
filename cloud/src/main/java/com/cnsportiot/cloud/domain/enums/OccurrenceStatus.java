package com.cnsportiot.cloud.domain.enums;

/** 课次状态 */
public enum OccurrenceStatus {
    /** 待上课 */
    SCHEDULED,
    /** 进行中:至少有一段录制尚未结束 */
    ONGOING,
    /** 已结束:有录制且全部结束 */
    FINISHED,
    /** 已取消:放假或教师取消,原因见 cancel_reason */
    CANCELLED
}
