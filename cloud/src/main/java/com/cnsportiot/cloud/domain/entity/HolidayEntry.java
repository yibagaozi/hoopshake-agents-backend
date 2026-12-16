package com.cnsportiot.cloud.domain.entity;

import com.cnsportiot.cloud.domain.common.AuditableEntity;
import com.cnsportiot.cloud.domain.enums.HolidayKind;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDate;

/**
 * 节假日日历中的一天:放假日或调休上班日。不在表中的日期按普通工作日、周末处理。
 *
 * <p>数据按年导入(国务院办公厅每年发布次年安排),导入或更正后,
 * 受影响日期上的周期课会自动重新同步。
 */
@Entity
@Table(name = "holiday_calendar",
        uniqueConstraints = @UniqueConstraint(name = "uk_holiday_calendar_day", columnNames = "day"))
@Getter @Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class HolidayEntry extends AuditableEntity {

    @Column(nullable = false)
    private LocalDate day;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private HolidayKind kind;

    /** 如"国庆节""国庆节调休" */
    @Column(nullable = false, length = 32)
    private String name;

    /**
     * 只对调休上班日有效:当天按周几的课表上课(1=周一 … 7=周日)。
     * 为空表示当天不加课,也不影响原本这一天的课。学校另行规定课表时填写
     */
    @Column(name = "follows_weekday")
    private Integer followsWeekday;

    /** 数据来源,如"国办发明电〔2025〕7号" */
    @Column(length = 128)
    private String source;
}
