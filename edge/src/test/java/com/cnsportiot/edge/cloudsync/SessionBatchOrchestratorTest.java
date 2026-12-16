package com.cnsportiot.edge.cloudsync;

import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.contracts.error.ErrorCode;
import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.cv.BatchProcessRunner;
import com.cnsportiot.edge.exception.EdgeErrorCode;
import com.cnsportiot.edge.realtime.EdgeEventPublisher;
import com.cnsportiot.edge.realtime.WsEventType;
import com.cnsportiot.edge.realtime.WsEvents;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.core.task.SyncTaskExecutor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 下课 → 批处理 → sessionProcessed 编排。用同步执行器让批处理内联跑,
 * 假 {@link BatchProcessRunner} 模拟退出码与交接文件产出,验证发信号选路与守卫。
 */
class SessionBatchOrchestratorTest {

    private static final UUID SID = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001");

    private EdgeProperties enabledProps(Path root) {
        EdgeProperties p = new EdgeProperties();
        p.setDataRoot(root.toString());
        p.getBatch().setEnabled(true);
        p.getBatch().setCommand(List.of("python", "run_session.py",
                "--session", "{sessionId}", "--raw", "{rawDir}", "--cloud", "{cloudDir}"));
        return p;
    }

    private SessionBatchOrchestrator orch(EdgeProperties p, EdgeEventPublisher events, BatchProcessRunner runner) {
        return new SessionBatchOrchestrator(p, events, runner, new SyncTaskExecutor());
    }

    private Path sessionDir(Path root) {
        return root.resolve("sessions").resolve(SID.toString());
    }

    /** 让假 runner 返回给定退出码,并可选择写出交接文件(模拟算法产出)。 */
    private void stubRunner(BatchProcessRunner runner, int exit, Path dir, boolean writeHandoff) {
        when(runner.run(anyList(), any(), anyMap(), any())).thenAnswer(inv -> {
            if (writeHandoff) {
                Files.createDirectories(dir.resolve("cloud"));
                Files.writeString(dir.resolve("cloud/ingest.json"), "{\"session\":{}}");
            }
            return exit;
        });
    }

    // ---- onSessionEnded(下课自动) ----

    @Test
    void onSessionEnded_disabled_noRunNoEmit(@TempDir Path root) {
        EdgeProperties p = new EdgeProperties();
        p.setDataRoot(root.toString());   // batch.enabled 默认 false
        EdgeEventPublisher events = mock(EdgeEventPublisher.class);
        BatchProcessRunner runner = mock(BatchProcessRunner.class);

        orch(p, events, runner).onSessionEnded(SID, sessionDir(root));

        verifyNoInteractions(runner, events);
    }

    @Test
    void onSessionEnded_enabledButNoCommand_noRunNoEmit(@TempDir Path root) {
        EdgeProperties p = new EdgeProperties();
        p.setDataRoot(root.toString());
        p.getBatch().setEnabled(true);   // 命令为空
        EdgeEventPublisher events = mock(EdgeEventPublisher.class);
        BatchProcessRunner runner = mock(BatchProcessRunner.class);

        orch(p, events, runner).onSessionEnded(SID, sessionDir(root));

        verifyNoInteractions(runner, events);
    }

    @Test
    void onSessionEnded_autoOnStopFalse_noRun(@TempDir Path root) {
        EdgeProperties p = enabledProps(root);
        p.getBatch().setAutoOnStop(false);
        EdgeEventPublisher events = mock(EdgeEventPublisher.class);
        BatchProcessRunner runner = mock(BatchProcessRunner.class);

        orch(p, events, runner).onSessionEnded(SID, sessionDir(root));

        verifyNoInteractions(runner, events);
    }

