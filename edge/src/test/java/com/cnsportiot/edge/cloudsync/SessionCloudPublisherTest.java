package com.cnsportiot.edge.cloudsync;

import com.cnsportiot.edge.config.EdgeProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 会话结束出云:读交接文件 → 上传 motion → upsertSession + pushActionClips(统一走 HTTP)。 */
class SessionCloudPublisherTest {

    private static final UUID SID = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001");
    private static final UUID LESSON = UUID.fromString("cccccccc-0000-0000-0000-000000000001");
    private static final UUID STU = UUID.fromString("bbbbbbbb-0000-0000-0000-00000000000a");

    private final ObjectMapper mapper = JsonMapper.builder().build();

    private EdgeProperties props(Path root) {
        EdgeProperties p = new EdgeProperties();
        p.setDataRoot(root.toString());
        return p;
    }

    private SessionCloudPublisher pub(EdgeProperties p, ObjectStore store, CloudIngestClient cloud) {
        return new SessionCloudPublisher(p, store, cloud, mapper);
    }

    private Path writeSession(Path root) throws Exception {
        Path dir = root.resolve("sessions").resolve(SID.toString());
        Files.createDirectories(dir.resolve("cloud"));
        Files.createDirectories(dir.resolve("export"));
        Files.writeString(dir.resolve("export/motion.jsonl"), "{\"t\":0}\n{\"t\":33}\n");
        String ingest = """
                {
                  "session": {
                    "lessonId": "%s", "status": "SCORED",
                    "coordinateSystem": {"space": "court_world"},
                    "generatedAt": "2026-09-10T00:00:00Z",
                    "motionExportRelPath": "export/motion.jsonl"
                  },
                  "clips": [
                    {"studentId": "%s", "clipIndex": 0, "actionType": "free_throw",
                     "startMs": 4000.0, "endMs": 6000.0, "releaseMs": 5300.0,
                     "phases": [{"name": "release"}], "shotMade": true,
                     "score": {"release_angles": {"right_elbow": 165.0}, "angles_source": "triangulated_3d"},
                     "motionRange": {"start": 120, "end": 180}}
                  ],
                  "galleries": []
                }
                """.formatted(LESSON, STU);
        Files.writeString(dir.resolve("cloud/ingest.json"), ingest);
        return dir;
    }

    @Test
    @SuppressWarnings("unchecked")
    void publish_http_uploadsMotion_andPushesClipsWithMotionUriAndScore(@TempDir Path root) throws Exception {
        writeSession(root);
        ObjectStore store = mock(ObjectStore.class);
        when(store.put(any(), any(), any())).thenReturn(new ObjectStore.StoredObject("s3://hoopshake/m.jsonl", 42));
        CloudIngestClient cloud = mock(CloudIngestClient.class);

        pub(props(root), store, cloud).publish(SID);

        ArgumentCaptor<String> keyCap = ArgumentCaptor.forClass(String.class);
        verify(store).put(keyCap.capture(), any(), eq("application/x-ndjson"));
        assertThat(keyCap.getValue()).contains(SID.toString()).endsWith("motion.jsonl");

        ArgumentCaptor<Map<String, Object>> sessCap = ArgumentCaptor.forClass(Map.class);
        verify(cloud).reportSession(eq(SID), sessCap.capture());
        assertThat(sessCap.getValue()).containsEntry("status", "SCORED")
                .containsEntry("motionExportUri", "s3://hoopshake/m.jsonl")
                .containsEntry("lessonId", LESSON.toString());

        ArgumentCaptor<List<Map<String, Object>>> clipsCap = ArgumentCaptor.forClass(List.class);
        verify(cloud).pushActionClips(eq(SID), clipsCap.capture(), eq(true));   // 批处理片段替换直播片段
        Map<String, Object> it = clipsCap.getValue().get(0);
        assertThat(it).containsEntry("motionUri", "s3://hoopshake/m.jsonl").containsEntry("actionType", "free_throw");
        assertThat((Map<String, Object>) it.get("score")).containsKey("release_angles");
        verify(cloud, never()).registerGallery(any());
    }

