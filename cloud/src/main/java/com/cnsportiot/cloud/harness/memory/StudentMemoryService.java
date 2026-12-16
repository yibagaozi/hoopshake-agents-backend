package com.cnsportiot.cloud.harness.memory;

import com.cnsportiot.cloud.config.AgentProperties;
import com.cnsportiot.cloud.domain.entity.InstantFeedback;
import com.cnsportiot.cloud.domain.entity.StudentMemory;
import com.cnsportiot.cloud.domain.enums.MemoryKind;
import com.cnsportiot.cloud.domain.enums.MemorySource;
import com.cnsportiot.cloud.domain.enums.MemoryStatus;
import com.cnsportiot.cloud.harness.memory.MemoryDtos.RecalledMemory;
import com.cnsportiot.cloud.harness.memory.MemoryDtos.RememberCommand;
import com.cnsportiot.cloud.harness.memory.MemoryDtos.StudentMemoryView;
import com.cnsportiot.cloud.repository.InstantFeedbackRepository;
import com.cnsportiot.cloud.repository.StudentMemoryRepository;
import com.cnsportiot.contracts.enums.FeedbackSeverity;
import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.contracts.error.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 长期学情记忆:写入、按衰减打分召回、按客观测量归纳与推翻。
 *
 * <p>记忆有三个写入来源:教师录入、学生自述、系统归纳。系统归纳只基于即时反馈这一客观测量:
 * 某检查点在多次课里反复出现问题反馈,记为弱点;同一检查点最近若干次测量大多达标,
 * 把这条弱点标记为已取代。agent 因此不会在学生已经纠正之后仍反复提醒同一个问题。
 */
@Slf4j
@Service
public class StudentMemoryService {

    static final Set<FeedbackSeverity> ISSUE_SEVERITIES = Set.of(FeedbackSeverity.MAJOR, FeedbackSeverity.MINOR);
    private static final int MAX_CONTENT_CHARS = 500;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final StudentMemoryRepository memoryRepo;
    private final InstantFeedbackRepository feedbackRepo;
    private final AgentProperties props;
    private final Clock clock;

    @Autowired
    public StudentMemoryService(StudentMemoryRepository memoryRepo, InstantFeedbackRepository feedbackRepo,
                                AgentProperties props) {
        this(memoryRepo, feedbackRepo, props, Clock.systemUTC());
    }

    StudentMemoryService(StudentMemoryRepository memoryRepo, InstantFeedbackRepository feedbackRepo,
                         AgentProperties props, Clock clock) {
        this.memoryRepo = memoryRepo;
        this.feedbackRepo = feedbackRepo;
        this.props = props;
        this.clock = clock;
    }

    private boolean enabled() {
        return props.getMemory().isEnabled() && props.getMemory().getLongTerm().isEnabled();
    }

    private OffsetDateTime now() {
        return OffsetDateTime.now(clock).withOffsetSameInstant(ZoneOffset.UTC);
    }

    // =====================================================================
    // 写入
    // =====================================================================

