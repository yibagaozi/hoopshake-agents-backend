package com.cnsportiot.edge.cloudsync;

import com.cnsportiot.contracts.enums.FeedbackSeverity;
import com.cnsportiot.contracts.id.OccurrenceIds;
import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.domain.enums.SessionState;
import com.cnsportiot.edge.dto.SessionDtos.SessionResponse;
import com.cnsportiot.edge.identity.IdentityBindingStore;
import com.cnsportiot.edge.identity.IdentityBindingStore.Binding;
import com.cnsportiot.edge.realtime.EdgeEvent;
import com.cnsportiot.edge.realtime.EdgeEventPublisher;
import com.cnsportiot.edge.realtime.WsEventType;
import com.cnsportiot.edge.rules.CheckpointProperties;
import com.cnsportiot.edge.rules.FeedbackForwarder;
import com.cnsportiot.edge.rules.RealtimeRuleEngine;
import com.cnsportiot.edge.rules.RuleHit;
import com.cnsportiot.edge.service.SessionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.core.task.SyncTaskExecutor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 直播动作接线:action_finalized(snake_case)→ 身份绑定 → 大屏 + 规则出 cue + 落库(带 release_angles)。 */
class LiveActionListenerTest {

    private static final UUID SID = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001");
    private static final UUID STU = UUID.fromString("bbbbbbbb-0000-0000-0000-00000000000a");

    private final ObjectMapper mapper = JsonMapper.builder().build();

    private EdgeProperties props(Path root) {
        EdgeProperties p = new EdgeProperties();
        p.setDataRoot(root.toString());
        return p;
    }

    private SessionResponse recording() {
        return new SessionResponse(SID, null, SessionState.RECORDING, "dir", null, null, List.of(), List.of(),
                null, null);
    }

    private static final UUID LESSON = UUID.fromString("cccccccc-0000-0000-0000-000000000001");
    private static final LocalDate DAY = LocalDate.of(2026, 10, 14);
    private static final UUID OCC = OccurrenceIds.of(LESSON, DAY);

    /** 周期课上课中:有课程、有课次 */
    private SessionResponse recordingLesson() {
        return new SessionResponse(SID, LESSON, SessionState.RECORDING, "dir", null, null, List.of(), List.of(),
                OCC, DAY);
    }

    private Map<String, Object> payload(String algoSession) {
        Map<String, Object> m = payload();
        m.put("session_id", algoSession);
        return m;
    }

