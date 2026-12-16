package com.cnsportiot.cloud.domain.entity;

import com.cnsportiot.cloud.domain.common.AuditableEntity;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDate;

/**
 * 学期。周期课的起止日期默认取所属学期的起止日期;
 * 修改学期日期时,仍沿用旧学期日期的周期课会跟着调整。
 */
@Entity
@Table(name = "academic_term",
        uniqueConstraints = @UniqueConstraint(name = "uk_academic_term_name", columnNames = "name"))
@Getter @Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class AcademicTerm extends AuditableEntity {

    /** 如"2026-2027 学年秋季学期" */
    @Column(nullable = false, length = 64)
    private String name;

    /** 学期第一天(含) */
    @Column(name = "start_date", nullable = false)
    private LocalDate startDate;

    /** 学期最后一天(含) */
    @Column(name = "end_date", nullable = false)
    private LocalDate endDate;

    public boolean contains(LocalDate date) {
        return date != null && !date.isBefore(startDate) && !date.isAfter(endDate);
    }
}
