package com.cnsportiot.cloud.service.impl;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.cnsportiot.cloud.meta.Vocabulary;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.cnsportiot.cloud.domain.entity.AcademicTerm;
import com.cnsportiot.cloud.domain.entity.Lesson;
import com.cnsportiot.cloud.domain.entity.LessonOccurrence;
import com.cnsportiot.cloud.domain.enums.LessonStatus;
import com.cnsportiot.cloud.domain.enums.ScheduleType;
import com.cnsportiot.cloud.dto.request.LessonRequests;
import com.cnsportiot.cloud.dto.request.ScheduleRequests;
import com.cnsportiot.cloud.dto.response.LessonDtos;
import com.cnsportiot.cloud.dto.response.ScheduleDtos;
import com.cnsportiot.cloud.repository.AcademicTermRepository;
import com.cnsportiot.cloud.repository.ActionClipRepository;
import com.cnsportiot.cloud.repository.CheckpointKnowledgeRepository;
import com.cnsportiot.cloud.repository.InstantFeedbackRepository;
import com.cnsportiot.cloud.repository.LessonEnrollmentRepository;
import com.cnsportiot.cloud.repository.LessonRepository;
import com.cnsportiot.cloud.repository.TrainingSessionRepository;
import com.cnsportiot.cloud.schedule.OccurrenceService;
import com.cnsportiot.cloud.schedule.ScheduleCalendar;
import com.cnsportiot.cloud.service.LessonService;
import com.cnsportiot.contracts.enums.SessionStatus;
import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.contracts.error.ErrorCode;
import com.cnsportiot.contracts.id.OccurrenceIds;