    @Test
    void publish_writesResultMarker_okOnlyWhenEveryStepSucceeded(@TempDir Path root) throws Exception {
        Path dir = writeSession(root);
        ObjectStore store = mock(ObjectStore.class);
        when(store.put(any(), any(), any())).thenReturn(new ObjectStore.StoredObject("s3://hoopshake/m.jsonl", 42));
        CloudIngestClient cloud = mock(CloudIngestClient.class);

        pub(props(root), store, cloud).publish(SID);
        var ok = mapper.readTree(Files.readString(dir.resolve("cloud/published.json")));
        assertThat(ok.path("ok").asBoolean()).isTrue();
        assertThat(ok.path("clipCount").asInt()).isEqualTo(1);

        doThrow(new RuntimeException("503")).when(cloud).pushActionClips(any(), any(), anyBoolean());
        pub(props(root), store, cloud).publish(SID);
        var failed = mapper.readTree(Files.readString(dir.resolve("cloud/published.json")));
        assertThat(failed.path("ok").asBoolean()).isFalse();
        assertThat(failed.path("clips").asBoolean()).isFalse();
        assertThat(failed.path("session").asBoolean()).isTrue();
    }

    @Test
    void publish_motionUploadFailure_markedNotOk(@TempDir Path root) throws Exception {
        Path dir = writeSession(root);
        ObjectStore store = mock(ObjectStore.class);
        when(store.put(any(), any(), any())).thenThrow(new RuntimeException("minio down"));
        CloudIngestClient cloud = mock(CloudIngestClient.class);

        pub(props(root), store, cloud).publish(SID);

        var r = mapper.readTree(Files.readString(dir.resolve("cloud/published.json")));
        assertThat(r.path("ok").asBoolean()).isFalse();
        assertThat(r.path("motion").asBoolean()).isFalse();
    }

    @Test
    void publish_missingHandoff_noCloudCalls(@TempDir Path root) {
        ObjectStore store = mock(ObjectStore.class);
        CloudIngestClient cloud = mock(CloudIngestClient.class);
        pub(props(root), store, cloud).publish(SID);
        verifyNoInteractions(store, cloud);
    }

    @Test
    void publish_disabled_noop(@TempDir Path root) throws Exception {
        writeSession(root);
        EdgeProperties p = props(root);
        p.getPublish().setEnabled(false);
        ObjectStore store = mock(ObjectStore.class);
        CloudIngestClient cloud = mock(CloudIngestClient.class);
        pub(p, store, cloud).publish(SID);
        verifyNoInteractions(store, cloud);
    }

    @Test
    void publish_galleryRegisteredWithPlaceholderUri_countsAsFailed(@TempDir Path root) throws Exception {
        Path dir = writeSession(root);
        String ingest = Files.readString(dir.resolve("cloud/ingest.json")).replace("\"galleries\": []",
                "\"galleries\": [{\"studentId\": \"" + STU + "\", \"version\": 1, \"faceModel\": \"arcface\"}]");
        Files.writeString(dir.resolve("cloud/ingest.json"), ingest);
        ObjectStore store = mock(ObjectStore.class);
        when(store.put(any(), any(), any())).thenReturn(new ObjectStore.StoredObject("s3://hoopshake/m.jsonl", 42));
        CloudIngestClient cloud = mock(CloudIngestClient.class);

        pub(props(root), store, cloud).publish(SID);

        verify(cloud).registerGallery(any());
        var r = mapper.readTree(Files.readString(dir.resolve("cloud/published.json")));
        assertThat(r.path("galleriesFailed").asInt()).isEqualTo(1);
        assertThat(r.path("galleriesOk").asInt()).isZero();
        assertThat(r.path("ok").asBoolean()).isFalse();
    }

    // ---- 归属以 meta.json 为准 ----

    private static final UUID OCC = UUID.fromString("f22c1a5d-e1c5-5cc0-ae7c-715bc796fa89");

