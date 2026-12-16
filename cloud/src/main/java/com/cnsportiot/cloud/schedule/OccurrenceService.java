package com.cnsportiot.cloud.schedule;

import com.cnsportiot.cloud.config.ScheduleProperties;
import com.cnsportiot.cloud.domain.entity.HolidayEntry;
import com.cnsportiot.cloud.domain.entity.Lesson;
import com.cnsportiot.cloud.domain.entity.LessonOccurrence;
import com.cnsportiot.cloud.domain.enums.CancelReason;
import com.cnsportiot.cloud.domain.enums.OccurrenceOrigin;
import com.cnsportiot.cloud.domain.enums.OccurrenceStatus;
import com.cnsportiot.cloud.repository.HolidayEntryRepository;
import com.cnsportiot.cloud.repository.LessonOccurrenceRepository;
import com.cnsportiot.cloud.repository.LessonRepository;
import com.cnsportiot.cloud.repository.TrainingSessionRepository;
import com.cnsportiot.cloud.schedule.ScheduleCalendar.Day;
import com.cnsportiot.contracts.enums.SessionStatus;
import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.contracts.error.ErrorCode;
import com.cnsportiot.contracts.id.OccurrenceIds;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 课次的生成、重新同步与状态流转。
 *
 * <p>同步只改动今天及以后、且由规则生成的课次。具体规则:
 * <ul>
 *   <li>今天之前的课次一律不动。已经发生的就是历史。</li>
 *   <li>已有录制的课次一律不删不取消。实际发生优先于计划。</li>
 *   <li>教师手动取消的课次不会被自动恢复;教师添加的补课、边缘端补建的临时课次不会被自动删除。</li>
 *   <li>规则生成的课次:应上课而不存在的补建;因放假取消、而放假数据撤销后又应上课的自动恢复;
 *       规则变了不再应上课、且没有录制的删除;本该上课但碰上放假的标记为放假取消并保留,
 *       让师生在日历上看到"国庆节停课"。</li>
 * </ul>
 *
 * <p>这些规则让以下几种变更都能安全地反复执行:修改课程的上课星期或时间、修改起止日期、
 * 导入新一年的节假日、更正已导入的节假日。
 */
@Slf4j
@Service
public class OccurrenceService {

    private final LessonOccurrenceRepository occurrenceRepo;
    private final HolidayEntryRepository holidayRepo;
    private final TrainingSessionRepository sessionRepo;
    private final LessonRepository lessonRepo;
    private final ScheduleProperties props;
    private final Clock clock;

    @Autowired
    public OccurrenceService(LessonOccurrenceRepository occurrenceRepo, HolidayEntryRepository holidayRepo,
                             TrainingSessionRepository sessionRepo, LessonRepository lessonRepo,
                             ScheduleProperties props) {
        this(occurrenceRepo, holidayRepo, sessionRepo, lessonRepo, props, Clock.systemUTC());
    }

    /** 测试用:注入固定时钟,"今天"才可控 */
    OccurrenceService(LessonOccurrenceRepository occurrenceRepo, HolidayEntryRepository holidayRepo,
                      TrainingSessionRepository sessionRepo, LessonRepository lessonRepo,
                      ScheduleProperties props, Clock clock) {
        this.occurrenceRepo = occurrenceRepo;
        this.holidayRepo = holidayRepo;
        this.sessionRepo = sessionRepo;
        this.lessonRepo = lessonRepo;
        this.props = props;
        this.clock = clock;
    }

    /** "下次上课"只看还没上完的课次 */
    private static final List<OccurrenceStatus> UPCOMING = List.of(OccurrenceStatus.SCHEDULED, OccurrenceStatus.ONGOING);

    /** 一次同步的结果计数,写日志与接口回显用 */
    public record SyncResult(int created, int holidayCancelled, int reinstated, int removed, int updated) {
        static SyncResult empty() {
            return new SyncResult(0, 0, 0, 0, 0);
        }
    }

    public LocalDate today() {
        return LocalDate.now(clock.withZone(zone()));
    }

    public ZoneId zone() {
        return props.zoneId();
    }

    // =====================================================================
    // 同步
    // =====================================================================

