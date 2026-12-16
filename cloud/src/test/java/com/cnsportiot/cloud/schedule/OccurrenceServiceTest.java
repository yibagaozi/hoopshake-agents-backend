package com.cnsportiot.cloud.schedule;

import com.cnsportiot.cloud.config.ScheduleProperties;
import com.cnsportiot.cloud.domain.entity.HolidayEntry;
import com.cnsportiot.cloud.domain.entity.Lesson;
import com.cnsportiot.cloud.domain.entity.LessonOccurrence;
import com.cnsportiot.cloud.domain.enums.CancelReason;
import com.cnsportiot.cloud.domain.enums.HolidayKind;
import com.cnsportiot.cloud.domain.enums.OccurrenceOrigin;
import com.cnsportiot.cloud.domain.enums.OccurrenceStatus;
import com.cnsportiot.cloud.domain.enums.ScheduleType;
import com.cnsportiot.cloud.repository.HolidayEntryRepository;
import com.cnsportiot.cloud.repository.LessonOccurrenceRepository;
import com.cnsportiot.cloud.repository.LessonRepository;
import com.cnsportiot.cloud.repository.TrainingSessionRepository;
import com.cnsportiot.contracts.enums.SessionStatus;
import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.contracts.error.ErrorCode;
import com.cnsportiot.contracts.id.OccurrenceIds;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 课次同步规则。仓储用内存实现,节假日用 2026 年国庆的真实安排:
 * 10 月 1 日至 7 日放假,10 月 10 日(周六)调休上班且未指定课表。
 * 课程为每周三 16:00,学期 2026-09-01 至 2027-01-15。
 */
class OccurrenceServiceTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final UUID LESSON_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final LocalDate SEP_30 = LocalDate.of(2026, 9, 30);
    private static final LocalDate OCT_07 = LocalDate.of(2026, 10, 7);
    private static final LocalDate OCT_14 = LocalDate.of(2026, 10, 14);

    private final Map<UUID, LessonOccurrence> store = new HashMap<>();
    private final List<HolidayEntry> holidays = new ArrayList<>();
    private final Set<UUID> recorded = new HashSet<>();
    private final Set<UUID> recordingInProgress = new HashSet<>();

    private LessonOccurrenceRepository occRepo;
    private HolidayEntryRepository holidayRepo;
    private TrainingSessionRepository sessionRepo;
    private LessonRepository lessonRepo;
    private Lesson lesson;

    @BeforeEach
    void setUp() {
        occRepo = mock(LessonOccurrenceRepository.class);
        when(occRepo.findByLessonIdOrderByOccurrenceDateAsc(any())).thenAnswer(inv -> store.values().stream()
                .filter(o -> o.getLessonId().equals(inv.getArgument(0)))
                .sorted(Comparator.comparing(LessonOccurrence::getOccurrenceDate))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new)));
        when(occRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(store.get(inv.<UUID>getArgument(0))));
        when(occRepo.findByLessonIdAndOccurrenceDate(any(), any())).thenAnswer(inv -> store.values().stream()
                .filter(o -> o.getLessonId().equals(inv.getArgument(0))
                        && o.getOccurrenceDate().equals(inv.getArgument(1)))
                .findFirst());
        when(occRepo.save(any(LessonOccurrence.class))).thenAnswer(inv -> {
            LessonOccurrence o = inv.getArgument(0);
            store.put(o.getId(), o);
            return o;
        });
        when(occRepo.saveAll(any())).thenAnswer(inv -> {
            List<LessonOccurrence> out = new ArrayList<>();
            for (LessonOccurrence o : inv.<Iterable<LessonOccurrence>>getArgument(0)) {
                store.put(o.getId(), o);
                out.add(o);
            }
            return out;
        });
        doAnswer(inv -> store.remove(inv.<LessonOccurrence>getArgument(0).getId())).when(occRepo).delete(any());

        holidayRepo = mock(HolidayEntryRepository.class);
        when(holidayRepo.findByDayBetweenOrderByDayAsc(any(), any())).thenAnswer(inv -> holidays.stream()
                .filter(h -> !h.getDay().isBefore(inv.getArgument(0)) && !h.getDay().isAfter(inv.getArgument(1)))
                .toList());

        sessionRepo = mock(TrainingSessionRepository.class);
        when(sessionRepo.findOccurrenceIdsWithSessions(any())).thenAnswer(inv ->
                inv.<Collection<UUID>>getArgument(0).stream().filter(recorded::contains).toList());
        when(sessionRepo.existsByOccurrenceId(any())).thenAnswer(inv -> recorded.contains(inv.<UUID>getArgument(0)));
        when(sessionRepo.existsByOccurrenceIdAndStatus(any(), any())).thenAnswer(inv ->
                recordingInProgress.contains(inv.<UUID>getArgument(0)));

        lessonRepo = mock(LessonRepository.class);
        when(lessonRepo.save(any(Lesson.class))).thenAnswer(inv -> inv.getArgument(0));

        for (int d = 1; d <= 7; d++) {
            holidays.add(holiday(LocalDate.of(2026, 10, d), HolidayKind.HOLIDAY, "国庆节"));
        }
        holidays.add(holiday(LocalDate.of(2026, 10, 10), HolidayKind.WORKDAY, "国庆节调休"));

        lesson = Lesson.builder().teacherId(UUID.randomUUID()).title("周三篮球")
                .scheduleType(ScheduleType.WEEKLY).weekday(3).startTime(LocalTime.of(16, 0))
                .startDate(LocalDate.of(2026, 9, 1)).endDate(LocalDate.of(2027, 1, 15))
                .durationMinutes(90).build();
        ReflectionTestUtils.setField(lesson, "id", LESSON_ID);
    }

    private OccurrenceService serviceOn(LocalDate today) {
        Clock clock = Clock.fixed(today.atTime(10, 0).atZone(ZONE).toInstant(), ZONE);
        return new OccurrenceService(occRepo, holidayRepo, sessionRepo, lessonRepo, new ScheduleProperties(), clock);
    }

    private static HolidayEntry holiday(LocalDate day, HolidayKind kind, String name) {
        return HolidayEntry.builder().day(day).kind(kind).name(name).build();
    }

    private LessonOccurrence on(LocalDate d) {
        return store.get(OccurrenceIds.of(LESSON_ID, d));
    }

    // ---- 生成 ----

    @Test
    void weeklySync_generatesFromTodayOnward_andMarksHolidayWeeks() {
        OccurrenceService svc = serviceOn(LocalDate.of(2026, 9, 28));

        svc.sync(lesson);

        // 学期从 9 月 1 日开始,但今天之前的不补:那几周没在系统里上过课
        assertThat(store.values()).noneMatch(o -> o.getOccurrenceDate().isBefore(LocalDate.of(2026, 9, 28)));
        assertThat(on(SEP_30).getStatus()).isEqualTo(OccurrenceStatus.SCHEDULED);
        assertThat(on(SEP_30).getSeqNo()).isEqualTo(1);
        assertThat(on(SEP_30).getStartsAt()).isEqualTo(OffsetDateTime.parse("2026-09-30T16:00+08:00"));
        assertThat(on(SEP_30).getEndsAt()).isEqualTo(OffsetDateTime.parse("2026-09-30T17:30+08:00"));
        // 国庆当周:保留课次,标为放假取消,不占"第几次课"的序号
        assertThat(on(OCT_07).getStatus()).isEqualTo(OccurrenceStatus.CANCELLED);
        assertThat(on(OCT_07).getCancelReason()).isEqualTo(CancelReason.HOLIDAY);
        assertThat(on(OCT_07).getCancelNote()).isEqualTo("国庆节");
        assertThat(on(OCT_07).getSeqNo()).isNull();
        assertThat(on(OCT_14).getSeqNo()).isEqualTo(2);
        // 最后一次是 2027-01-13(周三),学期结束日 01-15 是周五
        assertThat(on(LocalDate.of(2027, 1, 13))).isNotNull();
        assertThat(store.values()).allMatch(o -> o.getOccurrenceDate().getDayOfWeek().getValue() == 3);
        // 周期课的 scheduledAt 冗余存第一次课
        assertThat(lesson.getScheduledAt()).isEqualTo(OffsetDateTime.parse("2026-09-30T16:00+08:00"));
    }

    @Test
    void sync_isIdempotent() {
        OccurrenceService svc = serviceOn(LocalDate.of(2026, 9, 28));
        svc.sync(lesson);
        int size = store.size();

        OccurrenceService.SyncResult second = svc.sync(lesson);

        assertThat(store).hasSize(size);
        assertThat(second).isEqualTo(new OccurrenceService.SyncResult(0, 0, 0, 0, 0));
    }

    // ---- 节假日变更 ----

    @Test
    void holidayRetracted_reinstatesCancelledWeekAndRenumbers() {
        OccurrenceService svc = serviceOn(LocalDate.of(2026, 9, 28));
        svc.sync(lesson);

        holidays.removeIf(h -> h.getDay().equals(OCT_07));
        svc.sync(lesson);

        assertThat(on(OCT_07).getStatus()).isEqualTo(OccurrenceStatus.SCHEDULED);
        assertThat(on(OCT_07).getSeqNo()).isEqualTo(2);
        assertThat(on(OCT_14).getSeqNo()).isEqualTo(3);
    }

    @Test
    void workdayWithTimetable_addsClassOnThatDay() {
        // 学校规定 10 月 10 日(周六)按周三课表上课
        holidays.removeIf(h -> h.getDay().equals(LocalDate.of(2026, 10, 10)));
        holidays.add(HolidayEntry.builder().day(LocalDate.of(2026, 10, 10)).kind(HolidayKind.WORKDAY)
                .name("国庆节调休").followsWeekday(3).build());

        serviceOn(LocalDate.of(2026, 9, 28)).sync(lesson);

        LessonOccurrence sat = on(LocalDate.of(2026, 10, 10));
        assertThat(sat).isNotNull();
        assertThat(sat.getStatus()).isEqualTo(OccurrenceStatus.SCHEDULED);
        assertThat(sat.getStartsAt()).isEqualTo(OffsetDateTime.parse("2026-10-10T16:00+08:00"));
    }

    // ---- 人工决定不被同步覆盖 ----

    @Test
    void teacherCancellation_isNotUndoneByResync() {
        OccurrenceService svc = serviceOn(LocalDate.of(2026, 9, 28));
        svc.sync(lesson);
        svc.cancel(LESSON_ID, OccurrenceIds.of(LESSON_ID, OCT_14), "场地维修");

        svc.sync(lesson);

        assertThat(on(OCT_14).getStatus()).isEqualTo(OccurrenceStatus.CANCELLED);
        assertThat(on(OCT_14).getCancelReason()).isEqualTo(CancelReason.TEACHER);
        assertThat(on(OCT_14).getCancelNote()).isEqualTo("场地维修");
    }

    @Test
    void restoringHolidayCancellation_becomesMakeup_andSurvivesResync() {
        OccurrenceService svc = serviceOn(LocalDate.of(2026, 9, 28));
        svc.sync(lesson);

        svc.restore(LESSON_ID, OccurrenceIds.of(LESSON_ID, OCT_07));
        svc.sync(lesson);

        assertThat(on(OCT_07).getStatus()).isEqualTo(OccurrenceStatus.SCHEDULED);
        assertThat(on(OCT_07).getOrigin()).isEqualTo(OccurrenceOrigin.MAKEUP);
    }

    @Test
    void makeupOnFreeDay_isKeptWhenRuleChanges() {
        OccurrenceService svc = serviceOn(LocalDate.of(2026, 9, 28));
        svc.sync(lesson);
        LocalDate sat = LocalDate.of(2026, 10, 17);
        svc.addMakeup(lesson, sat, LocalTime.of(9, 0), "补国庆的课");

        lesson.setWeekday(4);
        svc.sync(lesson);

        assertThat(on(sat).getOrigin()).isEqualTo(OccurrenceOrigin.MAKEUP);
        assertThat(on(sat).getStartsAt()).isEqualTo(OffsetDateTime.parse("2026-10-17T09:00+08:00"));
    }

    // ---- 实际发生优先 ----

    @Test
    void ruleChange_keepsRecordedOccurrence_andMovesTheRest() {
        OccurrenceService svc = serviceOn(SEP_30);
        svc.sync(lesson);
        recorded.add(OccurrenceIds.of(LESSON_ID, SEP_30));   // 今天这节已经录了

        lesson.setWeekday(4);                                 // 从下周起改到周四
        svc.sync(lesson);

        assertThat(on(SEP_30)).isNotNull();
        assertThat(on(OCT_14)).isNull();
        assertThat(on(LocalDate.of(2026, 10, 15)).getStatus()).isEqualTo(OccurrenceStatus.SCHEDULED);
        assertThat(on(LocalDate.of(2026, 10, 1)).getCancelReason()).isEqualTo(CancelReason.HOLIDAY);
    }

    @Test
    void movingStartDateLater_removesOccurrencesBeforeNewStart() {
        OccurrenceService svc = serviceOn(LocalDate.of(2026, 9, 28));
        svc.sync(lesson);

        lesson.setStartDate(LocalDate.of(2026, 10, 20));
        svc.sync(lesson);

        assertThat(on(SEP_30)).isNull();
        assertThat(on(OCT_14)).isNull();
        assertThat(on(LocalDate.of(2026, 10, 21)).getSeqNo()).isEqualTo(1);
    }

    @Test
    void cancellingRecordedOccurrence_isRejected() {
        OccurrenceService svc = serviceOn(SEP_30);
        svc.sync(lesson);
        recorded.add(OccurrenceIds.of(LESSON_ID, SEP_30));

        assertThatThrownBy(() -> svc.cancel(LESSON_ID, OccurrenceIds.of(LESSON_ID, SEP_30), null))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.errorCode()).isEqualTo(ErrorCode.STATE_CONFLICT));
    }

    @Test
    void recordingOnCancelledDay_reinstatesOccurrence() {
        OccurrenceService svc = serviceOn(LocalDate.of(2026, 9, 28));
        svc.sync(lesson);
        UUID oct7 = OccurrenceIds.of(LESSON_ID, OCT_07);

        svc.onRecordingStatus(oct7, SessionStatus.CREATED);

        assertThat(on(OCT_07).getStatus()).isEqualTo(OccurrenceStatus.ONGOING);
        assertThat(on(OCT_07).getCancelReason()).isNull();
        assertThat(on(OCT_07).getSeqNo()).isEqualTo(2);
    }

    @Test
    void occurrenceFinishesOnlyWhenNoRecordingIsStillOpen() {
        OccurrenceService svc = serviceOn(SEP_30);
        svc.sync(lesson);
        UUID id = OccurrenceIds.of(LESSON_ID, SEP_30);
        svc.onRecordingStatus(id, SessionStatus.CREATED);

        recordingInProgress.add(id);                          // 中途重启采集,第二段还在录
        svc.onRecordingStatus(id, SessionStatus.RECORDED);
        assertThat(on(SEP_30).getStatus()).isEqualTo(OccurrenceStatus.ONGOING);

        recordingInProgress.remove(id);
        svc.onRecordingStatus(id, SessionStatus.RECORDED);
        assertThat(on(SEP_30).getStatus()).isEqualTo(OccurrenceStatus.FINISHED);
    }

    // ---- 录制关联 ----

    @Test
    void resolveForRecording_rejectsForeignId() {
        OccurrenceService svc = serviceOn(SEP_30);
        svc.sync(lesson);
        UUID recordingId = UUID.randomUUID();

        assertThatThrownBy(() -> svc.resolveForRecording(lesson, recordingId, SEP_30, null))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.PARAM_INVALID);
                    assertThat(ex.getMessage()).contains("录制 id 或课程 id");
                });
        assertThatThrownBy(() -> svc.resolveForRecording(lesson, LESSON_ID, SEP_30, null))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void resolveForRecording_derivesDateFromRecordingTimeInSchoolZone() {
        OccurrenceService svc = serviceOn(SEP_30);
        svc.sync(lesson);

        // UTC 9 月 30 日 08:00 即北京时间 16:00
        LessonOccurrence o = svc.resolveForRecording(lesson, null, null,
                OffsetDateTime.parse("2026-09-30T08:00:00Z"));

        assertThat(o.getId()).isEqualTo(OccurrenceIds.of(LESSON_ID, SEP_30));
        assertThat(o.getOrigin()).isEqualTo(OccurrenceOrigin.RULE);
    }

    @Test
    void resolveForRecording_onUnscheduledDay_createsAdHocOccurrence() {
        OccurrenceService svc = serviceOn(LocalDate.of(2026, 10, 2));
        svc.sync(lesson);
        LocalDate fri = LocalDate.of(2026, 10, 9);

        LessonOccurrence o = svc.resolveForRecording(lesson, OccurrenceIds.of(LESSON_ID, fri), fri,
                OffsetDateTime.parse("2026-10-09T15:00+08:00"));

        assertThat(o.getOrigin()).isEqualTo(OccurrenceOrigin.AD_HOC);
        assertThat(store).containsKey(OccurrenceIds.of(LESSON_ID, fri));
        assertThat(on(fri).getSeqNo()).isEqualTo(1);       // 10 月 7 日放假,这是本周期在今天之后的第一节
    }

    // ---- 结课 ----

    @Test
    void closeSeries_cancelsRemainingUnrecordedOccurrences() {
        OccurrenceService svc = serviceOn(SEP_30);
        svc.sync(lesson);
        recorded.add(OccurrenceIds.of(LESSON_ID, SEP_30));

        int n = svc.closeSeries(LESSON_ID);

        assertThat(n).isPositive();
        assertThat(on(SEP_30).isCancelled()).isFalse();
        assertThat(on(OCT_14).getCancelReason()).isEqualTo(CancelReason.TEACHER);
        assertThat(store.values()).filteredOn(o -> o.getOccurrenceDate().isAfter(SEP_30))
                .allMatch(LessonOccurrence::isCancelled);
    }
}
