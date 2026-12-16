package com.cnsportiot.cloud.schedule;

import com.cnsportiot.cloud.domain.entity.AcademicTerm;
import com.cnsportiot.cloud.domain.entity.HolidayEntry;
import com.cnsportiot.cloud.domain.entity.Lesson;
import com.cnsportiot.cloud.domain.enums.HolidayKind;
import com.cnsportiot.cloud.domain.enums.LessonStatus;
import com.cnsportiot.cloud.dto.request.ScheduleRequests.HolidayImportRequest;
import com.cnsportiot.cloud.dto.request.ScheduleRequests.HolidayItem;
import com.cnsportiot.cloud.dto.request.ScheduleRequests.TermRequest;
import com.cnsportiot.cloud.dto.response.ScheduleDtos.HolidayImportResponse;
import com.cnsportiot.cloud.dto.response.ScheduleDtos.HolidayResponse;
import com.cnsportiot.cloud.repository.AcademicTermRepository;
import com.cnsportiot.cloud.repository.HolidayEntryRepository;
import com.cnsportiot.cloud.repository.LessonRepository;
import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.contracts.error.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** 管理员维护学期与节假日。节假日或学期日期变化后,受影响的周期课自动重新同步 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ScheduleAdminService {

    private final AcademicTermRepository termRepo;
    private final HolidayEntryRepository holidayRepo;
    private final LessonRepository lessonRepo;
    private final OccurrenceService occurrenceService;

    // ---------------- 学期 ----------------

    public List<AcademicTerm> listTerms() {
        return termRepo.findAllByOrderByStartDateDesc();
    }

    public AcademicTerm requireTerm(UUID termId) {
        return termRepo.findById(termId).orElseThrow(() -> BusinessException.notFound("学期不存在"));
    }

    @Transactional
    public AcademicTerm createTerm(TermRequest req) {
        validateRange(req.startDate(), req.endDate());
        String name = req.name().strip();
        if (termRepo.existsByName(name)) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "学期名称已存在: " + name);
        }
        return termRepo.save(AcademicTerm.builder().name(name)
                .startDate(req.startDate()).endDate(req.endDate()).build());
    }

    /**
     * 修改学期。起止日期与旧学期日期一致的周期课跟着调整并重新同步;
     * 教师单独改过起止日期的课程不动。
     */
    @Transactional
    public AcademicTerm updateTerm(UUID termId, TermRequest req) {
        validateRange(req.startDate(), req.endDate());
        AcademicTerm t = requireTerm(termId);
        String name = req.name().strip();
        if (!name.equals(t.getName()) && termRepo.existsByName(name)) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "学期名称已存在: " + name);
        }
        LocalDate oldStart = t.getStartDate();
        LocalDate oldEnd = t.getEndDate();
        t.setName(name);
        t.setStartDate(req.startDate());
        t.setEndDate(req.endDate());
        termRepo.save(t);

        if (oldStart.equals(req.startDate()) && oldEnd.equals(req.endDate())) {
            return t;
        }
        int n = 0;
        for (Lesson l : lessonRepo.findByTermId(termId)) {
            if (!l.isWeekly() || l.getStatus() == LessonStatus.FINISHED) {
                continue;
            }
            boolean changed = false;
            if (oldStart.equals(l.getStartDate())) {
                l.setStartDate(req.startDate());
                changed = true;
            }
            if (oldEnd.equals(l.getEndDate())) {
                l.setEndDate(req.endDate());
                changed = true;
            }
            if (changed) {
                if (l.getStartDate().isAfter(l.getEndDate())) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID,
                            "课程 " + l.getTitle() + " 的起止日期调整后无效,请先单独修改该课程");
                }
                lessonRepo.save(l);
                occurrenceService.sync(l);
                n++;
            }
        }
        log.info("学期日期已修改 termId={} {}~{} → {}~{},随之调整的课程 {} 门",
                termId, oldStart, oldEnd, req.startDate(), req.endDate(), n);
        return t;
    }

    @Transactional
    public void deleteTerm(UUID termId) {
        AcademicTerm t = requireTerm(termId);
        long refs = lessonRepo.countByTermId(termId);
        if (refs > 0) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "仍有 " + refs + " 门课程属于该学期,不能删除");
        }
        termRepo.delete(t);
    }

    // ---------------- 节假日 ----------------

    public List<HolidayResponse> listHolidays(int year) {
        return holidayRepo.findByDayBetweenOrderByDayAsc(LocalDate.of(year, 1, 1), LocalDate.of(year, 12, 31))
                .stream().map(HolidayResponse::of).toList();
    }

    /**
     * 批量导入。逐日新增或覆盖;给出 replaceYear 时,该年中库里有、本次没提供的日期被删除。
     * 只有实际变化的日期会触发重新同步。
     */
    @Transactional
    public HolidayImportResponse importHolidays(HolidayImportRequest req) {
        Map<LocalDate, HolidayItem> items = new HashMap<>();
        for (HolidayItem it : req.items()) {
            if (it.kind() == HolidayKind.HOLIDAY && it.followsWeekday() != null) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, it.day() + " 是放假日,不能指定按周几上课");
            }
            if (req.replaceYear() != null && it.day().getYear() != req.replaceYear()) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        it.day() + " 不在整年替换的年份 " + req.replaceYear() + " 内");
            }
            if (items.put(it.day(), it) != null) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "日期重复: " + it.day());
            }
        }
        String source = req.source() == null || req.source().isBlank() ? null : req.source().strip();

        Map<LocalDate, HolidayEntry> existing = new HashMap<>();
        holidayRepo.findByDayIn(items.keySet()).forEach(h -> existing.put(h.getDay(), h));
        Set<LocalDate> changed = new HashSet<>();

        for (HolidayItem it : items.values()) {
            String name = it.name().strip();
            HolidayEntry h = existing.get(it.day());
            if (h == null) {
                holidayRepo.save(HolidayEntry.builder().day(it.day()).kind(it.kind()).name(name)
                        .followsWeekday(it.followsWeekday()).source(source).build());
                changed.add(it.day());
                continue;
            }
            boolean scheduleRelevant = h.getKind() != it.kind()
                    || !Objects.equals(h.getFollowsWeekday(), it.followsWeekday())
                    || !Objects.equals(h.getName(), name);
            if (scheduleRelevant || !Objects.equals(h.getSource(), source)) {
                h.setKind(it.kind());
                h.setName(name);
                h.setFollowsWeekday(it.followsWeekday());
                h.setSource(source);
                holidayRepo.save(h);
            }
            if (scheduleRelevant) {
                changed.add(it.day());
            }
        }

        if (req.replaceYear() != null) {
            int y = req.replaceYear();
            for (HolidayEntry h : holidayRepo.findByDayBetweenOrderByDayAsc(LocalDate.of(y, 1, 1), LocalDate.of(y, 12, 31))) {
                if (!items.containsKey(h.getDay())) {
                    holidayRepo.delete(h);
                    changed.add(h.getDay());
                }
            }
        }
        holidayRepo.flush();
        int resynced = occurrenceService.resyncForDates(changed);
        log.info("节假日导入完成 条目={} 变化天数={} 重新同步课程={}", items.size(), changed.size(), resynced);
        return new HolidayImportResponse(changed.size(), resynced);
    }

    @Transactional
    public HolidayImportResponse deleteHoliday(LocalDate day) {
        HolidayEntry h = holidayRepo.findByDay(day).orElseThrow(() -> BusinessException.notFound("该日期没有节假日数据"));
        holidayRepo.delete(h);
        holidayRepo.flush();
        return new HolidayImportResponse(1, occurrenceService.resyncForDates(Set.of(day)));
    }

    private static void validateRange(LocalDate start, LocalDate end) {
        if (start == null || end == null || start.isAfter(end)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "开始日期不能晚于结束日期");
        }
        if (start.plusDays(ScheduleCalendar.MAX_SPAN_DAYS).isBefore(end)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "学期跨度过长(超过 " + ScheduleCalendar.MAX_SPAN_DAYS + " 天)");
        }
    }
}