    /** 按课程当前的排课设置同步课次。创建课程、修改排课、节假日变更后调用 */
    @Transactional
    public SyncResult sync(Lesson lesson) {
        SyncResult r = lesson.isWeekly() ? syncWeekly(lesson) : syncSingle(lesson);
        renumber(lesson.getId());
        refreshLessonAnchor(lesson);
        if (r.created() + r.holidayCancelled() + r.reinstated() + r.removed() + r.updated() > 0) {
            log.info("课次已同步 lessonId={} 新增={} 放假取消={} 恢复={} 删除={} 改时间={}",
                    lesson.getId(), r.created(), r.holidayCancelled(), r.reinstated(), r.removed(), r.updated());
        }
        return r;
    }

    /** 节假日数据在这些日期上发生了变化:对受影响的周期课重新同步 */
    @Transactional
    public int resyncForDates(Collection<LocalDate> changedDays) {
        if (changedDays == null || changedDays.isEmpty()) {
            return 0;
        }
        LocalDate min = changedDays.stream().min(LocalDate::compareTo).orElseThrow();
        LocalDate max = changedDays.stream().max(LocalDate::compareTo).orElseThrow();
        List<Lesson> affected = lessonRepo.findActiveWeeklyOverlapping(min, max);
        for (Lesson l : affected) {
            sync(l);
        }
        return affected.size();
    }

    private SyncResult syncSingle(Lesson lesson) {
        LocalDate today = today();
        List<LessonOccurrence> existing = occurrenceRepo.findByLessonIdOrderByOccurrenceDateAsc(lesson.getId());
        Set<UUID> withSessions = withSessions(existing);
        int created = 0, removed = 0, updated = 0;

        LocalDate target = lesson.getScheduledAt() == null ? null
                : lesson.getScheduledAt().atZoneSameInstant(zone()).toLocalDate();

        // 移走旧日期上的单次课次:改期或取消排期时发生。有录制的保留
        for (LessonOccurrence o : existing) {
            boolean movable = o.getOrigin() == OccurrenceOrigin.SINGLE || o.getOrigin() == OccurrenceOrigin.RULE;
            if (movable && !o.getOccurrenceDate().equals(target)
                    && !o.getOccurrenceDate().isBefore(today) && !withSessions.contains(o.getId())) {
                occurrenceRepo.delete(o);
                removed++;
            }
        }
        if (target == null) {
            return new SyncResult(0, 0, 0, removed, 0);
        }
        OffsetDateTime starts = lesson.getScheduledAt();
        OffsetDateTime ends = starts.plusMinutes(durationOf(lesson));
        Optional<LessonOccurrence> found = existing.stream()
                .filter(o -> o.getOccurrenceDate().equals(target)).findFirst();
        if (found.isEmpty()) {
            occurrenceRepo.save(newOccurrence(lesson.getId(), target, starts, ends, OccurrenceOrigin.SINGLE));
            created++;
        } else if (found.get().getStatus() == OccurrenceStatus.SCHEDULED
                && (!starts.isEqual(found.get().getStartsAt()) || !ends.isEqual(found.get().getEndsAt()))) {
            found.get().setStartsAt(starts);
            found.get().setEndsAt(ends);
            occurrenceRepo.save(found.get());
            updated++;
        }
        return new SyncResult(created, 0, 0, removed, updated);
    }

    private SyncResult syncWeekly(Lesson lesson) {
        if (lesson.getWeekday() == null || lesson.getStartTime() == null
                || lesson.getStartDate() == null || lesson.getEndDate() == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "周期课缺少上课星期、开始时间或起止日期");
        }
        LocalDate today = today();
        // 只对今天及以后做同步:过去没在系统里发生的课,不应凭空补出来
        LocalDate from = lesson.getStartDate().isAfter(today) ? lesson.getStartDate() : today;
        LocalDate to = lesson.getEndDate();

        ScheduleCalendar.Expansion exp = ScheduleCalendar.expandWeekly(
                from, to, DayOfWeek.of(lesson.getWeekday()), loadCalendar(from, to));

