package com.cnsportiot.cloud.service.impl;

import com.cnsportiot.cloud.domain.entity.*;
import com.cnsportiot.cloud.dto.request.IngestRequests.*;
import com.cnsportiot.cloud.dto.response.IngestDtos.*;
import com.cnsportiot.cloud.repository.*;
import com.cnsportiot.cloud.harness.memory.StudentMemoryService;
import com.cnsportiot.cloud.domain.enums.LessonStatus;
import com.cnsportiot.cloud.schedule.OccurrenceService;
import com.cnsportiot.cloud.service.IngestService;
import com.cnsportiot.contracts.enums.FeedbackSeverity;
import com.cnsportiot.contracts.enums.GalleryStatus;
import com.cnsportiot.contracts.enums.SessionStatus;
import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.contracts.error.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class IngestServiceImpl implements IngestService {

    private final TrainingSessionRepository trainingSessionRepository;
    private final ActionClipRepository actionClipRepository;
    private final InstantFeedbackRepository instantFeedbackRepository;
    private final ReidGalleryRepository reidGalleryRepository;
    private final FaceIdentityBindingRepository faceIdentityBindingRepository;
    private final StudentRepository studentRepository;
    private final LessonEnrollmentRepository lessonEnrollmentRepository;
    private final SessionAggregateRepository sessionAggregateRepository;
    private final StudentMemoryService studentMemoryService;
    private final LessonRepository lessonRepository;
    private final OccurrenceService occurrenceService;

    @Override
    @Transactional
    public IngestAckResponse upsertSession(UUID sessionId, UpsertSessionRequest request) {
        var existing = trainingSessionRepository.findById(sessionId);
        if (existing.isPresent()) {
            return updateExisting(sessionId, existing.get(), request);
        }

        UUID occurrenceId = request.lessonId() == null ? null
                : resolveOccurrence(sessionId, request.lessonId(), request);
        if (request.lessonId() == null && request.occurrenceId() != null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "上报了课次 id 却没有课程 id");
        }

        // 录制 id 由边缘端生成。先原生插入骨架行再补字段,原因见 TrainingSessionRepository#insertShell
        if (trainingSessionRepository.insertShell(sessionId, request.lessonId(), occurrenceId,
                request.status().name()) == 0) {
            TrainingSession raced = trainingSessionRepository.findById(sessionId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_ERROR, "录制写入冲突后读取失败"));
            return updateExisting(sessionId, raced, request);
        }
        TrainingSession session = trainingSessionRepository.findById(sessionId)
                .orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_ERROR, "录制写入后读取失败"));
        applySessionFields(session, request);
        trainingSessionRepository.save(session);

        occurrenceService.onRecordingStatus(occurrenceId, request.status());
        if (request.lessonId() != null) {
            // 第一段录制开始,课程即进入进行中;对周期课而言就是整个学期的"进行中"
            lessonRepository.findById(request.lessonId())
                    .filter(l -> l.getStatus() == LessonStatus.PLANNED)
                    .ifPresent(l -> lessonRepository.updateLessonStatus(l.getId(), LessonStatus.ONGOING));
        }
        log.info("会话已创建 sessionId={} lessonId={} occurrenceId={}", sessionId, request.lessonId(), occurrenceId);
        return new IngestAckResponse(null, sessionId, true, false, request.status());
    }

    /** 已存在的录制:状态只进不退;课程归属以首次上报为准 */
    private IngestAckResponse updateExisting(UUID sessionId, TrainingSession session, UpsertSessionRequest request) {
        if (request.lessonId() != null && session.getLessonId() != null
                && !request.lessonId().equals(session.getLessonId())) {
            // 课程归属以首次上报为准。后续上报(多来自算法侧交接文件)带了别的课程 id,只记录不采纳
            log.warn("录制的课程归属与首次上报不一致,忽略本次的 lessonId sessionId={} 已有={} 本次={}",
                    sessionId, session.getLessonId(), request.lessonId());
        }
        // 改造前创建的录制没有课次,在后续任何一次上报时尽力补上;补不上不影响状态推进
        boolean linked = false;
        if (session.getOccurrenceId() == null && session.getLessonId() != null) {
            try {
                session.setOccurrenceId(resolveOccurrence(sessionId, session.getLessonId(), request));
                linked = session.getOccurrenceId() != null;
            } catch (BusinessException e) {
                log.warn("历史录制补挂课次失败 sessionId={}: {}", sessionId, e.getMessage());
            }
        }
        if (request.status().ordinal() <= session.getStatus().ordinal()) {
            if (linked) {
                trainingSessionRepository.save(session);
            }
            return new IngestAckResponse(null, sessionId, false, true, session.getStatus());
        }
        session.setStatus(request.status());
        applySessionFields(session, request);
        trainingSessionRepository.save(session);
        occurrenceService.onRecordingStatus(session.getOccurrenceId(), request.status());
        log.info("会话状态更新 sessionId={} status={}", sessionId, request.status());
        return new IngestAckResponse(null, sessionId, true, false, request.status());
    }

    /**
     * 校验录制、课程、课次三者的 id 没有串用,并返回录制所属的课次 id。
     *
     * <p>三类 id 都是 UUID,填错字段在格式上看不出来。这里拦下几种已知的串用:
     * 课程 id 与录制 id 相同;课次 id 与录制 id 相同;lessonId 实际指向一段录制;
     * 课次 id 不是由该课程与日期推导出的值(在 {@link OccurrenceService#resolveForRecording} 中校验)。
     */
    private UUID resolveOccurrence(UUID sessionId, UUID lessonId, UpsertSessionRequest request) {
        if (lessonId.equals(sessionId)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "录制 id 与课程 id 相同(" + sessionId + "),上报方把课程 id 当作了录制 id,或反之");
        }
        if (sessionId.equals(request.occurrenceId())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "录制 id 与课次 id 相同(" + sessionId + "),上报方把录制 id 填进了课次字段");
        }
        Lesson lesson = lessonRepository.findById(lessonId).orElse(null);
        if (lesson == null) {
            if (trainingSessionRepository.existsById(lessonId)) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "lessonId " + lessonId + " 是一段录制的 id,不是课程 id");
            }
            throw BusinessException.notFound("课程不存在: " + lessonId);
        }
        // 先在事务外校验课次 id,不匹配时直接抛出,不进入下面会写库的方法
        LocalDate date = occurrenceService.recordingDate(request.occurrenceDate(), request.recordedAt());
        occurrenceService.verifyClaimedOccurrence(lessonId, request.occurrenceId(), date);
        return occurrenceService.resolveForRecording(lesson, request.occurrenceId(), date, request.recordedAt())
                .getId();
    }

    @Override
    @Transactional
    public BatchAckResponse ingestActionClips(ActionClipBatchRequest request) {
        int accepted = 0;
        int duplicated = 0;
        List<RejectedItem> rejected = new ArrayList<>();
        Map<String, UUID> idCache = new java.util.HashMap<>();
        // 本批触及的 (student, action) 组,供派生复用(含重复项:其组在库里已有数据也要重算)
        Set<AggKey> touched = new LinkedHashSet<>();
        boolean replace = Boolean.TRUE.equals(request.replaceExisting());
        boolean replaced = false;

        for (var item : request.items()) {
            UUID studentId = resolveStudentId(item.studentId(), item.studentNo(), idCache);
            if (studentId == null) {
                rejected.add(new RejectedItem(
                        idLabel(item.studentNo()) + "#" + item.clipIndex(),
                        "无法解析学生身份(studentId/studentNo 均缺失或学号不存在)"));
                continue;
            }
            // 整体替换:等到本批确实有一条能入库的片段才删旧数据,
            // 避免一批全是无法归属的片段时把直播期间落的数据清空却什么也没写进去
            if (replace && !replaced) {
                int removed = actionClipRepository.deleteBySessionId(request.sessionId());
                sessionAggregateRepository.deleteBySessionId(request.sessionId());
                replaced = true;
                log.info("课后批处理片段替换该录制已有片段 sessionId={} 删除 {} 条", request.sessionId(), removed);
            }
            touched.add(new AggKey(studentId, item.actionType()));

            if (actionClipRepository.existsBySessionIdAndStudentIdAndClipIndex(
                    request.sessionId(), studentId, item.clipIndex())) {
                duplicated++;
                continue;
            }

            try {
                ActionClip clip = ActionClip.builder()
                        .sessionId(request.sessionId())
                        .studentId(studentId)
                        .clipIndex(item.clipIndex())
                        .actionType(item.actionType())
                        .startMs(item.startMs())
                        .endMs(item.endMs())
                        .releaseMs(item.releaseMs())
                        .anchorCamera(item.anchorCamera())
                        .zoneId(item.zoneId())
                        .phases(item.phases())
                        .shotMade(item.shotMade())
                        .score(item.score())
                        .motionUri(item.motionUri())
                        .motionRange(item.motionRange())
                        .build();
                actionClipRepository.save(clip);
                accepted++;
            } catch (DataIntegrityViolationException e) {
                duplicated++;
            } catch (Exception e) {
                rejected.add(new RejectedItem(
                        studentId + "#" + item.clipIndex(), e.getMessage()));
            }
        }

        // L2 派生:重算本批触及的 (student, action) 的 session_aggregate(见 Gap-1)。
        deriveAggregates(request.sessionId(), touched);

        log.info("ActionClip 批量入库 sessionId={} accepted={} duplicated={} rejected={}",
                request.sessionId(), accepted, duplicated, rejected.size());
        return new BatchAckResponse(accepted, duplicated, rejected);
    }

    /** (student, action) 派生分组键。 */
    private record AggKey(UUID studentId, String actionType) {}

    /**
     * 解析入库身份:优先 studentId(UUID);缺失时按 studentNo(学号)查 student 表。
     * 都没有或学号查不到→返回 null(调用方拒绝该条)。同批同一学号只查一次。
     */
    private UUID resolveStudentId(UUID studentId, String studentNo, Map<String, UUID> cache) {
        if (studentId != null) {
            return studentId;
        }
        if (studentNo == null || studentNo.isBlank()) {
            return null;
        }
        String key = studentNo.trim();
        if (cache.containsKey(key)) {
            return cache.get(key);
        }
        UUID resolved = studentRepository.findByStudentNo(key).map(Student::getId).orElse(null);
        cache.put(key, resolved);
        return resolved;
    }

    private static String idLabel(String studentNo) {
        return studentNo == null || studentNo.isBlank() ? "?" : studentNo;
    }

    /**
     * 从已入库的片段重算 session_aggregate(幂等 upsert)。逐 (student, action) 组独立 try/catch,
     * 单组失败不影响其它组与已入库片段。派生规则见 {@link SessionAggregateDeriver}。
     */
    private void deriveAggregates(UUID sessionId, Set<AggKey> keys) {
        for (AggKey k : keys) {
            try {
                List<ActionClip> all = actionClipRepository
                        .findBySessionIdAndStudentIdOrderByClipIndex(sessionId, k.studentId());
                if (all == null || all.isEmpty()) {
                    continue;
                }
                List<SessionAggregateDeriver.ClipInput> inputs = all.stream()
                        .filter(c -> k.actionType() != null && k.actionType().equalsIgnoreCase(c.getActionType()))
                        .map(c -> new SessionAggregateDeriver.ClipInput(
                                c.getShotMade(),
                                SessionAggregateDeriver.extractReleaseAngles(c.getScore()),
                                SessionAggregateDeriver.extractAnglesSource(c.getScore())))
                        .toList();
                if (inputs.isEmpty()) {
                    continue;
                }
                Map<String, Object> stats = SessionAggregateDeriver.derive(inputs);
                SessionAggregate agg = sessionAggregateRepository
                        .findBySessionIdAndStudentIdAndActionType(sessionId, k.studentId(), k.actionType())
                        .orElseGet(() -> SessionAggregate.builder()
                                .sessionId(sessionId)
                                .studentId(k.studentId())
                                .actionType(k.actionType())
                                .stats(stats)
                                .build());
                agg.setStats(stats);
                sessionAggregateRepository.save(agg);
            } catch (RuntimeException e) {
                log.warn("派生 session_aggregate 失败 session={} student={} action={}: {}",
                        sessionId, k.studentId(), k.actionType(), e.getMessage());
            }
        }
    }

    @Override
    @Transactional
    public BatchAckResponse ingestFeedback(InstantFeedbackBatchRequest request) {
        int accepted = 0;
        int duplicated = 0;
        List<RejectedItem> rejected = new ArrayList<>();
        Map<String, UUID> idCache = new java.util.HashMap<>();
        // 本批里出现过正反馈的(学生, 检查点),提交后据此复核学情记忆是否该撤销;
        // 出现过问题反馈的,提交后据此判断是否构成反复出现的弱点
        Set<StudentCheckpoint> improved = new java.util.LinkedHashSet<>();
        Set<StudentCheckpoint> flagged = new java.util.LinkedHashSet<>();

        for (var item : request.items()) {
            if (instantFeedbackRepository.existsByEventId(item.eventId())) {
                duplicated++;
                continue;
            }
            UUID studentId = resolveStudentId(item.studentId(), item.studentNo(), idCache);
            if (studentId == null) {
                rejected.add(new RejectedItem(item.eventId(),
                        "无法解析学生身份(studentId/studentNo 均缺失或学号不存在)"));
                continue;
            }

            try {
                InstantFeedback fb = InstantFeedback.builder()
                        .eventId(item.eventId())
                        .sessionId(request.sessionId())
                        .studentId(studentId)
                        .occurredAt(item.occurredAt())
                        .timestampMs(item.timestampMs())
                        .actionType(item.actionType())
                        .checkpointId(item.checkpointId())
                        .severity(item.severity())
                        .cueText(item.cueText())
                        .measured(item.measured())
                        .confidence(item.confidence())
                        .sourceCamera(item.sourceCamera())
                        .build();
                instantFeedbackRepository.save(fb);
                accepted++;
                // 只有出现正反馈才可能意味着"弱点已纠正";同一批内同一(学生, 检查点)只查一次
                if (item.checkpointId() != null && !item.checkpointId().isBlank() && item.severity() != null) {
                    StudentCheckpoint sc = new StudentCheckpoint(studentId, item.checkpointId(), item.actionType());
                    (item.severity() == FeedbackSeverity.POSITIVE ? improved : flagged).add(sc);
                }
            } catch (DataIntegrityViolationException e) {
                duplicated++;
            } catch (Exception e) {
                rejected.add(new RejectedItem(item.eventId(), e.getMessage()));
            }
        }

        log.info("反馈批量入库 accepted={} duplicated={} rejected={}", accepted, duplicated, rejected.size());
        scheduleMemoryRevalidation(improved, flagged);
        return new BatchAckResponse(accepted, duplicated, rejected);
    }

    /** 批次里出现过某类反馈的(学生, 检查点) */
    private record StudentCheckpoint(UUID studentId, String checkpointId, String actionType) {}

    /**
     * 提交之后复核学情记忆:某个检查点已经稳定达标时,把对应的弱点记忆撤下来;
     * 某个检查点在多次课里反复出现问题时,记为弱点或刷新已有弱点的确认时间。
     *
     * <p>必须等提交完成才能查:判定依据正是本批刚写进去的反馈,事务未提交时读不到。
     * 记忆服务的这两个方法各自开新事务,afterCommit 阶段原事务已提交,不能再参与。
     * 整段是 best-effort:记忆没更新顶多是 agent 多提醒或少提醒一句,不能让采集接口失败。
     */
    private void scheduleMemoryRevalidation(Set<StudentCheckpoint> improved, Set<StudentCheckpoint> flagged) {
        if (improved.isEmpty() && flagged.isEmpty()) {
            return;
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            revalidateMemories(improved, flagged);   // 无事务上下文(如测试直调),立即执行
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                revalidateMemories(improved, flagged);
            }
        });
    }

    private void revalidateMemories(Set<StudentCheckpoint> improved, Set<StudentCheckpoint> flagged) {
        for (StudentCheckpoint sc : improved) {
            try {
                studentMemoryService.supersedeIfResolved(sc.studentId(), sc.checkpointId());
            } catch (RuntimeException e) {
                log.warn("学情记忆复核失败 studentId={} checkpointId={}: {}",
                        sc.studentId(), sc.checkpointId(), e.toString());
            }
        }
        for (StudentCheckpoint sc : flagged) {
            try {
                studentMemoryService.noteRecurringIssue(sc.studentId(), sc.checkpointId(), sc.actionType());
            } catch (RuntimeException e) {
                log.warn("学情弱点归纳失败 studentId={} checkpointId={}: {}",
                        sc.studentId(), sc.checkpointId(), e.toString());
            }
        }
    }

    @Override
    @Transactional
    public GalleryRegisteredResponse registerGallery(RegisterGalleryRequest request) {
        // 将旧版 gallery 置为 SUPERSEDED
        reidGalleryRepository.findByStudentIdAndStatus(request.studentId(), GalleryStatus.ACTIVE)
                .ifPresent(old -> {
                    old.setStatus(GalleryStatus.SUPERSEDED);
                    reidGalleryRepository.save(old);
                });

        int version = request.version() != null ? request.version() : 1;

        ReidGallery gallery = ReidGallery.builder()
                .studentId(request.studentId())
                .version(version)
                .storageUri(request.storageUri())
                .faceModel(request.faceModel())
                .bodyModel(request.bodyModel())
                .faceDim(request.faceDim())
                .bodyDim(request.bodyDim())
                .sampleCount(request.sampleCount())
                .enrolledCamera(request.enrolledCamera())
                .enrolledAt(request.enrolledAt())
                .build();
        reidGalleryRepository.save(gallery);

        // 更新 student.activeGalleryId
        studentRepository.findById(request.studentId()).ifPresent(student -> {
            student.setActiveGalleryId(gallery.getId());
            studentRepository.save(student);
        });

        log.info("Gallery 已注册 studentId={} version={}", request.studentId(), version);
        return new GalleryRegisteredResponse(gallery.getId(), request.studentId(), version, gallery.getStatus());
    }

    @Override
    @Transactional
    public FaceBindingSyncedResponse syncFaceBinding(SyncFaceBindingRequest request) {
        Student student = request.studentId() != null
                ? studentRepository.findById(request.studentId()).orElse(null)
                : studentRepository.findByStudentNo(request.studentNo()).orElse(null);
        if (student == null || !student.getStudentNo().equals(request.studentNo())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "学生身份不存在或学号不匹配");
        }

        FaceIdentityBinding byGlobalId = faceIdentityBindingRepository
                .findByGlobalId(request.globalId()).orElse(null);
        if (byGlobalId != null && !student.getId().equals(byGlobalId.getStudentId())) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "global_id 已绑定其他学生");
        }

        FaceIdentityBinding binding = byGlobalId != null ? byGlobalId
                : faceIdentityBindingRepository.findByStudentId(student.getId()).orElse(null);
        if (binding == null) {
            binding = FaceIdentityBinding.builder()
                    .studentId(student.getId())
                    .studentNo(student.getStudentNo())
                    .globalId(request.globalId())
                    .localId(request.localId())
                    .lessonId(request.lessonId())
                    .edgeId(request.edgeId())
                    .boundAt(request.boundAt() == null ? OffsetDateTime.now() : request.boundAt())
                    .build();
        } else {
            binding.setStudentId(student.getId());
            binding.setStudentNo(student.getStudentNo());
            binding.setGlobalId(request.globalId());
            binding.setLocalId(request.localId());
            binding.setLessonId(request.lessonId());
            binding.setEdgeId(request.edgeId());
            binding.setBoundAt(request.boundAt() == null ? OffsetDateTime.now() : request.boundAt());
        }
        faceIdentityBindingRepository.save(binding);

        log.info("人脸身份绑定已同步 studentId={} studentNo={} globalId={}",
                student.getId(), student.getStudentNo(), request.globalId());
        return new FaceBindingSyncedResponse(student.getId(), student.getStudentNo(), request.globalId());
    }

    @Override
    @Transactional(readOnly = true)
    public GalleryPullResponse pullGallery(UUID lessonId) {
        if (lessonId == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "lessonId 不能为空");
        }

        List<UUID> studentIds = lessonEnrollmentRepository.findStudentIdsByLessonId(lessonId);
        if (studentIds.isEmpty()) {
            return new GalleryPullResponse(lessonId, List.of());
        }

        var galleries = reidGalleryRepository.findByStudentIdInAndStatus(studentIds, GalleryStatus.ACTIVE);
        var galleryMap = new java.util.HashMap<UUID, ReidGallery>();
        galleries.forEach(g -> galleryMap.put(g.getStudentId(), g));

        var faceBindings = faceIdentityBindingRepository.findByStudentIdIn(studentIds);
        var faceBoundIds = faceBindings.stream()
                .map(FaceIdentityBinding::getStudentId)
                .collect(java.util.stream.Collectors.toSet());

        var rosterRefs = studentRepository.findRosterRefsByStudentIdIn(studentIds).stream()
                .collect(java.util.stream.Collectors.toMap(
                        StudentRepository.RosterRef::getStudentId, ref -> ref, (a, b) -> a));

        List<GalleryPullStudent> students = new ArrayList<>();
        for (UUID studentId : studentIds) {
            var roster = rosterRefs.get(studentId);
            if (roster == null) continue;

            GalleryRef ref = null;
            ReidGallery g = galleryMap.get(studentId);
            if (g != null) {
                ref = new GalleryRef(g.getId(), g.getVersion(), g.getStorageUri(), g.getFaceModel(), g.getBodyModel());
            }

            students.add(new GalleryPullStudent(
                    studentId, roster.getStudentNo(), roster.getDisplayName(),
                    faceBoundIds.contains(studentId), roster.getDominantHand(), ref));
        }

        return new GalleryPullResponse(lessonId, students);
    }

    private void applySessionFields(TrainingSession session, UpsertSessionRequest request) {
        if (request.coordinateSystem() != null) session.setCoordinateSystem(request.coordinateSystem());
        if (request.cameraConfigRef() != null) session.setCameraConfigRef(request.cameraConfigRef());
        if (request.dataDir() != null) session.setDataDir(request.dataDir());
        if (request.motionExportUri() != null) session.setMotionExportUri(request.motionExportUri());
        if (request.recordedAt() != null) session.setRecordedAt(request.recordedAt());
        if (request.generatedAt() != null) session.setGeneratedAt(request.generatedAt());
        if (request.metadata() != null) session.setMetadata(request.metadata());
    }

}