    @Test
    void onSessionEnded_success_emitsSessionProcessed(@TempDir Path root) {
        EdgeProperties p = enabledProps(root);
        Path dir = sessionDir(root);
        EdgeEventPublisher events = mock(EdgeEventPublisher.class);
        BatchProcessRunner runner = mock(BatchProcessRunner.class);
        stubRunner(runner, 0, dir, true);

        orch(p, events, runner).onSessionEnded(SID, dir);

        // 命令占位符已替换
        ArgumentCaptor<List<String>> cmdCap = captor();
        verify(runner).run(cmdCap.capture(), any(), anyMap(), any());
        assertThat(cmdCap.getValue()).contains(SID.toString())
                .anyMatch(a -> a.endsWith(SID + "/raw"))
                .anyMatch(a -> a.endsWith(SID + "/cloud"));

        // 发出 sessionProcessed,payload 带 sessionId + source=batch
        ArgumentCaptor<Object> payloadCap = ArgumentCaptor.forClass(Object.class);
        verify(events).publish(eq(WsEventType.SESSION_PROCESSED), payloadCap.capture());
        assertThat(payloadCap.getValue()).isInstanceOfSatisfying(WsEvents.SessionProcessed.class, sp -> {
            assertThat(sp.sessionId()).isEqualTo(SID);
            assertThat(sp.source()).isEqualTo("batch");
        });
    }

    @Test
    void onSessionEnded_nonZeroExit_noEmit(@TempDir Path root) {
        EdgeProperties p = enabledProps(root);
        Path dir = sessionDir(root);
        EdgeEventPublisher events = mock(EdgeEventPublisher.class);
        BatchProcessRunner runner = mock(BatchProcessRunner.class);
        stubRunner(runner, 3, dir, true);   // 有交接文件但退出码非 0

        orch(p, events, runner).onSessionEnded(SID, dir);

        verify(runner).run(anyList(), any(), anyMap(), any());
        verify(events, never()).publish(any(), any());
    }

    @Test
    void onSessionEnded_zeroExitButNoHandoff_noEmit(@TempDir Path root) {
        EdgeProperties p = enabledProps(root);
        Path dir = sessionDir(root);
        EdgeEventPublisher events = mock(EdgeEventPublisher.class);
        BatchProcessRunner runner = mock(BatchProcessRunner.class);
        stubRunner(runner, 0, dir, false);  // 退出 0 但没产出交接文件

        orch(p, events, runner).onSessionEnded(SID, dir);

        verify(events, never()).publish(any(), any());
    }

    @Test
    void onSessionEnded_runnerThrows_swallowedNoEmit(@TempDir Path root) {
        EdgeProperties p = enabledProps(root);
        Path dir = sessionDir(root);
        EdgeEventPublisher events = mock(EdgeEventPublisher.class);
        BatchProcessRunner runner = mock(BatchProcessRunner.class);
        when(runner.run(anyList(), any(), anyMap(), any()))
                .thenThrow(new IllegalStateException("批处理超时"));

        orch(p, events, runner).onSessionEnded(SID, dir);   // 不应抛出

        verify(events, never()).publish(any(), any());
    }

    // ---- triggerProcess(手动跑批处理) ----