        List<LessonOccurrence> existing = occurrenceRepo.findByLessonIdOrderByOccurrenceDateAsc(lesson.getId());
        Map<LocalDate, LessonOccurrence> byDate = new HashMap<>();
        existing.forEach(o -> byDate.put(o.getOccurrenceDate(), o));
        Set<UUID> withSessions = withSessions(existing);
        int created = 0, cancelled = 0, reinstated = 0, removed = 0, updated = 0;

        Set<LocalDate> expected = new HashSet<>(exp.classDates());
        for (LocalDate d : exp.classDates()) {
            LessonOccurrence o = byDate.get(d);
            OffsetDateTime starts = startOf(d, lesson.getStartTime());
            OffsetDateTime ends = starts.plusMinutes(durationOf(lesson));
            if (o == null) {
                occurrenceRepo.save(newOccurrence(lesson.getId(), d, starts, ends, OccurrenceOrigin.RULE));
                created++;
                continue;
            }
            boolean dirty = false;
            if (o.getOrigin() == OccurrenceOrigin.SINGLE) {
                // 单次课改成周期课,原来那一次恰好落在规则日期上:并入规则,此后随规则调整时间
                o.setOrigin(OccurrenceOrigin.RULE);
                dirty = true;
            }
            if (o.isCancelled() && o.getCancelReason() == CancelReason.HOLIDAY) {
                o.reinstate();
                reinstated++;
                dirty = true;
            }
            boolean timeChanged = !starts.isEqual(o.getStartsAt()) || !ends.isEqual(o.getEndsAt());
            if (o.getOrigin() == OccurrenceOrigin.RULE && o.getStatus() == OccurrenceStatus.SCHEDULED && timeChanged) {
                o.setStartsAt(starts);
                o.setEndsAt(ends);
                updated++;
                dirty = true;
            }
            if (dirty) {
                occurrenceRepo.save(o);
            }
        }

        for (Map.Entry<LocalDate, String> e : exp.holidayCancelled().entrySet()) {
            LocalDate d = e.getKey();
            expected.add(d);
            LessonOccurrence o = byDate.get(d);
            if (o == null) {
                OffsetDateTime starts = startOf(d, lesson.getStartTime());
                LessonOccurrence c = newOccurrence(lesson.getId(), d, starts,
                        starts.plusMinutes(durationOf(lesson)), OccurrenceOrigin.RULE);
                c.cancel(CancelReason.HOLIDAY, e.getValue());
                occurrenceRepo.save(c);
                cancelled++;
            } else if ((o.getOrigin() == OccurrenceOrigin.RULE || o.getOrigin() == OccurrenceOrigin.SINGLE)
                    && o.getStatus() == OccurrenceStatus.SCHEDULED && !withSessions.contains(o.getId())) {
                o.setOrigin(OccurrenceOrigin.RULE);
                o.cancel(CancelReason.HOLIDAY, e.getValue());
                occurrenceRepo.save(o);
                cancelled++;
            }
        }

