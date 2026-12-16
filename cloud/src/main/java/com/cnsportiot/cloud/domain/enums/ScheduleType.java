package com.cnsportiot.cloud.domain.enums;

/** 课程排课方式 */
public enum ScheduleType {
    /** 单次课:只在 scheduled_at 那一天上一次 */
    ONCE,
    /** 周期课:在起止日期内每周同一星期、同一时间上课,法定假日停课 */
    WEEKLY
}