import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class LessonServiceImpl implements LessonService {

    private final LessonRepository lessonRepository;
    private final LessonEnrollmentRepository lessonEnrollmentRepository;
    private final TrainingSessionRepository trainingSessionRepository;
    private final ActionClipRepository actionClipRepository;
    private final InstantFeedbackRepository instantFeedbackRepository;
    private final CheckpointKnowledgeRepository checkpointKnowledgeRepository;
    private final AcademicTermRepository academicTermRepository;
    private final OccurrenceService occurrenceService;

    private static final Set<String> VALID_ACTION_TYPES = Vocabulary.ACTION_IDS;
    private static final Set<String> VALID_CHECKPOINTS = Vocabulary.CHECKPOINT_IDS;

    /** §5.1 创建课程 */
    @Override
    @Transactional
    public LessonDtos.LessonResponse create(LessonRequests.CreateLessonRequest request, UUID loginTeacherId) {
        // 校验动作/检查点字典
        if (!VALID_ACTION_TYPES.containsAll(request.actionTypes())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "包含非法训练动作");
        }
        if (request.enabledCheckpoints() != null && !VALID_CHECKPOINTS.containsAll(request.enabledCheckpoints())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "包含非法检查点");
        }
        ScheduleType type = request.scheduleType() == null ? ScheduleType.ONCE : request.scheduleType();

        // teacherId强制使用登录账号，忽略请求无关字段
        Lesson lesson = Lesson.builder()
                .teacherId(loginTeacherId)
                .title(request.title())
                .actionTypes(request.actionTypes())
                .enabledCheckpoints(Optional.ofNullable(request.enabledCheckpoints()).orElse(new ArrayList<>()))
                .zoneConfigRef(request.zoneConfigRef())
                .gradeBand(request.gradeBand())
                .scheduledAt(type == ScheduleType.WEEKLY ? null : request.scheduledAt())
                .status(LessonStatus.PLANNED)
                .classCode(request.classCode())
                .durationMinutes(request.durationMinutes())
                .scheduleType(type)
                .build();
        if (type == ScheduleType.WEEKLY) {
            applyWeeklySchedule(lesson, request.termId(), request.weekday(), request.startTime(),
                    request.startDate(), request.endDate());
        }
        Lesson saved = lessonRepository.save(lesson);
        occurrenceService.sync(saved);
        return convertToDto(saved, 0);
    }

    /** §5.2 课程分页列表 */
    @SuppressWarnings("null")
    @Override
    public Page<LessonDtos.LessonResponse> findTeacherLessons(UUID loginTeacherId,
                                                              List<LessonStatus> statusList,
                                                              OffsetDateTime fromTime,
                                                              OffsetDateTime toTime,
                                                              int page,
                                                              int size) {
        Specification<Lesson> spec = (root, query, cb) -> {
            List<Predicate> ps = new ArrayList<>();
            ps.add(cb.equal(root.get("teacherId"), loginTeacherId));
            if (statusList != null && !statusList.isEmpty()) {
                ps.add(root.get("status").in(statusList));
            }
            // 时间段筛选:单次课看 scheduledAt 是否落在段内;周期课看起止日期与时间段是否有交集,
            // 否则一门整学期的课只会在第一周被筛出来
            if (fromTime != null || toTime != null) {
                List<Predicate> once = new ArrayList<>();
                once.add(cb.notEqual(root.get("scheduleType"), ScheduleType.WEEKLY));
                List<Predicate> weekly = new ArrayList<>();
                weekly.add(cb.equal(root.get("scheduleType"), ScheduleType.WEEKLY));
                ZoneId zone = occurrenceService.zone();
                if (fromTime != null) {
                    once.add(cb.greaterThanOrEqualTo(root.get("scheduledAt"), fromTime));
                    weekly.add(cb.greaterThanOrEqualTo(root.<LocalDate>get("endDate"),
                            fromTime.atZoneSameInstant(zone).toLocalDate()));
                }
                if (toTime != null) {
                    once.add(cb.lessThanOrEqualTo(root.get("scheduledAt"), toTime));
                    weekly.add(cb.lessThanOrEqualTo(root.<LocalDate>get("startDate"),
                            toTime.atZoneSameInstant(zone).toLocalDate()));
                }
                ps.add(cb.or(cb.and(once.toArray(Predicate[]::new)), cb.and(weekly.toArray(Predicate[]::new))));
            }
            if (ps.isEmpty()) {
                return cb.conjunction();
            }
            Predicate[] predicates = new Predicate[ps.size()];
            ps.toArray(predicates);
            return cb.and(predicates);
        };

        // 排序从 @Query 移到 Pageable。scheduledAt 可空,nullsLast 免得未排期的课占据首页
        Pageable pageable = PageRequest.of(page, size, Sort.by(
            Sort.Order.desc("scheduledAt").nullsLast(),
            Sort.Order.desc("createdAt")));

        Page<Lesson> lessonPage = lessonRepository.findAll(spec, pageable);
        List<UUID> lessonIdList = new ArrayList<>();
        for (Lesson lesson : lessonPage.getContent()) {
            lessonIdList.add(lesson.getId());
        }

        Map<UUID, Integer> enrollCountMap = new HashMap<>();
        if (!lessonIdList.isEmpty()) {
            lessonEnrollmentRepository.countGroupByLessonId(lessonIdList).forEach(row ->
                enrollCountMap.put(row.getLessonId(), (int) row.getCount()));
        }
        // 下次课一次查齐,避免列表里每门课各查一次
        Map<UUID, LessonOccurrence> nextMap = occurrenceService.nextForLessons(lessonIdList);

        return lessonPage.map(item ->
                convertToDto(item, enrollCountMap.getOrDefault(item.getId(), 0), nextMap.get(item.getId())));

    }

    /** §5.3 课程详情 */
    @Override
    public LessonDtos.LessonResponse getDetail(UUID lessonId, UUID loginTeacherId) {
        Lesson lesson = checkLessonOwner(lessonId, loginTeacherId);
        long enrollTotal = lessonEnrollmentRepository.countByLessonId(lessonId);
        return convertToDto(lesson, (int) enrollTotal);
    }

    /** §5.9 课堂实况快照 */
    @Override
    public LessonDtos.LessonLiveResponse getLive(UUID lessonId, UUID loginTeacherId) {
        Lesson lesson = checkLessonOwner(lessonId, loginTeacherId);
        LocalDate today = occurrenceService.today();
        ScheduleDtos.OccurrenceResponse occurrence = occurrenceService.onDate(lessonId, today)
                .map(ScheduleDtos.OccurrenceResponse::of).orElse(null);

        // 周期课只看今天这个课次下的录制:上周遗留的、还没出报告的录制不属于今天的课堂
        var activeSession = (lesson.isWeekly()
                ? trainingSessionRepository.findFirstByOccurrenceIdAndStatusNotOrderByRecordedAtDesc(
                        OccurrenceIds.of(lessonId, today), SessionStatus.REPORT_READY)
                : trainingSessionRepository.findFirstByLessonIdAndStatusNotOrderByRecordedAtDesc(
                        lessonId, SessionStatus.REPORT_READY))
                .orElse(null);

        if (activeSession == null) {
            return new LessonDtos.LessonLiveResponse(
                    lessonId,
                    lesson.getStatus(),
                    null,
                    0,
                    new HashMap<>(),
                    new ArrayList<>(),
                    new ArrayList<>(),
                    occurrence);
        }

        UUID sessionId = activeSession.getId();
        int presentStudentCount = (int) actionClipRepository.countDistinctStudentIdBySessionId(sessionId);
        Map<String, Long> clipCountByAction = actionClipRepository.countClipByActionType(sessionId).stream()
                .collect(Collectors.toMap(
                        ActionClipRepository.ClipCountByAction::getActionType,
                        ActionClipRepository.ClipCountByAction::getClipCount));

        List<LessonDtos.LiveFeedbackItem> recentFeedback = new ArrayList<>();
        for (InstantFeedbackRepository.FeedbackView f : instantFeedbackRepository.findRecentBySessionId(sessionId, PageRequest.of(0, 20))) {
            recentFeedback.add(new LessonDtos.LiveFeedbackItem(
                    f.getFeedbackId(),
                    f.getStudentId(),
                    f.getDisplayName(),
                    f.getActionType(),
                    f.getCheckpointId(),
                    f.getSeverity(),
                    f.getCueText(),
                    f.getOccurredAt()));
        }

        List<String> safetyCheckpointIds = checkpointKnowledgeRepository.findSafetyCheckpointIds();
        List<LessonDtos.SafetyAlertResponse> safetyAlerts = new ArrayList<>();
        if (!safetyCheckpointIds.isEmpty()) {
            for (InstantFeedbackRepository.FeedbackView f : instantFeedbackRepository.findRecentSafetyBySessionIdAndCheckpointIds(sessionId, safetyCheckpointIds, PageRequest.of(0, 20))) {
                safetyAlerts.add(new LessonDtos.SafetyAlertResponse(
                        f.getFeedbackId(),
                        f.getStudentId(),
                        f.getDisplayName(),
                        f.getActionType(),
                        f.getCheckpointId(),
                        f.getSeverity(),
                        f.getCueText(),
                        f.getOccurredAt()));
            }
        }

        return new LessonDtos.LessonLiveResponse(
                lessonId,
                lesson.getStatus(),
                new LessonDtos.ActiveSession(sessionId, activeSession.getStatus(), activeSession.getRecordedAt()),
                presentStudentCount,
                clipCountByAction,
                recentFeedback,
                safetyAlerts,
                occurrence);
    }

    /** §5.4 更新课程配置 */
    @Override
    @Transactional
    public LessonDtos.LessonResponse update(UUID lessonId, LessonRequests.UpdateLessonRequest request, UUID loginTeacherId) {
        Lesson lesson = checkLessonOwner(lessonId, loginTeacherId);
        ScheduleType targetType = request.scheduleType() != null ? request.scheduleType() : lesson.getScheduleType();
        // 单次课仅PLANNED允许修改，其他状态抛40910。周期课一学期都在"进行中",结课前都允许调整
        if (LessonStatus.FINISHED == lesson.getStatus()) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "已结课的课程不能修改");
        }
        if (!lesson.isWeekly() && LessonStatus.PLANNED != lesson.getStatus()) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "仅PLANNED状态课程可修改配置");
        }
        if (targetType != lesson.getScheduleType() && LessonStatus.PLANNED != lesson.getStatus()) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "已开课的课程不能在单次课与周期课之间切换");
        }

        // 字典校验
        if (request.actionTypes() != null && !VALID_ACTION_TYPES.containsAll(request.actionTypes())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "包含非法训练动作");
        }
        if (request.enabledCheckpoints() != null && !VALID_CHECKPOINTS.containsAll(request.enabledCheckpoints())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "包含非法检查点");
        }

        // 增量更新，入参null字段不覆盖原有值
        if (request.title() != null) lesson.setTitle(request.title());
        if (request.actionTypes() != null) lesson.setActionTypes(request.actionTypes());
        if (request.enabledCheckpoints() != null) lesson.setEnabledCheckpoints(request.enabledCheckpoints());
        if (request.zoneConfigRef() != null) lesson.setZoneConfigRef(request.zoneConfigRef());
        if (request.gradeBand() != null) lesson.setGradeBand(request.gradeBand());
        if (request.classCode() != null) lesson.setClassCode(request.classCode());
        if (request.durationMinutes() != null) lesson.setDurationMinutes(request.durationMinutes());

        // 排课。周期课的 scheduledAt 由课次推出,请求里的值忽略
        boolean wasWeekly = lesson.isWeekly();
        lesson.setScheduleType(targetType);
        if (targetType == ScheduleType.WEEKLY) {
            if (!wasWeekly || request.termId() != null || request.weekday() != null || request.startTime() != null
                    || request.startDate() != null || request.endDate() != null) {
                applyWeeklySchedule(lesson, request.termId(), request.weekday(), request.startTime(),
                        request.startDate(), request.endDate());
            }
        } else {
            if (wasWeekly) {
                lesson.setTermId(null);
                lesson.setWeekday(null);
                lesson.setStartTime(null);
                lesson.setStartDate(null);
                lesson.setEndDate(null);
            }
            if (request.scheduledAt() != null) lesson.setScheduledAt(request.scheduledAt());
        }

        Lesson updated = lessonRepository.save(lesson);
        if (request.touchesSchedule()) {
            occurrenceService.sync(updated);
        }
        return convertToDto(updated, 0);
    }

    /** §5.5 课程状态单向流转 */
    @Override
    @Transactional
    public LessonDtos.LessonResponse updateStatus(UUID lessonId, LessonRequests.UpdateLessonStatusRequest request, UUID loginTeacherId) {
        Lesson lesson = checkLessonOwner(lessonId, loginTeacherId);
        LessonStatus target = request.status();

        // 状态序号：PLANNED=0, ONGOING=1, FINISHED=2
        int currOrder = switch (lesson.getStatus()) {
            case PLANNED -> 0;
            case ONGOING -> 1;
            case FINISHED -> 2;
        };
        int targetOrder = switch (target) {
            case PLANNED -> 0;
            case ONGOING -> 1;
            case FINISHED -> 2;
        };

        // 逆向流转抛出40910
        if (targetOrder < currOrder) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "不允许逆向变更课程状态");
        }
        // 同状态幂等，不执行更新直接返回
        if (target == lesson.getStatus()) {
            return convertToDto(lesson, 0);
        }

        // 调用Repository更新状态（自动更新updatedAt）
        lessonRepository.updateLessonStatus(lessonId, target);
        // 周期课结课:此后还没上的课次一并取消,边缘端与学生端就不会再看到它们
        if (target == LessonStatus.FINISHED && lesson.isWeekly()) {
            occurrenceService.closeSeries(lessonId);
        }
        Lesson refreshed = lessonRepository.findById(lessonId)
                .orElseThrow(() -> BusinessException.notFound("课程不存在"));
        return convertToDto(refreshed, 0);
    }

    // ===================== 学期与课次 =====================

    @Override
    public List<ScheduleDtos.TermResponse> listTerms() {
        return academicTermRepository.findAllByOrderByStartDateDesc().stream()
                .map(ScheduleDtos.TermResponse::of).toList();
    }

    @Override
    public List<ScheduleDtos.OccurrenceResponse> listOccurrences(UUID lessonId, UUID loginTeacherId) {
        checkLessonOwner(lessonId, loginTeacherId);
        return occurrenceService.list(lessonId).stream().map(ScheduleDtos.OccurrenceResponse::of).toList();
    }

    @Override
    @Transactional
    public ScheduleDtos.OccurrenceResponse addMakeup(UUID lessonId, ScheduleRequests.MakeupOccurrenceRequest request,
                                                     UUID loginTeacherId) {
        Lesson lesson = requireOpen(lessonId, loginTeacherId);
        return ScheduleDtos.OccurrenceResponse.of(
                occurrenceService.addMakeup(lesson, request.date(), request.startTime(), request.note()));
    }

    @Override
    @Transactional
    public ScheduleDtos.OccurrenceResponse cancelOccurrence(UUID lessonId, UUID occurrenceId, String note,
                                                            UUID loginTeacherId) {
        requireOpen(lessonId, loginTeacherId);
        return ScheduleDtos.OccurrenceResponse.of(occurrenceService.cancel(lessonId, occurrenceId, note));
    }

    @Override
    @Transactional
    public ScheduleDtos.OccurrenceResponse restoreOccurrence(UUID lessonId, UUID occurrenceId, UUID loginTeacherId) {
        requireOpen(lessonId, loginTeacherId);
        return ScheduleDtos.OccurrenceResponse.of(occurrenceService.restore(lessonId, occurrenceId));
    }

    /** 归属校验,并要求课程未结课:结课后课次只读 */
    private Lesson requireOpen(UUID lessonId, UUID loginTeacherId) {
        Lesson lesson = checkLessonOwner(lessonId, loginTeacherId);
        if (lesson.getStatus() == LessonStatus.FINISHED) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "已结课的课程不能调整课次");
        }
        return lesson;
    }

    /**
     * 合并请求与课程现有值,得到完整的周期排课并校验。
     *
     * <p>换了学期时,未单独指定的起止日期取新学期的起止日;单独指定的起止日期必须落在学期内。
     * 不选学期也可以,但此时起止日期必须都给出。
     */
    private void applyWeeklySchedule(Lesson lesson, UUID termId, Integer weekday, LocalTime startTime,
                                     LocalDate startDate, LocalDate endDate) {
        boolean termChanged = termId != null && !termId.equals(lesson.getTermId());
        UUID effectiveTermId = termId != null ? termId : lesson.getTermId();
        AcademicTerm term = effectiveTermId == null ? null
                : academicTermRepository.findById(effectiveTermId)
                        .orElseThrow(() -> BusinessException.notFound("学期不存在"));

        LocalDate s = startDate != null ? startDate
                : term != null && (termChanged || lesson.getStartDate() == null) ? term.getStartDate()
                : lesson.getStartDate();
        LocalDate e = endDate != null ? endDate
                : term != null && (termChanged || lesson.getEndDate() == null) ? term.getEndDate()
                : lesson.getEndDate();
        Integer wd = weekday != null ? weekday : lesson.getWeekday();
        LocalTime st = startTime != null ? startTime : lesson.getStartTime();

        if (wd == null || wd < 1 || wd > 7 || st == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "周期课需要指定上课星期(1-7)与开始时间");
        }
        if (s == null || e == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "周期课需要选择学期,或同时给出起止日期");
        }
        if (s.isAfter(e)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "开始日期不能晚于结束日期");
        }
        if (s.plusDays(ScheduleCalendar.MAX_SPAN_DAYS).isBefore(e)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "起止日期跨度过长");
        }
        if (term != null && (!term.contains(s) || !term.contains(e))) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "起止日期需在学期 " + term.getName()
                    + "(" + term.getStartDate() + " 至 " + term.getEndDate() + ")之内");
        }
        lesson.setTermId(effectiveTermId);
        lesson.setWeekday(wd);
        lesson.setStartTime(st);
        lesson.setStartDate(s);
        lesson.setEndDate(e);
    }

    // ===================== 统一归属校验工具 =====================
    private Lesson checkLessonOwner(UUID lessonId, UUID loginTeacherId) {
        Lesson lesson = lessonRepository.findById(lessonId)
                .orElseThrow(() -> BusinessException.notFound("课程不存在"));
        if (!lesson.getTeacherId().equals(loginTeacherId)) {
            throw BusinessException.dataScopeDenied();
        }
        return lesson;
    }

    // ===================== 实体转响应DTO =====================
    private LessonDtos.LessonResponse convertToDto(Lesson lesson, int enrolledCount) {
        return convertToDto(lesson, enrolledCount, occurrenceService.next(lesson.getId()).orElse(null));
    }

    private LessonDtos.LessonResponse convertToDto(Lesson lesson, int enrolledCount, LessonOccurrence next) {
        return new LessonDtos.LessonResponse(
                lesson.getId(),
                lesson.getTeacherId(),
                lesson.getTitle(),
                lesson.getClassCode(),
                lesson.getActionTypes(),
                lesson.getEnabledCheckpoints(),
                lesson.getZoneConfigRef(),
                lesson.getGradeBand(),
                lesson.getScheduledAt(),
                lesson.getDurationMinutes(),
                lesson.getStatus(),
                enrolledCount,
                lesson.getCreatedAt(),
                lesson.getUpdatedAt(),
                lesson.getScheduleType(),
                lesson.getTermId(),
                lesson.getWeekday(),
                lesson.getStartTime(),
                lesson.getStartDate(),
                lesson.getEndDate(),
                next == null ? null : ScheduleDtos.OccurrenceResponse.of(next)
        );
    }
}