        // 规则不再覆盖的规则课次:无录制则删除(单次课改为周期课时,旧的单次课次也在此清理)。
        // 下界取今天而不是 from:起始日期往后挪时,今天到新起始日之间的旧课次也要清掉
        for (LessonOccurrence o : existing) {
            boolean ruleMade = o.getOrigin() == OccurrenceOrigin.RULE || o.getOrigin() == OccurrenceOrigin.SINGLE;
            if (ruleMade && !o.getOccurrenceDate().isBefore(today) && !expected.contains(o.getOccurrenceDate())
                    && !withSessions.contains(o.getId())) {
                occurrenceRepo.delete(o);
                removed++;
            }
        }
        return new SyncResult(created, cancelled, reinstated, removed, updated);
    }

    // =====================================================================
    // 录制关联(采集接口调用)
    // =====================================================================

    /**
     * 为一段录制找到它所属的课次;课次不存在时补建为临时课次。
     *
     * <p>边缘端会同时上报它推导出的课次 id 与日期。这里按课程 id 与日期重新推导一次并比对:
     * 不一致说明上报方把别的 id(最常见的是录制 id 或课程 id)填进了课次字段,直接拒绝,
     * 而不是静默地把录制挂到一个错误的课次上。
     */
    @Transactional
    public LessonOccurrence resolveForRecording(Lesson lesson, UUID claimedOccurrenceId,
                                                LocalDate claimedDate, OffsetDateTime recordedAt) {
        LocalDate date = recordingDate(claimedDate, recordedAt);
        UUID expected = verifyClaimedOccurrence(lesson.getId(), claimedOccurrenceId, date);
        return occurrenceRepo.findById(expected).orElseGet(() -> {
            OffsetDateTime starts = recordedAt != null ? recordedAt
                    : startOf(date, lesson.getStartTime() != null ? lesson.getStartTime() : LocalTime.of(8, 0));
            LessonOccurrence adHoc = occurrenceRepo.save(newOccurrence(lesson.getId(), date, starts,
                    starts.plusMinutes(durationOf(lesson)), OccurrenceOrigin.AD_HOC));
            renumber(lesson.getId());
            log.info("未排课日期上收到录制,已补建临时课次 lessonId={} date={} occurrenceId={}",
                    lesson.getId(), date, expected);
            return adHoc;
        });
    }

    /** 录制所属的上课日期:优先用上报的日期,其次把录制开始时间换算到学校时区 */
    public LocalDate recordingDate(LocalDate claimedDate, OffsetDateTime recordedAt) {
        return claimedDate != null ? claimedDate
                : recordedAt != null ? recordedAt.atZoneSameInstant(zone()).toLocalDate()
                : today();
    }

    /**
     * 校验上报的课次 id 确实由该课程与日期推导而来,返回应有的课次 id。
     * 不开事务:调用方可以先做这一步校验,失败时不会把调用方的事务标记为只能回滚。
     */
    public UUID verifyClaimedOccurrence(UUID lessonId, UUID claimedOccurrenceId, LocalDate date) {
        UUID expected = OccurrenceIds.of(lessonId, date);
        if (claimedOccurrenceId != null && !claimedOccurrenceId.equals(expected)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "课次 id 与课程、日期不匹配:按课程 " + lessonId + " 与日期 " + date
                            + " 推导应为 " + expected + ",上报的是 " + claimedOccurrenceId
                            + "。请检查是否把录制 id 或课程 id 当作课次 id 上报");
        }
        return expected;
    }

    /**
     * 录制状态推动课次状态:开始录制即进行中;所有录制都结束才算已结束。
     * 取消的课次收到录制,说明这节课实际上上了,恢复为进行中。
     */
    @Transactional
    public void onRecordingStatus(UUID occurrenceId, SessionStatus status) {
        if (occurrenceId == null || status == null) {
            return;
        }
        occurrenceRepo.findById(occurrenceId).ifPresent(o -> {
            boolean wasCancelled = o.isCancelled();
            if (status == SessionStatus.CREATED) {
                if (wasCancelled) {
                    log.info("已取消的课次收到录制,按实际发生恢复 occurrenceId={} 原因={}",
                            occurrenceId, o.getCancelReason());
                    o.reinstate();
                }
                o.setStatus(OccurrenceStatus.ONGOING);
            } else if (!sessionRepo.existsByOccurrenceIdAndStatus(occurrenceId, SessionStatus.CREATED)) {
                if (wasCancelled) {
                    o.reinstate();
                }
                o.setStatus(OccurrenceStatus.FINISHED);
            }
            occurrenceRepo.save(o);
            if (wasCancelled) {
                renumber(o.getLessonId());
            }
        });
    }

    // =====================================================================
    // 教师操作
    // =====================================================================

    public List<LessonOccurrence> list(UUID lessonId) {
        return occurrenceRepo.findByLessonIdOrderByOccurrenceDateAsc(lessonId);
    }

    public Optional<LessonOccurrence> onDate(UUID lessonId, LocalDate date) {
        return occurrenceRepo.findByLessonIdAndOccurrenceDate(lessonId, date);
    }

    public Optional<LessonOccurrence> next(UUID lessonId) {
        return occurrenceRepo.findFirstByLessonIdAndOccurrenceDateGreaterThanEqualAndStatusInOrderByOccurrenceDateAsc(
                lessonId, today(), UPCOMING);
    }

    public Map<UUID, LessonOccurrence> nextForLessons(Collection<UUID> lessonIds) {
        Map<UUID, LessonOccurrence> out = new HashMap<>();
        if (lessonIds == null || lessonIds.isEmpty()) {
            return out;
        }
        occurrenceRepo.findNextForLessons(lessonIds, today(), UPCOMING)
                .forEach(o -> out.putIfAbsent(o.getLessonId(), o));
        return out;
    }

    /** 教师取消某一次课。已有录制的不能取消:那节课已经实际上过了 */
    @Transactional
    public LessonOccurrence cancel(UUID lessonId, UUID occurrenceId, String note) {
        LessonOccurrence o = requireOf(lessonId, occurrenceId);
        if (sessionRepo.existsByOccurrenceId(occurrenceId)) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "该课次已有录制,不能取消");
        }
        if (o.getOccurrenceDate().isBefore(today())) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "不能取消已经过去的课次");
        }
        o.cancel(CancelReason.TEACHER, note);
        occurrenceRepo.save(o);
        renumber(lessonId);
        return o;
    }

    /**
     * 恢复一次已取消的课。若原本是因放假取消,恢复后改记为补课:
     * 否则下一次同步会因为当天仍是放假日而再次把它取消,教师的决定就被覆盖了。
     */
    @Transactional
    public LessonOccurrence restore(UUID lessonId, UUID occurrenceId) {
        LessonOccurrence o = requireOf(lessonId, occurrenceId);
        if (!o.isCancelled()) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "该课次未被取消");
        }
        if (o.getOccurrenceDate().isBefore(today())) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "不能恢复已经过去的课次");
        }
        if (o.getCancelReason() == CancelReason.HOLIDAY) {
            o.setOrigin(OccurrenceOrigin.MAKEUP);
        }
        o.reinstate();
        occurrenceRepo.save(o);
        renumber(lessonId);
        return o;
    }

    /** 添加一次补课。同一门课同一天最多一个课次:若当天已有已取消的课次,直接恢复它 */
    @Transactional
    public LessonOccurrence addMakeup(Lesson lesson, LocalDate date, LocalTime startTime, String note) {
        if (date == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "补课日期不能为空");
        }
        if (date.isBefore(today())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "补课日期不能早于今天");
        }
        LocalTime t = startTime != null ? startTime
                : lesson.getStartTime() != null ? lesson.getStartTime()
                : lesson.getScheduledAt() != null ? lesson.getScheduledAt().atZoneSameInstant(zone()).toLocalTime()
                : LocalTime.of(8, 0);
        OffsetDateTime starts = startOf(date, t);
        OffsetDateTime ends = starts.plusMinutes(durationOf(lesson));

        Optional<LessonOccurrence> same = occurrenceRepo.findByLessonIdAndOccurrenceDate(lesson.getId(), date);
        LessonOccurrence o;
        if (same.isPresent()) {
            o = same.get();
            if (!o.isCancelled()) {
                throw new BusinessException(ErrorCode.STATE_CONFLICT, date + " 已有这门课的课次");
            }
            o.reinstate();
            o.setOrigin(OccurrenceOrigin.MAKEUP);
            o.setStartsAt(starts);
            o.setEndsAt(ends);
        } else {
            o = newOccurrence(lesson.getId(), date, starts, ends, OccurrenceOrigin.MAKEUP);
        }
        o.setCancelNote(note == null || note.isBlank() ? null : note.strip());
        occurrenceRepo.save(o);
        renumber(lesson.getId());
        return o;
    }

    /**
     * 课程结课:今天及以后还没有录制的课次全部取消。
     * 取消而不是删除,教师在日历上仍能看到这些日期原本有课、是因结课才没上。
     */
    @Transactional
    public int closeSeries(UUID lessonId) {
        LocalDate today = today();
        List<LessonOccurrence> all = occurrenceRepo.findByLessonIdOrderByOccurrenceDateAsc(lessonId);
        Set<UUID> withSessions = withSessions(all);
        int n = 0;
        for (LessonOccurrence o : all) {
            if (o.getStatus() == OccurrenceStatus.SCHEDULED && !o.getOccurrenceDate().isBefore(today)
                    && !withSessions.contains(o.getId())) {
                o.cancel(CancelReason.TEACHER, "课程已结课");
                occurrenceRepo.save(o);
                n++;
            }
        }
        if (n > 0) {
            renumber(lessonId);
            log.info("课程结课,取消此后未上的课次 lessonId={} 数量={}", lessonId, n);
        }
        return n;
    }

    // =====================================================================
    // 内部
    // =====================================================================

    private LessonOccurrence requireOf(UUID lessonId, UUID occurrenceId) {
        LessonOccurrence o = occurrenceRepo.findById(occurrenceId)
                .orElseThrow(() -> BusinessException.notFound("课次不存在"));
        if (!o.getLessonId().equals(lessonId)) {
            throw BusinessException.notFound("课次不存在");   // 不暴露别的课程的课次是否存在
        }
        return o;
    }

    private Map<LocalDate, Day> loadCalendar(LocalDate from, LocalDate to) {
        Map<LocalDate, Day> cal = new HashMap<>();
        for (HolidayEntry h : holidayRepo.findByDayBetweenOrderByDayAsc(from, to)) {
            cal.put(h.getDay(), new Day(h.getKind(), h.getName(), h.getFollowsWeekday()));
        }
        return cal;
    }

    private Set<UUID> withSessions(List<LessonOccurrence> occurrences) {
        if (occurrences.isEmpty()) {
            return Set.of();
        }
        List<UUID> ids = new ArrayList<>(occurrences.size());
        occurrences.forEach(o -> ids.add(o.getId()));
        return new HashSet<>(sessionRepo.findOccurrenceIdsWithSessions(ids));
    }

    /** 未取消的课次按日期顺序编号为第几次课 */
    private void renumber(UUID lessonId) {
        int seq = 0;
        List<LessonOccurrence> all = occurrenceRepo.findByLessonIdOrderByOccurrenceDateAsc(lessonId);
        List<LessonOccurrence> dirty = new ArrayList<>();
        for (LessonOccurrence o : all) {
            Integer want = o.isCancelled() ? null : ++seq;
            if (!java.util.Objects.equals(want, o.getSeqNo())) {
                o.setSeqNo(want);
                dirty.add(o);
            }
        }
        if (!dirty.isEmpty()) {
            occurrenceRepo.saveAll(dirty);
        }
    }

    /**
     * 周期课的 scheduled_at 冗余存第一次未取消课次的开始时间:
     * 旧前端与旧列表接口按 scheduled_at 排序、筛选,有了它不需要同步改动就能大致正确地工作。
     */
    private void refreshLessonAnchor(Lesson lesson) {
        if (!lesson.isWeekly()) {
            return;
        }
        OffsetDateTime first = occurrenceRepo.findByLessonIdOrderByOccurrenceDateAsc(lesson.getId()).stream()
                .filter(o -> !o.isCancelled())
                .map(LessonOccurrence::getStartsAt)
                .findFirst().orElse(null);
        if (first != null && (lesson.getScheduledAt() == null || !first.isEqual(lesson.getScheduledAt()))) {
            lesson.setScheduledAt(first);
            lessonRepo.save(lesson);
        }
    }

    private OffsetDateTime startOf(LocalDate date, LocalTime time) {
        return date.atTime(time).atZone(zone()).toOffsetDateTime();
    }

    private int durationOf(Lesson lesson) {
        return lesson.getDurationMinutes() != null && lesson.getDurationMinutes() > 0
                ? lesson.getDurationMinutes() : props.getDefaultDurationMinutes();
    }

    private static LessonOccurrence newOccurrence(UUID lessonId, LocalDate date, OffsetDateTime starts,
                                                  OffsetDateTime ends, OccurrenceOrigin origin) {
        return LessonOccurrence.builder()
                .id(OccurrenceIds.of(lessonId, date))
                .lessonId(lessonId)
                .occurrenceDate(date)
                .startsAt(starts)
                .endsAt(ends)
                .status(OccurrenceStatus.SCHEDULED)
                .origin(origin)
                .build();
    }
}