    /**
     * 写入一条记忆。挂了检查点的弱点若已有同一条有效记忆,只刷新确认时间与内容,不重复建。
     */
    @Transactional
    public StudentMemory remember(RememberCommand c) {
        if (c == null || c.studentId() == null || c.kind() == null || c.source() == null) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "学生、记忆类别与来源不能为空");
        }
        String content = c.content() == null ? "" : c.content().strip();
        if (content.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "记忆内容不能为空");
        }
        if (content.length() > MAX_CONTENT_CHARS) {
            content = content.substring(0, MAX_CONTENT_CHARS);
        }
        BigDecimal importance = importanceOf(c.importance());
        OffsetDateTime now = now();

        if (c.checkpointId() != null && !c.checkpointId().isBlank()) {
            List<StudentMemory> same = memoryRepo.findByStudentIdAndCheckpointIdAndKindAndStatus(
                    c.studentId(), c.checkpointId(), c.kind(), MemoryStatus.ACTIVE);
            if (!same.isEmpty()) {
                StudentMemory m = same.get(0);
                m.setContent(content);
                m.setLastConfirmedAt(now);
                if (importance.compareTo(m.getImportance()) > 0) {
                    m.setImportance(importance);
                }
                return memoryRepo.save(m);
            }
        }
        return memoryRepo.save(StudentMemory.builder()
                .studentId(c.studentId())
                .kind(c.kind())
                .content(content)
                .actionType(blankToNull(c.actionType()))
                .checkpointId(blankToNull(c.checkpointId()))
                .importance(importance)
                .status(MemoryStatus.ACTIVE)
                .source(c.source())
                .occurredAt(now)
                .lastConfirmedAt(now)
                .createdBy(c.createdBy())
                .build());
    }

    /** 人工撤销一条记忆(录入错误等)。只改状态,不删除 */
    @Transactional
    public void revoke(UUID memoryId, String reason) {
        StudentMemory m = memoryRepo.findById(memoryId).orElseThrow(() -> BusinessException.notFound("记忆不存在"));
        if (!m.isActive()) {
            return;
        }
        m.setStatus(MemoryStatus.REVOKED);
        m.setSupersededAt(now());
        m.setSupersededReason(reason == null || reason.isBlank() ? "人工撤销" : truncate(reason.strip(), 255));
        memoryRepo.save(m);
    }

    // =====================================================================
    // 召回
    // =====================================================================

    /** 按衰减得分召回有效记忆,得分低于阈值的不返回 */
    public List<RecalledMemory> recall(UUID studentId, int limit) {
        if (!enabled() || studentId == null || limit <= 0) {
            return List.of();
        }
        OffsetDateTime now = now();
        double min = props.getMemory().getLongTerm().getMinScore();
        List<RecalledMemory> out = new ArrayList<>();
        for (StudentMemory m : memoryRepo.findByStudentIdAndStatusOrderByLastConfirmedAtDesc(studentId, MemoryStatus.ACTIVE)) {
            double score = MemoryDecay.score(m, now);
            if (score >= min) {
                out.add(RecalledMemory.of(m, score));
            }
        }
        out.sort(Comparator.comparingDouble(RecalledMemory::score).reversed());
        return out.size() > limit ? List.copyOf(out.subList(0, limit)) : out;
    }

    /** 工具用:某学生当前的学情记忆 */
    public StudentMemoryView view(UUID studentId) {
        if (!enabled()) {
            return new StudentMemoryView(studentId, List.of(), "学情记忆未开启");
        }
        List<RecalledMemory> list = recall(studentId, Math.max(10, props.getMemory().getLongTerm().getRecallLimit()));
        return new StudentMemoryView(studentId, list, list.isEmpty() ? "暂无有效的学情记忆" : null);
    }

    /**
     * 学生对话的系统提示词片段。没有可召回的记忆时返回空串。
     * 只在学生对话里注入:学生是数据主体,教师端按需经工具查询,不自动带入。
     */
    public String promptBlock(UUID studentId) {
        List<RecalledMemory> list = recall(studentId, props.getMemory().getLongTerm().getRecallLimit());
        if (list.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("\n【关于这位学生的已知情况】以下内容来自历史记录,按相关度排序。")
                .append("回答时自然地参考,不要逐条复述;学生当下所说与之冲突时以当下为准。\n");
        for (RecalledMemory r : list) {
            sb.append("- [").append(label(r.kind())).append("] ").append(r.content())
                    .append("(").append(sourceLabel(r.source()))
                    .append(r.lastConfirmedAt() == null ? "" : "," + DAY.format(r.lastConfirmedAt()) + " 确认")
                    .append(")\n");
        }
        return sb.toString();
    }

    // =====================================================================
    // 客观归纳与推翻
    // =====================================================================

    /**
     * 某检查点出现了问题反馈之后调用:窗口内问题反馈足够多、且分布在多次录制里,记为弱点;
     * 已有同一条弱点时刷新确认时间。
     *
     * <p>采集接口在提交之后调用,故开新事务。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<StudentMemory> noteRecurringIssue(UUID studentId, String checkpointId, String actionType) {
        if (!enabled() || studentId == null || checkpointId == null || checkpointId.isBlank()) {
            return Optional.empty();
        }
        AgentProperties.Memory.LongTerm cfg = props.getMemory().getLongTerm();
        OffsetDateTime now = now();
        OffsetDateTime since = now.minusDays(cfg.getWeaknessWindowDays());
        long count = feedbackRepo.countByStudentIdAndCheckpointIdAndSeverityInAndOccurredAtGreaterThanEqual(
                studentId, checkpointId, ISSUE_SEVERITIES, since);
        if (count < cfg.getWeaknessMinFeedback()) {
            return Optional.empty();
        }
        long sessions = feedbackRepo.countDistinctSessionsWithIssue(studentId, checkpointId, ISSUE_SEVERITIES, since);
        if (sessions < cfg.getWeaknessMinSessions()) {
            return Optional.empty();
        }
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("windowDays", cfg.getWeaknessWindowDays());
        evidence.put("issueFeedback", count);
        evidence.put("sessions", sessions);
        evidence.put("observedAt", now.toString());

        List<StudentMemory> existing = memoryRepo.findByStudentIdAndCheckpointIdAndKindAndStatus(
                studentId, checkpointId, MemoryKind.WEAKNESS, MemoryStatus.ACTIVE);
        if (!existing.isEmpty()) {
            StudentMemory m = existing.get(0);
            m.setLastConfirmedAt(now);
            m.setEvidence(merge(m.getEvidence(), "latest", evidence));
            return Optional.of(memoryRepo.save(m));
        }
        String cue = latestIssueCue(studentId, checkpointId);
        String content = "检查点 " + checkpointId + " 近 " + cfg.getWeaknessWindowDays() + " 天在 " + sessions
                + " 次课中出现 " + count + " 次问题反馈" + (cue == null ? "" : ",常见提示为「" + cue + "」");
        StudentMemory created = memoryRepo.save(StudentMemory.builder()
                .studentId(studentId)
                .kind(MemoryKind.WEAKNESS)
                .content(content)
                .actionType(blankToNull(actionType))
                .checkpointId(checkpointId)
                .importance(importanceOf(0.6))
                .status(MemoryStatus.ACTIVE)
                .source(MemorySource.SYSTEM)
                .evidence(merge(null, "induced", evidence))
                .occurredAt(now)
                .lastConfirmedAt(now)
                .build());
        log.info("归纳学情弱点 studentId={} checkpointId={} 反馈={} 录制={}", studentId, checkpointId, count, sessions);
        return Optional.of(created);
    }

    /**
     * 某检查点出现正反馈之后调用:最近若干次测量中达标占比足够高、且最近一次达标,
     * 把该检查点上的有效弱点记忆标记为已取代。
     *
     * <p>采集接口在提交之后调用,故开新事务。
     *
     * @return 被取代的记忆条数
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int supersedeIfResolved(UUID studentId, String checkpointId) {
        if (!enabled() || studentId == null || checkpointId == null || checkpointId.isBlank()) {
            return 0;
        }
        List<StudentMemory> active = memoryRepo.findByStudentIdAndCheckpointIdAndKindAndStatus(
                studentId, checkpointId, MemoryKind.WEAKNESS, MemoryStatus.ACTIVE);
        if (active.isEmpty()) {
            return 0;
        }
        AgentProperties.Memory.LongTerm cfg = props.getMemory().getLongTerm();
        int samples = Math.max(1, cfg.getResolveSamples());
        List<InstantFeedback> recent = feedbackRepo.findByStudentIdAndCheckpointIdOrderByOccurredAtDesc(
                studentId, checkpointId, PageRequest.of(0, samples));
        if (recent.size() < samples || recent.get(0).getSeverity() != FeedbackSeverity.POSITIVE) {
            return 0;
        }
        long positive = recent.stream().filter(f -> f.getSeverity() == FeedbackSeverity.POSITIVE).count();
        if ((double) positive / recent.size() < cfg.getResolvePositiveRatio()) {
            return 0;
        }
        OffsetDateTime now = now();
        List<Map<String, Object>> sample = new ArrayList<>();
        for (InstantFeedback f : recent) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("occurredAt", f.getOccurredAt() == null ? null : f.getOccurredAt().toString());
            e.put("severity", f.getSeverity() == null ? null : f.getSeverity().name());
            e.put("sessionId", f.getSessionId() == null ? null : f.getSessionId().toString());
            sample.add(e);
        }
        String reason = "最近 " + recent.size() + " 次测量中 " + positive + " 次达标";
        for (StudentMemory m : active) {
            m.setStatus(MemoryStatus.SUPERSEDED);
            m.setSupersededAt(now);
            m.setSupersededReason(reason);
            m.setEvidence(merge(m.getEvidence(), "resolvedBy", sample));
            memoryRepo.save(m);
        }
        log.info("学情弱点已纠正 studentId={} checkpointId={} {}", studentId, checkpointId, reason);
        return active.size();
    }

    // =====================================================================
    // 内部
    // =====================================================================

    private String latestIssueCue(UUID studentId, String checkpointId) {
        for (InstantFeedback f : feedbackRepo.findByStudentIdAndCheckpointIdOrderByOccurredAtDesc(
                studentId, checkpointId, PageRequest.of(0, 10))) {
            if (f.getSeverity() != FeedbackSeverity.POSITIVE && f.getCueText() != null && !f.getCueText().isBlank()) {
                return truncate(f.getCueText().strip(), 60);
            }
        }
        return null;
    }

    private static Map<String, Object> merge(Map<String, Object> base, String key, Object value) {
        Map<String, Object> out = base == null ? new LinkedHashMap<>() : new LinkedHashMap<>(base);
        out.put(key, value);
        return out;
    }

    private static BigDecimal importanceOf(Double v) {
        double d = v == null ? MemoryDecay.DEFAULT_IMPORTANCE : MemoryDecay.clamp(v);
        return BigDecimal.valueOf(d).setScale(3, RoundingMode.HALF_UP);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    static String label(MemoryKind k) {
        return switch (k) {
            case INJURY -> "伤病";
            case GOAL -> "目标";
            case PREFERENCE -> "偏好";
            case WEAKNESS -> "技术弱点";
            case NOTE -> "备注";
        };
    }

    static String sourceLabel(MemorySource s) {
        return switch (s) {
            case TEACHER -> "教师记录";
            case SYSTEM -> "系统根据测量归纳";
            case STUDENT -> "学生自述";
        };
    }
}
