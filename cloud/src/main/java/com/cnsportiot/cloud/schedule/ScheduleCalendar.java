package com.cnsportiot.cloud.schedule;

import com.cnsportiot.cloud.domain.enums.HolidayKind;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 周期课的日期展开。纯函数,不访问数据库,便于单独测试。
 *
 * <p>规则:
 * <ul>
 *   <li>普通日期:星期与课程的上课星期相同即上课。</li>
 *   <li>放假日:原本应上课的,记为放假取消,保留日期与节日名称,供日历展示。</li>
 *   <li>调休上班日且指定了按周几上课:按指定的星期判断,例如 2026-10-10(周六)按周三上课,
 *       则周三的课当天要上。</li>
 *   <li>调休上班日但未指定按周几上课:当天不额外加课,也不取消按实际星期本该上的课。</li>
 * </ul>
 */
public final class ScheduleCalendar {

    /** 单次展开的最大跨度,约一年半。防止误填起止日期导致一次生成上千条课次 */
    public static final int MAX_SPAN_DAYS = 550;

    private ScheduleCalendar() {}

    /** 节假日日历中的一天 */
    public record Day(HolidayKind kind, String name, Integer followsWeekday) {}

    /**
     * 展开结果。
     *
     * @param classDates       应上课的日期,升序
     * @param holidayCancelled 本该上课但逢放假的日期 → 节日名称,升序
     */
    public record Expansion(List<LocalDate> classDates, Map<LocalDate, String> holidayCancelled) {}

    /**
     * 展开 [from, to](两端都含)内每周 weekday 的上课日期。
     *
     * @param calendar 区间内的节假日数据,不在其中的日期按普通日期处理
     */
    public static Expansion expandWeekly(LocalDate from, LocalDate to, DayOfWeek weekday,
                                         Map<LocalDate, Day> calendar) {
        if (from == null || to == null || weekday == null || from.isAfter(to)) {
            return new Expansion(List.of(), Map.of());
        }
        if (from.plusDays(MAX_SPAN_DAYS).isBefore(to)) {
            throw new IllegalArgumentException("排课区间过长(超过 " + MAX_SPAN_DAYS + " 天): " + from + " ~ " + to);
        }
        Map<LocalDate, Day> cal = calendar == null ? Map.of() : calendar;
        List<LocalDate> classes = new ArrayList<>();
        Map<LocalDate, String> cancelled = new LinkedHashMap<>();

        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            Day day = cal.get(d);
            if (day != null && day.kind() == HolidayKind.HOLIDAY) {
                if (d.getDayOfWeek() == weekday) {
                    cancelled.put(d, day.name());
                }
                continue;
            }
            if (effectiveWeekday(d, day) == weekday) {
                classes.add(d);
            }
        }
        return new Expansion(Collections.unmodifiableList(classes), Collections.unmodifiableMap(cancelled));
    }

    /** 当天按哪个星期的课表上课 */
    static DayOfWeek effectiveWeekday(LocalDate d, Day day) {
        if (day != null && day.kind() == HolidayKind.WORKDAY && day.followsWeekday() != null) {
            return DayOfWeek.of(day.followsWeekday());
        }
        return d.getDayOfWeek();
    }
}
