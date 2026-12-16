package com.cnsportiot.cloud.domain.enums;

/** 节假日日历中一天的类型 */
public enum HolidayKind {
    /** 放假:当天的周期课取消 */
    HOLIDAY,
    /** 调休上班:按 follows_weekday 指定的星期上课;未指定时当天不加课 */
    WORKDAY
}
