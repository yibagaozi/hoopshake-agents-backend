package com.cnsportiot.edge.keyframe;

import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.controller.LiveKeyframeController;
import com.cnsportiot.edge.domain.enums.SessionState;
import com.cnsportiot.edge.dto.SessionDtos.SessionResponse;
import com.cnsportiot.edge.identity.IdentityBindingStore;
import com.cnsportiot.edge.realtime.EdgeEvent;
import com.cnsportiot.edge.realtime.EdgeEventPublisher;
import com.cnsportiot.edge.realtime.WsEventType;
import com.cnsportiot.edge.realtime.WsEvents.ActionKeyframes;
import com.cnsportiot.edge.realtime.WsEvents.Keyframe;
import com.cnsportiot.edge.rules.CheckpointProperties;
import com.cnsportiot.edge.rules.CheckpointRule;
import com.cnsportiot.edge.service.SessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** actionFinalized 带 keyframes → 转存图片、解析身份、套标注 → actionKeyframes */
class ActionKeyframesListenerTest {

    private static final UUID LESSON = UUID.fromString("cccccccc-0000-0000-0000-000000000001");
    private static final UUID REC = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001");
    private static final UUID STU = UUID.fromString("bbbbbbbb-0000-0000-0000-00000000000a");
    private static final UUID OCC = UUID.fromString("dddddddd-0000-0000-0000-000000000001");
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, 0x01, (byte) 0xFF, (byte) 0xD9};

    @TempDir
    Path root;
    private final ObjectMapper mapper = JsonMapper.builder().build();
    private KeyframeProperties props;
    private KeyframeStore store;
    private EdgeEventPublisher publisher;
    private SessionService sessionService;
    private IdentityBindingStore bindings;
    private ActionKeyframesListener listener;

    @BeforeEach
    void setUp() throws Exception {
        EdgeProperties edge = new EdgeProperties();
        edge.setDataRoot(root.resolve("data").toString());
        edge.getLive().setAlgoOutputsDir(root.resolve("algo").toString());
        Path kf = root.resolve("algo/occ_x/keyframes");
        Files.createDirectories(kf);
        Files.write(kf.resolve("stu_00-2000-load.jpg"), JPEG);
        Files.write(kf.resolve("stu_00-2000-release.jpg"), JPEG);

        props = new KeyframeProperties();
        store = new KeyframeStore(edge, props);
        bindings = new IdentityBindingStore(edge, mapper);
        bindings.bind(LESSON.toString(), "stu_00", null,
                new IdentityBindingStore.Binding("2021001", STU.toString(), "张三"));

        CheckpointRule elbow = new CheckpointRule();
        elbow.setId("ft.release.elbow");
        elbow.setActionType("free_throw");
        elbow.setPhase("release");
        elbow.setMetric("elbow_angle");
        elbow.setMin(160.0);
        elbow.setMax(180.0);
        elbow.setCheckpointLabel("出手肘伸展");
        CheckpointProperties rules = new CheckpointProperties();
        rules.setCheckpoints(List.of(elbow));

        // 只 mock 用到的访问器,不依赖 SessionResponse 的构造参数(其他增量包会给它追加字段)
        SessionResponse recording = mock(SessionResponse.class);
        when(recording.state()).thenReturn(SessionState.RECORDING);
        when(recording.sessionId()).thenReturn(REC);
        when(recording.lessonId()).thenReturn(LESSON);
        when(recording.occurrenceId()).thenReturn(OCC);
        sessionService = mock(SessionService.class);
        when(sessionService.current()).thenReturn(recording);
        publisher = mock(EdgeEventPublisher.class);
        listener = new ActionKeyframesListener(props, store, rules, bindings, sessionService, publisher, mapper);
    }

    private JsonNode event(String keyframesJson, boolean withActionId) {
        return event(keyframesJson, withActionId, "occ_" + OCC);
    }

    private JsonNode event(String keyframesJson, boolean withActionId, String echoedSession) {
        String json = """
                {"event":"action_finalized","session_id":"%s","student_id":"stu_00","global_id":null,
                 "action_type":"free_throw","start_ms":0.0,"end_ms":2800.0,"release_ms":2000.0,"made":true,
                 %s
                 "angles":[{"t_ms":2010.0,"shooting_elbow":150.0,"right_knee":null}]
                 %s}
                """.formatted(echoedSession, withActionId ? "\"action_id\":\"stu_00-2000\"," : "",
                keyframesJson == null ? "" : ",\"keyframes\":" + keyframesJson);
        return mapper.readTree(json);
    }

    private static final String TWO_FRAMES = """
            [
              {"kind":"release","label":"出手","t_ms":2000.0,"camera":"cam_03",
               "path":"occ_x/keyframes/stu_00-2000-release.jpg","width":360,"height":480,
               "keypoints":[%s],"angles":null,"shooting_hand":"right"},
              {"kind":"load","label":"蓄力","t_ms":1200.0,"camera":"cam_03",
               "path":"occ_x/keyframes/stu_00-2000-load.jpg","width":360,"height":480,
               "keypoints":null,"angles":{"right_knee":118.0,"left_knee":null}}
            ]
            """.formatted(String.join(",", java.util.Collections.nCopies(17, "[0.5,0.5,0.9]")));

    private ActionKeyframes published() {
        ArgumentCaptor<Object> cap = ArgumentCaptor.forClass(Object.class);
        verify(publisher).publish(eq(WsEventType.ACTION_KEYFRAMES), cap.capture());
        return (ActionKeyframes) cap.getValue();
    }

    @Test
    void publishesKeyframesWithIdentityUrlsAndHighlights() {
        listener.onEdgeEvent(new EdgeEvent(WsEventType.ACTION_FINALIZED, event(TWO_FRAMES, true)));

        ActionKeyframes a = published();
        assertThat(a.actionId()).isEqualTo("stu_00-2000");
        assertThat(a.sessionId()).isEqualTo(REC);
        assertThat(a.studentId()).isEqualTo(STU);
        assertThat(a.displayName()).isEqualTo("张三");
        assertThat(a.studentNo()).isEqualTo("2021001");
        assertThat(a.actionLabel()).isEqualTo("罚篮");
        assertThat(a.made()).isTrue();
        // 按时间先后:蓄力在前
        assertThat(a.keyframes()).extracting(Keyframe::kind).containsExactly("load", "release");
        for (Keyframe k : a.keyframes()) {
            assertThat(k.url()).startsWith("/local/live/keyframes/" + REC + "/stu_00-2000-" + k.kind() + "-");
        }
        Keyframe release = a.keyframes().get(1);
        assertThat(release.keypoints()).hasSize(17);
        // 关键帧没带关节角时,用事件 angles[] 里 60ms 内最近的一行
        assertThat(release.angles()).containsEntry("shooting_elbow", 150.0);
        assertThat(release.highlights()).singleElement().satisfies(h -> {
            assertThat(h.checkpointId()).isEqualTo("ft.release.elbow");
            assertThat(h.status()).isEqualTo("LOW");
        });
        assertThat(a.keyframes().get(0).keypoints()).isNull();
    }

    @Test
    void servedThroughController() {
        listener.onEdgeEvent(new EdgeEvent(WsEventType.ACTION_FINALIZED, event(TWO_FRAMES, true)));
        String url = published().keyframes().get(0).url();
        String[] parts = url.substring("/local/live/keyframes/".length()).split("/");

        var ok = new LiveKeyframeController(store).image(parts[0], parts[1]);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody()).isEqualTo(JPEG);
        assertThat(ok.getHeaders().getContentType()).hasToString("image/jpeg");
        assertThat(ok.getHeaders().getCacheControl()).contains("immutable");
        assertThat(new LiveKeyframeController(store).image(parts[0], "nope.jpg").getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void emptyKeyframes_stillPublished_soDisplayFallsBack() {
        listener.onEdgeEvent(new EdgeEvent(WsEventType.ACTION_FINALIZED, event("[]", true)));
        assertThat(published().keyframes()).isEmpty();
    }

    @Test
    void missingImage_isDropped_andActionIdFallsBack() throws Exception {
        Files.delete(root.resolve("algo/occ_x/keyframes/stu_00-2000-load.jpg"));
        listener.onEdgeEvent(new EdgeEvent(WsEventType.ACTION_FINALIZED, event(TWO_FRAMES, false)));
        ActionKeyframes a = published();
        assertThat(a.actionId()).isEqualTo("stu_00-2000");
        assertThat(a.keyframes()).extracting(Keyframe::kind).containsExactly("release");
    }

    @Test
    void oldAlgorithmWithoutKeyframes_disabledFeature_andOtherEvents_publishNothing() {
        listener.onEdgeEvent(new EdgeEvent(WsEventType.ACTION_FINALIZED, event(null, true)));
        listener.onEdgeEvent(new EdgeEvent(WsEventType.TIMELINE_GAP, event(TWO_FRAMES, true)));
        props.setEnabled(false);
        listener.onEdgeEvent(new EdgeEvent(WsEventType.ACTION_FINALIZED, event(TWO_FRAMES, true)));
        verify(publisher, never()).publish(any(), any());
    }

    @Test
    void foreignSession_shownButNotAttributed_andNotStoredInRecording() {
        // 上节课的推理进程没停:回显的课次不是当前课次
        listener.onEdgeEvent(new EdgeEvent(WsEventType.ACTION_FINALIZED,
                event(TWO_FRAMES, true, "occ_" + UUID.fromString("dddddddd-0000-0000-0000-000000000002"))));
        ActionKeyframes a = published();
        assertThat(a.studentId()).isNull();
        assertThat(a.displayName()).isEqualTo("stu_00");
        assertThat(a.sessionId()).isNull();
        assertThat(a.keyframes().get(0).url()).startsWith("/local/live/keyframes/live/");
    }

    @Test
    void notRecording_usesLiveBucket_andUnboundShowsLocalId() {
        SessionResponse idle = mock(SessionResponse.class);
        when(idle.state()).thenReturn(SessionState.IDLE);
        when(sessionService.current()).thenReturn(idle);
        bindings.clearSession();      // 没选课时按算法回显的会话名查绑定;当堂内存表清掉后即查不到

        listener.onEdgeEvent(new EdgeEvent(WsEventType.ACTION_FINALIZED, event(TWO_FRAMES, true)));

        ActionKeyframes a = published();
        assertThat(a.sessionId()).isNull();
        assertThat(a.displayName()).isEqualTo("stu_00");
        assertThat(a.studentId()).isNull();
        assertThat(a.keyframes().get(0).url()).startsWith("/local/live/keyframes/live/");
    }
}
