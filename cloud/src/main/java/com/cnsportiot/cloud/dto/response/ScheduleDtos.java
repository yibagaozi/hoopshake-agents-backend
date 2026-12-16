package com.cnsportiot.cloud.dto.response;

import com.cnsportiot.cloud.domain.entity.AcademicTerm;
import com.cnsportiot.cloud.domain.entity.HolidayEntry;
import com.cnsportiot.cloud.domain.entity.LessonOccurrence;
import com.cnsportiot.cloud.domain.enums.CancelReason;
import com.cnsportiot.cloud.domain.enums.HolidayKind;
import com.cnsportiot.cloud.domain.enums.OccurrenceOrigin;
import com.cnsportiot.cloud.domain.enums.OccurrenceStatus;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** 学期、节假日、课次相关响应体 */
public final class ScheduleDtos {

    private ScheduleDtos() {}

    public record TermResponse(UUID termId, String name, LocalDate startDate, LocalDate endDate) {
        public static TermResponse of(AcademicTerm t) {
            return new TermResponse(t.getId(), t.getName(), t.getStartDate(), t.getEndDate());
        }
    }

    public record HolidayResponse(LocalDate day, HolidayKind kind, String name, Integer followsWeekday,
                                  String source) {
        public static HolidayResponse of(HolidayEntry h) {
            return new HolidayResponse(h.getDay(), h.getKind(), h.getName(), h.getFollowsWeekday(), h.getSource());
        }
    }

    /**
     * @param changedDays     实际发生变化的天数(新增、修改、删除)
     * @param lessonsResynced 因此重新同步的周期课数量
     */
    public record HolidayImportResponse(int changedDays, int lessonsResynced) {}

    /**
     * 一次课。
     *
     * @param date  上课日期(学校所在时区),不带时区,前端直接显示
     * @param seqNo 第几次课;已取消的为空
     * @param note  取消说明(如"国庆节")或补课说明
     */
    public record OccurrenceResponse(
            UUID occurrenceId,
            UUID lessonId,
            LocalDate date,
            OffsetDateTime startsAt,
            OffsetDateTime endsAt,
            Integer seqNo,
            OccurrenceStatus status,
            OccurrenceOrigin origin,
            CancelReason cancelReason,
            String note) {

        public static OccurrenceResponse of(LessonOccurrence o) {
            return new OccurrenceResponse(o.getId(), o.getLessonId(), o.getOccurrenceDate(), o.getStartsAt(),
                    o.getEndsAt(), o.getSeqNo(), o.getStatus(), o.getOrigin(), o.getCancelReason(),
                    o.getCancelNote());
        }
    }
}
