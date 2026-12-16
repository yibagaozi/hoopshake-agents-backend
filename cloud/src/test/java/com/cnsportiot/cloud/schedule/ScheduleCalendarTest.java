package com.cnsportiot.cloud.schedule;

import com.cnsportiot.cloud.domain.enums.HolidayKind;
import com.cnsportiot.cloud.schedule.ScheduleCalendar.Day;
import com.cnsportiot.cloud.schedule.ScheduleCalendar.Expansion;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 用 2026 年国庆节的真实安排:10-01 至 10-07 放假,09-20(周日)与 10-10(周六)上班 */
class ScheduleCalendarTest {

    private static LocalDate d(int m, int day) {
        return LocalDate.of(2026, m, day);
    }

    private static Map<LocalDate, Day> nationalDay(Integer sat1010Follows) {
        Map<LocalDate, Day> cal = new HashMap<>();
        for (int i = 1; i <= 7; i++) {
            cal.put(d(10, i), new Day(HolidayKind.HOLIDAY, "国庆节", null));
        }
        cal.put(d(9, 20), new Day(HolidayKind.WORKDAY, "国庆节调休", null));
        cal.put(d(10, 10), new Day(HolidayKind.WORKDAY, "国庆节调休", sat1010Follows));
        return cal;
    }

    @Test
    void plainWeeks_everyWednesday() {
        Expansion e = ScheduleCalendar.expandWeekly(d(9, 1), d(9, 30), DayOfWeek.WEDNESDAY, Map.of());
        assertThat(e.classDates()).containsExactly(d(9, 2), d(9, 9), d(9, 16), d(9, 23), d(9, 30));
        assertThat(e.holidayCancelled()).isEmpty();
    }

    @Test
    void holiday_cancelsAndKeepsName() {
        Expansion e = ScheduleCalendar.expandWeekly(d(9, 28), d(10, 14), DayOfWeek.WEDNESDAY, nationalDay(null));
        assertThat(e.classDates()).containsExactly(d(9, 30), d(10, 14));
        assertThat(e.holidayCancelled()).containsExactly(Map.entry(d(10, 7), "国庆节"));
    }

    @Test
    void holiday_onOtherWeekdays_doesNotAffect() {
        Expansion e = ScheduleCalendar.expandWeekly(d(9, 28), d(10, 14), DayOfWeek.FRIDAY, nationalDay(null));
        assertThat(e.classDates()).containsExactly(d(10, 9));
        assertThat(e.holidayCancelled()).containsOnlyKeys(d(10, 2));
    }

    @Test
    void workdayWithTimetable_addsClassOnSaturday() {
        Expansion e = ScheduleCalendar.expandWeekly(d(10, 8), d(10, 14), DayOfWeek.WEDNESDAY, nationalDay(3));
        assertThat(e.classDates()).containsExactly(d(10, 10), d(10, 14));
    }

    @Test
    void workdayWithoutTimetable_addsNothing() {
        Expansion e = ScheduleCalendar.expandWeekly(d(9, 14), d(10, 14), DayOfWeek.WEDNESDAY, nationalDay(null));
        assertThat(e.classDates()).doesNotContain(d(9, 20), d(10, 10));
    }

    @Test
    void workdayWithoutTimetable_keepsOriginalWeekendClass() {
        // 周六本来就有课:调休上班日未指定课表时,不取消这节课
        Expansion e = ScheduleCalendar.expandWeekly(d(10, 8), d(10, 14), DayOfWeek.SATURDAY, nationalDay(null));
        assertThat(e.classDates()).containsExactly(d(10, 10));
    }

    @Test
    void workdayFollowingOtherDay_replacesActualWeekday() {
        // 10-10 按周三上课,原本周六的课当天不上
        Expansion e = ScheduleCalendar.expandWeekly(d(10, 8), d(10, 14), DayOfWeek.SATURDAY, nationalDay(3));
        assertThat(e.classDates()).isEmpty();
    }

    @Test
    void emptyOrReversedRange_isEmpty() {
        assertThat(ScheduleCalendar.expandWeekly(d(10, 2), d(10, 1), DayOfWeek.MONDAY, Map.of()).classDates()).isEmpty();
        assertThat(ScheduleCalendar.expandWeekly(null, d(10, 1), DayOfWeek.MONDAY, null).classDates()).isEmpty();
    }

    @Test
    void tooLongSpan_rejected() {
        assertThatThrownBy(() -> ScheduleCalendar.expandWeekly(d(1, 1), d(1, 1).plusDays(ScheduleCalendar.MAX_SPAN_DAYS + 1),
                DayOfWeek.MONDAY, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("排课区间过长");
    }
}