    private Map<String, Object> payload() {
        Map<String, Object> identity = new LinkedHashMap<>();
        identity.put("confidence", "high");
        identity.put("source", "face_gallery");
        Map<String, Object> phase = new LinkedHashMap<>();
        phase.put("name", "release");
        phase.put("start_ms", 2400.0);
        phase.put("end_ms", 2600.0);
        Map<String, Object> angle = new LinkedHashMap<>();
        angle.put("t_ms", 2500.0);
        angle.put("shooting_elbow", 150.0);
        angle.put("right_knee", 120.0);
        angle.put("left_knee", 118.0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("session_id", "live_x");
        m.put("student_id", "stu_00");
        m.put("global_id", "stu_global_03");
        m.put("action_type", "free_throw");
        m.put("start_ms", 1000.0);
        m.put("end_ms", 3000.0);
        m.put("release_ms", 2500.0);
        m.put("made", true);
        m.put("confidence", 0.8);
        m.put("identity", identity);
        m.put("phases", List.of(phase));
        m.put("angles", List.of(angle));
        return m;
    }

    private RuleHit elbowLowHit() {
        return new RuleHit("ev1", STU, "张三", "2021001", "free_throw",
                "ft.release.elbow", "出手肘伸展", FeedbackSeverity.MAJOR, false,
                "出手时肘没伸直,向上送到位", "elbow_angle", 150.0, 0.8, "cam_03", 2500.0, OffsetDateTime.now());
    }

    @Test
    @SuppressWarnings("unchecked")
    void actionFinalized_resolvesIdentity_showsFocus_emitsCue_persistsClip(@TempDir Path root) {
        EdgeProperties p = props(root);
        EdgeEventPublisher pub = mock(EdgeEventPublisher.class);
        SessionService ss = mock(SessionService.class);
        when(ss.current()).thenReturn(recording());
        RealtimeRuleEngine engine = mock(RealtimeRuleEngine.class);
        when(engine.evaluate(any())).thenReturn(List.of(elbowLowHit()));
        FeedbackForwarder forwarder = mock(FeedbackForwarder.class);
        CloudIngestClient cloud = mock(CloudIngestClient.class);

        IdentityBindingStore bindings = new IdentityBindingStore(p, mapper);
        bindings.load();
        bindings.bind("stu_00", null, new Binding("2021001", STU.toString(), "张三"));

        LiveActionListener listener = new LiveActionListener(
                pub, bindings, ss, engine, new CheckpointProperties(), forwarder, cloud,
                new SyncTaskExecutor(), p, mapper);

        listener.onEdgeEvent(new EdgeEvent(WsEventType.ACTION_FINALIZED, payload()));

        // 大屏聚焦 + 由命中产出的 cue
        verify(pub).publish(eq(WsEventType.ACTION_FOCUS), any());
        verify(pub).publish(eq(WsEventType.CUE), any());
        verify(forwarder).enqueue(eq(SID), any(RuleHit.class));

        // 落库:studentNo + studentId + score.release_angles
        ArgumentCaptor<List<Map<String, Object>>> cap = ArgumentCaptor.forClass(List.class);
        verify(cloud).pushActionClips(eq(SID), cap.capture());
        Map<String, Object> clip = cap.getValue().get(0);
        assertThat(clip).containsEntry("studentNo", "2021001")
                .containsEntry("actionType", "free_throw")
                .containsEntry("shotMade", true)
                .containsEntry("clipIndex", 0);
        Map<String, Object> score = (Map<String, Object>) clip.get("score");
        assertThat(score).containsEntry("angles_source", "live_2d");
        Map<String, Object> release = (Map<String, Object>) score.get("release_angles");
        assertThat(release).containsKeys("shooting_elbow", "right_knee");
    }

    @Test
    void unboundIdentity_promptsEnrollOnce_debounced_andNoPersist(@TempDir Path root) {
        EdgeProperties p = props(root);
        EdgeEventPublisher pub = mock(EdgeEventPublisher.class);
        SessionService ss = mock(SessionService.class);
        when(ss.current()).thenReturn(recording());
        RealtimeRuleEngine engine = mock(RealtimeRuleEngine.class);
        when(engine.evaluate(any())).thenReturn(List.of());
        CloudIngestClient cloud = mock(CloudIngestClient.class);

        IdentityBindingStore bindings = new IdentityBindingStore(p, mapper);
        bindings.load();   // 空:该人脸没绑过学号

        LiveActionListener listener = new LiveActionListener(
                pub, bindings, ss, engine, new CheckpointProperties(),
                mock(FeedbackForwarder.class), cloud, new SyncTaskExecutor(), p, mapper);

        listener.onEdgeEvent(new EdgeEvent(WsEventType.ACTION_FINALIZED, payload()));
        listener.onEdgeEvent(new EdgeEvent(WsEventType.ACTION_FINALIZED, payload()));  // 同一身份 → 去抖

        verify(pub, times(1)).publish(eq(WsEventType.ENROLL_NEEDED), any());  // 只提醒一次
        verify(pub, times(2)).publish(eq(WsEventType.ACTION_FOCUS), any());   // 大屏每次仍聚焦
        verify(cloud, never()).pushActionClips(any(), anyList());              // 未绑定不落库
    }

    @Test
    void actionFinalized_noSession_showsFocus_butNoPersist(@TempDir Path root) {
        EdgeProperties p = props(root);
        EdgeEventPublisher pub = mock(EdgeEventPublisher.class);
        SessionService ss = mock(SessionService.class);
        when(ss.current()).thenReturn(SessionResponse.idle());
        RealtimeRuleEngine engine = mock(RealtimeRuleEngine.class);
        when(engine.evaluate(any())).thenReturn(List.of());
        CloudIngestClient cloud = mock(CloudIngestClient.class);

        IdentityBindingStore bindings = new IdentityBindingStore(p, mapper);
        bindings.load();
        bindings.bind("stu_00", null, new Binding("2021001", STU.toString(), "张三"));

        LiveActionListener listener = new LiveActionListener(
                pub, bindings, ss, engine, new CheckpointProperties(),
                mock(FeedbackForwarder.class), cloud, new SyncTaskExecutor(), p, mapper);

        listener.onEdgeEvent(new EdgeEvent(WsEventType.ACTION_FINALIZED, payload()));

        verify(pub).publish(eq(WsEventType.ACTION_FOCUS), any());
        verify(cloud, never()).pushActionClips(any(), anyList());
    }

    // ---- 课次作用域 ----

    private LiveActionListener listener(EdgeProperties p, EdgeEventPublisher pub, SessionService ss,
                                        IdentityBindingStore bindings, CloudIngestClient cloud) {
        RealtimeRuleEngine engine = mock(RealtimeRuleEngine.class);
        when(engine.evaluate(any())).thenReturn(List.of());
        return new LiveActionListener(pub, bindings, ss, engine, new CheckpointProperties(),
                mock(FeedbackForwarder.class), cloud, new SyncTaskExecutor(), p, mapper);
    }

    // 算法 --session 是课次键,绑定仍按课程查:注册时按课程存的 stu_00 能对上
    @Test
    void occurrenceScopedEvent_resolvesLessonBinding_andPersists(@TempDir Path root) {
        EdgeProperties p = props(root);
        EdgeEventPublisher pub = mock(EdgeEventPublisher.class);
        SessionService ss = mock(SessionService.class);
        when(ss.current()).thenReturn(recordingLesson());
        CloudIngestClient cloud = mock(CloudIngestClient.class);
        IdentityBindingStore bindings = new IdentityBindingStore(p, mapper);
        bindings.load();
        bindings.bind(LESSON.toString(), "stu_00", null, new Binding("2021001", STU.toString(), "张三"));
        bindings.clearSession();                               // 模拟 edge 重启:当堂内存表为空,只剩按课程持久的绑定

        listener(p, pub, ss, bindings, cloud).onEdgeEvent(
                new EdgeEvent(WsEventType.ACTION_FINALIZED, payload("occ_" + OCC)));

        verify(cloud).pushActionClips(eq(SID), anyList());
        verify(pub, never()).publish(eq(WsEventType.ENROLL_NEEDED), any());
    }

    // 上节课没停掉的进程推来的事件:只上屏,不归属、不落库
    @Test
    void eventFromAnotherOccurrence_isShownButNotAttributed(@TempDir Path root) {
        EdgeProperties p = props(root);
        EdgeEventPublisher pub = mock(EdgeEventPublisher.class);
        SessionService ss = mock(SessionService.class);
        when(ss.current()).thenReturn(recordingLesson());
        CloudIngestClient cloud = mock(CloudIngestClient.class);
        IdentityBindingStore bindings = new IdentityBindingStore(p, mapper);
        bindings.load();
        bindings.bind(LESSON.toString(), "stu_00", null, new Binding("2021001", STU.toString(), "张三"));
        UUID lastWeek = OccurrenceIds.of(LESSON, DAY.minusWeeks(1));

        listener(p, pub, ss, bindings, cloud).onEdgeEvent(
                new EdgeEvent(WsEventType.ACTION_FINALIZED, payload("occ_" + lastWeek)));

        verify(pub).publish(eq(WsEventType.ACTION_FOCUS), any());
        verify(pub, never()).publish(eq(WsEventType.ENROLL_NEEDED), any());
        verify(cloud, never()).pushActionClips(any(), anyList());
    }

    @Test
    void scopeOf_coversTypedLegacyAndDevSessions() {
        SessionResponse cur = recordingLesson();
        // 课次键:与当前课次一致才算本课
        assertThat(LiveActionListener.scopeOf("occ_" + OCC, cur))
                .isEqualTo(new LiveActionListener.Scope(LESSON.toString(), false, "occ_" + OCC));
        assertThat(LiveActionListener.scopeOf("occ_" + UUID.randomUUID(), cur).foreign()).isTrue();
        // 把录制键当成会话传给了算法:与当前录制一致时接受,绑定仍按课程
        assertThat(LiveActionListener.scopeOf("rec_" + SID, cur).bindKey()).isEqualTo(LESSON.toString());
        assertThat(LiveActionListener.scopeOf("rec_" + UUID.randomUUID(), cur).foreign()).isTrue();
        // 旧命令行:--session 是课程 id
        assertThat(LiveActionListener.scopeOf(LESSON.toString(), cur).foreign()).isFalse();
        assertThat(LiveActionListener.scopeOf(UUID.randomUUID().toString(), cur).foreign()).isTrue();
        // 回显缺失、开发用会话名:不核对
        assertThat(LiveActionListener.scopeOf(null, cur).bindKey()).isEqualTo(LESSON.toString());
        assertThat(LiveActionListener.scopeOf("live", SessionResponse.idle()).bindKey()).isEqualTo("live");
        // 已选课未开录:课次未定,不核对
        assertThat(LiveActionListener.scopeOf("occ_" + OCC, SessionResponse.ready(LESSON)).foreign()).isFalse();
    }
}