    @Test
    void triggerProcess_disabled_throwsBatchUnavailable(@TempDir Path root) {
        EdgeProperties p = new EdgeProperties();
        p.setDataRoot(root.toString());
        SessionBatchOrchestrator o = orch(p, mock(EdgeEventPublisher.class), mock(BatchProcessRunner.class));

        assertThatThrownBy(() -> o.triggerProcess(SID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(EdgeErrorCode.BATCH_UNAVAILABLE));
    }

    @Test
    void triggerProcess_dirMissing_throwsNotFound(@TempDir Path root) {
        EdgeProperties p = enabledProps(root);   // 命令已配,但会话目录不存在
        SessionBatchOrchestrator o = orch(p, mock(EdgeEventPublisher.class), mock(BatchProcessRunner.class));

        assertThatThrownBy(() -> o.triggerProcess(SID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    @Test
    void triggerProcess_happy_runsAndEmits(@TempDir Path root) throws Exception {
        EdgeProperties p = enabledProps(root);
        Path dir = sessionDir(root);
        Files.createDirectories(dir);   // 目录存在
        EdgeEventPublisher events = mock(EdgeEventPublisher.class);
        BatchProcessRunner runner = mock(BatchProcessRunner.class);
        stubRunner(runner, 0, dir, true);

        orch(p, events, runner).triggerProcess(SID);

        verify(runner).run(anyList(), any(), anyMap(), any());
        verify(events).publish(eq(WsEventType.SESSION_PROCESSED), any());
    }

    // ---- triggerPublish(手动直接出云,不跑批处理) ----

    @Test
    void triggerPublish_handoffMissing_throws(@TempDir Path root) {
        EdgeProperties p = enabledProps(root);
        BatchProcessRunner runner = mock(BatchProcessRunner.class);
        SessionBatchOrchestrator o = orch(p, mock(EdgeEventPublisher.class), runner);

        assertThatThrownBy(() -> o.triggerPublish(SID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(EdgeErrorCode.HANDOFF_MISSING));
        verifyNoInteractions(runner);
    }

    @Test
    void triggerPublish_handoffPresent_emitsWithoutRunningBatch(@TempDir Path root) throws Exception {
        EdgeProperties p = enabledProps(root);
        Path dir = sessionDir(root);
        Files.createDirectories(dir.resolve("cloud"));
        Files.writeString(dir.resolve("cloud/ingest.json"), "{\"session\":{}}");
        EdgeEventPublisher events = mock(EdgeEventPublisher.class);
        BatchProcessRunner runner = mock(BatchProcessRunner.class);

        orch(p, events, runner).triggerPublish(SID);

        verifyNoInteractions(runner);   // 不跑批处理
        ArgumentCaptor<Object> payloadCap = ArgumentCaptor.forClass(Object.class);
        verify(events).publish(eq(WsEventType.SESSION_PROCESSED), payloadCap.capture());
        assertThat(payloadCap.getValue()).isInstanceOfSatisfying(WsEvents.SessionProcessed.class,
                sp -> assertThat(sp.source()).isEqualTo("manual-publish"));
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<List<String>> captor() {
        return ArgumentCaptor.forClass(List.class);
    }

    @Test
    void command_resolvesOwnershipPlaceholdersFromMeta(@TempDir Path root) throws Exception {
        EdgeProperties p = enabledProps(root);
        p.getBatch().setCommand(List.of("python", "run.py", "--lesson", "{lessonId}",
                "--occurrence", "{occurrenceKey}", "--recording", "{recordingKey}"));
        Path dir = sessionDir(root);
        Files.createDirectories(dir);
        UUID lesson = UUID.fromString("cccccccc-0000-0000-0000-000000000001");
        UUID occ = UUID.fromString("f22c1a5d-e1c5-5cc0-ae7c-715bc796fa89");
        Files.writeString(dir.resolve("meta.json"),
                "{\"sessionId\":\"" + SID + "\",\"lessonId\":\"" + lesson + "\",\"occurrenceId\":\"" + occ + "\"}");
        EdgeEventPublisher events = mock(EdgeEventPublisher.class);
        BatchProcessRunner runner = mock(BatchProcessRunner.class);
        stubRunner(runner, 0, dir, true);

        orch(p, events, runner).onSessionEnded(SID, dir);

        ArgumentCaptor<List<String>> cmdCap = captor();
        verify(runner).run(cmdCap.capture(), any(), anyMap(), any());
        assertThat(cmdCap.getValue()).containsExactly("python", "run.py", "--lesson", lesson.toString(),
                "--occurrence", "occ_" + occ, "--recording", "rec_" + SID);
    }

    // ---- 状态文件、输入清单、批量补跑、出云重试 ----

    private static final UUID LESSON = UUID.fromString("cccccccc-0000-0000-0000-000000000001");
    private static final UUID OCC = UUID.fromString("f22c1a5d-e1c5-5cc0-ae7c-715bc796fa89");
    private final tools.jackson.databind.ObjectMapper mapper = tools.jackson.databind.json.JsonMapper.builder().build();

    /** 建一段已下课的录制:meta.json + 两路录像(cam_01 因暂停有两段) */
    private Path endedSession(Path root, UUID id, String endedAt) throws Exception {
        Path dir = root.resolve("sessions").resolve(id.toString());
        Files.createDirectories(dir);
        for (String f : List.of("20261111080000_cam_01.mkv", "20261111083000_cam_01.mkv", "20261111080000_cam_02.mkv")) {
            Files.write(dir.resolve(f), new byte[16]);
        }
        Files.writeString(dir.resolve("meta.json"), """
                {"sessionId":"%s","lessonId":"%s","occurrenceId":"%s","occurrenceDate":"2026-11-11",
                 "startedAt":"2026-11-11T08:00:00+08:00","endedAt":"%s",
                 "segments":[
                  {"camId":"cam_01","fileName":"20261111083000_cam_01.mkv","startedAt":"2026-11-11T08:30:00+08:00","endedAt":"2026-11-11T08:45:00+08:00"},
                  {"camId":"cam_01","fileName":"20261111080000_cam_01.mkv","startedAt":"2026-11-11T08:00:00+08:00","endedAt":"2026-11-11T08:20:00+08:00"},
                  {"camId":"cam_02","fileName":"20261111080000_cam_02.mkv","startedAt":"2026-11-11T08:00:00+08:00","endedAt":"2026-11-11T08:45:00+08:00"},
                  {"camId":"cam_x","fileName":"../outside.mkv","startedAt":"2026-11-11T08:00:00+08:00","endedAt":null}
                 ]}
                """.formatted(id, LESSON, OCC, endedAt));
        return dir;
    }

    @Test
    void run_writesManifest_andResolvesManifestPlaceholder(@TempDir Path root) throws Exception {
        EdgeProperties p = enabledProps(root);
        p.getBatch().setCommand(List.of("python", "scripts/run_edge_session.py", "--manifest", "{manifest}"));
        p.getLive().setAlgoOutputsDir(root.resolve("algo/live").toString());
        Path dir = endedSession(root, SID, "2026-11-11T08:45:00+08:00");
        BatchProcessRunner runner = mock(BatchProcessRunner.class);
        stubRunner(runner, 0, dir, true);

        orch(p, mock(EdgeEventPublisher.class), runner).triggerProcess(SID);

        ArgumentCaptor<List<String>> cmdCap = captor();
        verify(runner).run(cmdCap.capture(), any(), anyMap(), any());
        Path manifest = Path.of(cmdCap.getValue().get(3));
        assertThat(manifest).isAbsolute().exists().endsWith(Path.of("batch", "input.json"));

        var m = mapper.readTree(Files.readString(manifest));
        assertThat(m.path("schema").asInt()).isEqualTo(1);
        assertThat(m.path("recordingId").asText()).isEqualTo(SID.toString());
        assertThat(m.path("lessonId").asText()).isEqualTo(LESSON.toString());
        assertThat(m.path("keys").path("occurrence").asText()).isEqualTo("occ_" + OCC);
        assertThat(m.path("keys").path("recording").asText()).isEqualTo("rec_" + SID);
        // 机位分段按开始时间排序;meta 里指向目录外的文件不会交给算法
        assertThat(m.path("cameras")).hasSize(2);
        var cam1 = m.path("cameras").get(0);
        assertThat(cam1.path("camId").asText()).isEqualTo("cam_01");
        assertThat(cam1.path("segments")).hasSize(2);
        assertThat(cam1.path("segments").get(0).path("fileName").asText()).isEqualTo("20261111080000_cam_01.mkv");
        assertThat(cam1.path("segments").get(0).path("exists").asBoolean()).isTrue();
        assertThat(Path.of(cam1.path("segments").get(0).path("file").asText())).isAbsolute();
        assertThat(m.path("live").path("gallerySession").asText()).isEqualTo(LESSON.toString());
        assertThat(m.path("live").path("occurrenceDir").asText()).endsWith("occ_" + OCC);
        assertThat(Path.of(m.path("output").path("handoff").asText())).endsWith(Path.of("cloud", "ingest.json"));
    }

    @Test
    void stateFile_tracksSuccess_failure_andAttempts(@TempDir Path root) throws Exception {
        EdgeProperties p = enabledProps(root);
        Path dir = endedSession(root, SID, "2026-11-11T08:45:00+08:00");
        BatchProcessRunner runner = mock(BatchProcessRunner.class);
        stubRunner(runner, 3, dir, false);
        SessionBatchOrchestrator o = orch(p, mock(EdgeEventPublisher.class), runner);

        var failed = o.triggerProcess(SID, false);
        assertThat(failed.state()).isEqualTo("FAILED");
        assertThat(failed.exitCode()).isEqualTo(3);
        assertThat(failed.attempts()).isEqualTo(1);
        assertThat(failed.trigger()).isEqualTo("manual");
        assertThat(failed.processable()).isTrue();          // 失败后可以再跑
        assertThat(failed.rawAvailable()).isTrue();

        stubRunner(runner, 0, dir, true);
        var ok = o.triggerProcess(SID, false);
        assertThat(ok.state()).isEqualTo("SUCCEEDED");
        assertThat(ok.attempts()).isEqualTo(2);
        assertThat(ok.handoff()).isTrue();
        assertThat(ok.processable()).isFalse();             // 已有交接文件,不再进入补跑
        assertThat(ok.published()).isNull();
    }

    @Test
    void rerun_failedRunKeepsPreviousHandoff_successfulRunReplacesIt(@TempDir Path root) throws Exception {
        EdgeProperties p = enabledProps(root);
        Path dir = endedSession(root, SID, "2026-11-11T08:45:00+08:00");
        Path handoff = dir.resolve("cloud/ingest.json");
        Files.createDirectories(handoff.getParent());
        Files.writeString(handoff, "{\"run\":1}");
        BatchProcessRunner runner = mock(BatchProcessRunner.class);
        EdgeEventPublisher events = mock(EdgeEventPublisher.class);
        SessionBatchOrchestrator o = orch(p, events, runner);

        // 重跑失败且留下了写了一半的交接文件:它被挪成 .failed,上一次的结果放回原位
        when(runner.run(anyList(), any(), anyMap(), any())).thenAnswer(inv -> {
            assertThat(handoff).doesNotExist();              // 运行期间看不到上一次的文件
            Files.writeString(handoff, "{\"run\":2}");
            return 5;
        });
        assertThat(o.triggerProcess(SID, false).state()).isEqualTo("FAILED");
        assertThat(Files.readString(handoff)).isEqualTo("{\"run\":1}");
        assertThat(Files.readString(dir.resolve("cloud/ingest.json.failed"))).isEqualTo("{\"run\":2}");
        verify(events, never()).publish(any(), any());

        // 重跑退出码 0 但没有写交接文件:同样算失败,上一次的结果保留
        doReturn(0).when(runner).run(anyList(), any(), anyMap(), any());
        assertThat(o.triggerProcess(SID, false).state()).isEqualTo("FAILED");
        assertThat(Files.readString(handoff)).isEqualTo("{\"run\":1}");

        // 重跑成功:以本次写出的为准,不留 .prev
        doAnswer(inv -> {
            Files.writeString(handoff, "{\"run\":3}");
            return 0;
        }).when(runner).run(anyList(), any(), anyMap(), any());
        assertThat(o.triggerProcess(SID, false).state()).isEqualTo("SUCCEEDED");
        assertThat(Files.readString(handoff)).isEqualTo("{\"run\":3}");
        assertThat(dir.resolve("cloud/ingest.json.prev")).doesNotExist();
        verify(events).publish(any(), any());
    }

    @Test
    void runnerException_recordedAsFailedWithMessage(@TempDir Path root) throws Exception {
        EdgeProperties p = enabledProps(root);
        endedSession(root, SID, "2026-11-11T08:45:00+08:00");
        BatchProcessRunner runner = mock(BatchProcessRunner.class);
        when(runner.run(anyList(), any(), anyMap(), any())).thenThrow(new IllegalStateException("批处理超时(PT30M),已强制结束"));

        var s = orch(p, mock(EdgeEventPublisher.class), runner).triggerProcess(SID, false);
        assertThat(s.state()).isEqualTo("FAILED");
        assertThat(s.message()).contains("超时");
    }

    @Test
    void staleRunningState_afterRestart_isReportedAsInterrupted(@TempDir Path root) throws Exception {
        EdgeProperties p = enabledProps(root);
        Path dir = endedSession(root, SID, "2026-11-11T08:45:00+08:00");
        Files.writeString(dir.resolve("batch.json"), "{\"state\":\"RUNNING\",\"attempts\":1,\"trigger\":\"auto\"}");

        var s = orch(p, mock(EdgeEventPublisher.class), mock(BatchProcessRunner.class)).status(SID);
        assertThat(s.state()).isEqualTo("INTERRUPTED");
        assertThat(s.processable()).isTrue();
    }

    @Test
    void processPending_queuesOldestFirst_skipsIneligible(@TempDir Path root) throws Exception {
        EdgeProperties p = enabledProps(root);
        UUID older = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000a");
        UUID newer = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000b");
        UUID third = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000c");
        UUID done = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000d");
        UUID exhausted = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000e");
        UUID cleaned = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000f");
        endedSession(root, newer, "2026-11-10T09:00:00+08:00");
        endedSession(root, older, "2026-11-09T09:00:00+08:00");
        endedSession(root, third, "2026-11-11T09:00:00+08:00");
        Path doneDir = endedSession(root, done, "2026-11-08T09:00:00+08:00");
        Files.createDirectories(doneDir.resolve("cloud"));
        Files.writeString(doneDir.resolve("cloud/ingest.json"), "{}");
        Path exDir = endedSession(root, exhausted, "2026-11-07T09:00:00+08:00");
        Files.writeString(exDir.resolve("batch.json"), "{\"state\":\"FAILED\",\"attempts\":3}");
        Path cleanedDir = endedSession(root, cleaned, "2026-11-06T09:00:00+08:00");
        try (var files = Files.list(cleanedDir)) {
            for (Path f : files.filter(x -> x.toString().endsWith(".mkv")).toList()) {
                Files.delete(f);
            }
        }
        BatchProcessRunner runner = mock(BatchProcessRunner.class);
        when(runner.run(anyList(), any(), anyMap(), any())).thenReturn(1);
        SessionBatchOrchestrator o = orch(p, mock(EdgeEventPublisher.class), runner);

        var r = o.processPending(2, false);

        assertThat(r.queued()).containsExactly(older, newer);
        assertThat(r.skipped()).extracting(k -> k.sessionId()).containsExactlyInAnyOrder(third, exhausted);
        var overview = o.overview(50);
        assertThat(overview.sessions()).hasSize(6);
        assertThat(overview.sessions().stream().filter(x -> x.sessionId().equals(cleaned)).findFirst().orElseThrow().note())
                .contains("录像文件已不存在");
    }

    @Test
    void manualAndBacklog_rejectedWhileRecording_unlessForced(@TempDir Path root) throws Exception {
        EdgeProperties p = enabledProps(root);
        Path dir = endedSession(root, SID, "2026-11-11T08:45:00+08:00");
        com.cnsportiot.edge.service.SessionService ss = mock(com.cnsportiot.edge.service.SessionService.class);
        com.cnsportiot.edge.dto.SessionDtos.SessionResponse rec = mock(com.cnsportiot.edge.dto.SessionDtos.SessionResponse.class);
        when(rec.state()).thenReturn(com.cnsportiot.edge.domain.enums.SessionState.RECORDING);
        when(ss.current()).thenReturn(rec);
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<com.cnsportiot.edge.service.SessionService> provider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(ss);
        BatchProcessRunner runner = mock(BatchProcessRunner.class);
        stubRunner(runner, 0, dir, true);
        SessionBatchOrchestrator o = new SessionBatchOrchestrator(p, mock(EdgeEventPublisher.class), runner,
                new SyncTaskExecutor(), mapper, provider, null);

        assertThatThrownBy(() -> o.triggerProcess(SID, false)).isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).errorCode()).isEqualTo(ErrorCode.STATE_CONFLICT));
        assertThatThrownBy(() -> o.processPending(5, false)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(runner);

        // 下课自动触发不受限;force 也可以
        assertThat(o.triggerProcess(SID, true).state()).isEqualTo("SUCCEEDED");
    }

    @Test
    void retryUnpublished_reEmitsOnlyForFailedOrNeverPublished_withinLimits(@TempDir Path root) throws Exception {
        EdgeProperties p = enabledProps(root);
        java.time.OffsetDateTime now = java.time.OffsetDateTime.now();
        UUID failed = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000a");
        UUID ok = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000b");
        UUID exhausted = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000c");
        UUID tooOld = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000d");
        UUID justTried = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000e");
        UUID noHandoff = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000f");
        String recent = now.minusHours(2).toString();
        String earlier = now.minusMinutes(30).toString();
        for (UUID id : List.of(failed, ok, exhausted, justTried)) {
            Path d = endedSession(root, id, recent);
            Files.createDirectories(d.resolve("cloud"));
            Files.writeString(d.resolve("cloud/ingest.json"), "{}");
        }
        Path old = endedSession(root, tooOld, now.minusDays(30).toString());
        Files.createDirectories(old.resolve("cloud"));
        Files.writeString(old.resolve("cloud/ingest.json"), "{}");
        endedSession(root, noHandoff, recent);
        Files.writeString(root.resolve("sessions/" + failed + "/cloud/published.json"),
                "{\"ok\":false,\"attempts\":2,\"publishedAt\":\"" + earlier + "\"}");
        Files.writeString(root.resolve("sessions/" + ok + "/cloud/published.json"),
                "{\"ok\":true,\"attempts\":1,\"publishedAt\":\"" + earlier + "\"}");
        Files.writeString(root.resolve("sessions/" + exhausted + "/cloud/published.json"),
                "{\"ok\":false,\"attempts\":12,\"publishedAt\":\"" + earlier + "\"}");
        Files.writeString(root.resolve("sessions/" + tooOld + "/cloud/published.json"),
                "{\"ok\":false,\"attempts\":1,\"publishedAt\":\"" + now.minusDays(29) + "\"}");
        Files.writeString(root.resolve("sessions/" + justTried + "/cloud/published.json"),
                "{\"ok\":false,\"attempts\":1,\"publishedAt\":\"" + now.minusSeconds(5) + "\"}");
        EdgeEventPublisher events = mock(EdgeEventPublisher.class);

        orch(p, events, mock(BatchProcessRunner.class)).retryUnpublished();

        ArgumentCaptor<Object> cap = ArgumentCaptor.forClass(Object.class);
        verify(events, times(1)).publish(eq(WsEventType.SESSION_PROCESSED), cap.capture());
        assertThat(cap.getValue()).isInstanceOfSatisfying(WsEvents.SessionProcessed.class, sp -> {
            assertThat(sp.sessionId()).isEqualTo(failed);
            assertThat(sp.source()).isEqualTo("retry-publish");
        });

        // 关掉自动重试
        p.getPublish().setRetryInterval(java.time.Duration.ZERO);
        EdgeEventPublisher quiet = mock(EdgeEventPublisher.class);
        orch(p, quiet, mock(BatchProcessRunner.class)).retryUnpublished();
        verifyNoInteractions(quiet);
    }
}