    private void writeMeta(Path dir, UUID lessonId) throws Exception {
        Files.writeString(dir.resolve("meta.json"), """
                {"sessionId": "%s", "lessonId": "%s", "occurrenceId": "%s",
                 "occurrenceDate": "2026-10-14", "startedAt": "2026-10-14T16:00:05+08:00"}
                """.formatted(SID, lessonId, OCC));
    }

    @Test
    @SuppressWarnings("unchecked")
    void publish_metaIsAuthoritative_andCarriesOccurrence(@TempDir Path root) throws Exception {
        Path dir = writeSession(root);
        UUID metaLesson = UUID.fromString("cccccccc-0000-0000-0000-000000000002");   // 与交接文件里的不同
        writeMeta(dir, metaLesson);
        CloudIngestClient cloud = mock(CloudIngestClient.class);

        pub(props(root), mock(ObjectStore.class), cloud).publish(SID);

        ArgumentCaptor<Map<String, Object>> cap = ArgumentCaptor.forClass(Map.class);
        verify(cloud).reportSession(eq(SID), cap.capture());
        assertThat(cap.getValue()).containsEntry("lessonId", metaLesson.toString())
                .containsEntry("occurrenceId", OCC.toString())
                .containsEntry("occurrenceDate", "2026-10-14")
                .containsKey("recordedAt");
    }

    @Test
    @SuppressWarnings("unchecked")
    void publish_handoffLessonIdThatIsTheRecordingId_isDropped(@TempDir Path root) throws Exception {
        Path dir = writeSession(root);
        Files.writeString(dir.resolve("cloud/ingest.json"),
                Files.readString(dir.resolve("cloud/ingest.json")).replace(LESSON.toString(), SID.toString()));
        CloudIngestClient cloud = mock(CloudIngestClient.class);

        pub(props(root), mock(ObjectStore.class), cloud).publish(SID);

        ArgumentCaptor<Map<String, Object>> cap = ArgumentCaptor.forClass(Map.class);
        verify(cloud).reportSession(eq(SID), cap.capture());
        assertThat(cap.getValue()).doesNotContainKey("lessonId");
    }

    @Test
    void publish_countsAttempts_andRecordsUnparsableHandoff(@TempDir Path root) throws Exception {
        Path dir = writeSession(root);
        ObjectStore store = mock(ObjectStore.class);
        when(store.put(any(), any(), any())).thenReturn(new ObjectStore.StoredObject("s3://hoopshake/m.jsonl", 42));
        CloudIngestClient cloud = mock(CloudIngestClient.class);

        pub(props(root), store, cloud).publish(SID);
        pub(props(root), store, cloud).publish(SID);
        assertThat(mapper.readTree(Files.readString(dir.resolve("cloud/published.json"))).path("attempts").asInt())
                .isEqualTo(2);

        // 交接文件坏了:也要留下结果并计数,自动重试才有上限
        Files.writeString(dir.resolve("cloud/ingest.json"), "{not json");
        pub(props(root), store, cloud).publish(SID);
        var r = mapper.readTree(Files.readString(dir.resolve("cloud/published.json")));
        assertThat(r.path("ok").asBoolean()).isFalse();
        assertThat(r.path("attempts").asInt()).isEqualTo(3);
        assertThat(r.path("error").asText()).contains("解析失败");
    }

    @Test
    void publish_canKeepLiveClips_whenReplaceDisabled(@TempDir Path root) throws Exception {
        writeSession(root);
        EdgeProperties p = props(root);
        p.getPublish().setReplaceLiveClips(false);
        ObjectStore store = mock(ObjectStore.class);
        when(store.put(any(), any(), any())).thenReturn(new ObjectStore.StoredObject("s3://hoopshake/m.jsonl", 42));
        CloudIngestClient cloud = mock(CloudIngestClient.class);

        pub(p, store, cloud).publish(SID);

        verify(cloud).pushActionClips(eq(SID), any(), eq(false));
    }
}
