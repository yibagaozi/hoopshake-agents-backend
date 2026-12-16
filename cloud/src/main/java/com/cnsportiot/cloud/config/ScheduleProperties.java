package com.cnsportiot.cloud.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.ZoneId;

/**
 * 排课相关配置。
 *
 * <p>课次日期、上课时间都按学校所在时区解释。边缘端推导课次 id 时用的"当天日期"
 * 必须与这里一致,否则同一节课在两端会算出不同的课次 id。
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "hoopshake.schedule")
public class ScheduleProperties {

    /** 学校所在时区。边缘端 hoopshake.edge.live.zone 必须配成同一个值 */
    private String zone = "Asia/Shanghai";

    /** 单次课未填时长时的默认时长(分钟) */
    private int defaultDurationMinutes = 90;

    public ZoneId zoneId() {
        return ZoneId.of(zone);
    }
}
