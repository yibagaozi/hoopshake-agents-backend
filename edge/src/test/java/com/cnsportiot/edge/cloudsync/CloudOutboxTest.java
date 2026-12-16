package com.cnsportiot.edge.cloudsync;

import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.edge.cloudsync.CloudOutbox.Kind;
import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.exception.EdgeErrorCode;
import com.cnsportiot.edge.telemetry.TelemetryCollector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.core.task.SyncTaskExecutor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 课堂事件待发队列:先落盘、按序投递、失败重试、重启续传、坏数据隔离 */
class CloudOutboxTest {

    private static final UUID S1 = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001");
    private static final UUID S2 = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000002");

    @TempDir
    Path root;
    private final ObjectMapper mapper = JsonMapper.builder().build();
    private EdgeProperties props;
    private CloudIngestClient cloud;
    private MutableClock clock;
    private CloudOutbox outbox;

    /** 可拨动的时钟 */
    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-11-11T08:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    @BeforeEach
    void setUp() {
        props = new EdgeProperties();
        props.setDataRoot(root.toString());
        cloud = mock(CloudIngestClient.class);
        clock = new MutableClock();
        outbox = newOutbox();
    }

    private CloudOutbox newOutbox() {
        CloudOutbox o = new CloudOutbox(props, cloud, mapper, new SyncTaskExecutor(), new TelemetryCollector(props));
        o.setClock(clock);
        return o;
    }

    private static Map<String, Object> clip(int index) {
        return Map.of("clipIndex", index, "actionType", "free_throw", "studentNo", "2021001");
    }

    private long files(Kind kind) throws Exception {
        Path dir = root.resolve("outbox").resolve(kind.name());
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.toString().endsWith(".json")).count();
        }
    }

    @Test
    void submit_onlyWritesDisk_flushDeliversInOrder_sessionFirst() throws Exception {
        outbox.submit(Kind.ACTION_CLIP, S1, clip(0));
        outbox.submit(Kind.FEEDBACK, S1, Map.of("eventId", "e1"));
        outbox.submit(Kind.SESSION, S1, Map.of("status", "CREATED"));
        verifyNoInteractions(cloud);
        assertThat(outbox.stats().pending()).isEqualTo(3);
        assertThat(files(Kind.ACTION_CLIP)).isEqualTo(1);

        outbox.flush();

        InOrder order = inOrder(cloud);
        order.verify(cloud).reportSession(eq(S1), eq(Map.of("status", "CREATED")));
        order.verify(cloud).pushActionClips(eq(S1), eq(List.of(clip(0))));
        order.verify(cloud).pushFeedback(eq(S1), eq(List.of(Map.of("eventId", "e1"))));
        assertThat(outbox.stats().pending()).isZero();
        assertThat(outbox.stats().delivered()).isEqualTo(3);
        assertThat(files(Kind.ACTION_CLIP) + files(Kind.FEEDBACK) + files(Kind.SESSION)).isZero();
    }

    @Test
    void batchesBySession_preservingOrder() {
        outbox.submit(Kind.ACTION_CLIP, S1, clip(0));
        clock.advance(Duration.ofMillis(5));
        outbox.submit(Kind.ACTION_CLIP, S1, clip(1));
        clock.advance(Duration.ofMillis(5));
        outbox.submit(Kind.ACTION_CLIP, S2, clip(0));

        outbox.flush();

        verify(cloud).pushActionClips(S1, List.of(clip(0), clip(1)));
        verify(cloud).pushActionClips(S2, List.of(clip(0)));
    }

    @Test
    void cloudUnreachable_keepsItems_backsOff_thenDeliversAfterRecovery() throws Exception {
        doThrow(new BusinessException(EdgeErrorCode.CLOUD_UNREACHABLE, "offline"))
                .when(cloud).pushActionClips(any(), anyList());
        outbox.submit(Kind.ACTION_CLIP, S1, clip(0));
        outbox.submit(Kind.FEEDBACK, S1, Map.of("eventId", "e1"));

        outbox.flush();
        assertThat(outbox.stats().pending()).isEqualTo(2);
        assertThat(outbox.stats().consecutiveFailures()).isEqualTo(1);
        assertThat(outbox.stats().lastError()).contains("offline");
        verify(cloud, never()).pushFeedback(any(), anyList());   // 云端不可达时后面的种类不再尝试

        // 退避期内不重试
        outbox.flush();
        verify(cloud, times(1)).pushActionClips(any(), anyList());

        // 网络恢复,过了退避期
        doNothing().when(cloud).pushActionClips(any(), anyList());
        clock.advance(Duration.ofSeconds(3));
        outbox.flush();
        assertThat(outbox.stats().pending()).isZero();
        assertThat(outbox.stats().consecutiveFailures()).isZero();
        verify(cloud).pushFeedback(eq(S1), anyList());
        assertThat(files(Kind.ACTION_CLIP)).isZero();
    }

    @Test
    void survivesRestart_pendingFilesAreDeliveredByNewInstance() {
        doThrow(new BusinessException(EdgeErrorCode.CLOUD_UNREACHABLE, "offline"))
                .when(cloud).reportSession(any(), any());
        outbox.submit(Kind.SESSION, S1, Map.of("status", "CREATED"));
        outbox.flush();

        // 场边程序重启:新的实例从磁盘接着投递
        doNothing().when(cloud).reportSession(any(), any());
        CloudOutbox restarted = newOutbox();
        assertThat(restarted.stats().pending()).isEqualTo(1);
        restarted.flush();
        verify(cloud, times(2)).reportSession(eq(S1), eq(Map.of("status", "CREATED")));
        assertThat(restarted.stats().pending()).isZero();
    }

    @Test
    void rejectedBatch_isRetriedItemByItem_onlyBadItemGoesToDead() throws Exception {
        // 整批与坏的那一条被云端拒绝(400),好的那条单发成功
        doThrow(new BusinessException(EdgeErrorCode.CLOUD_REJECTED, "HTTP 400"))
                .when(cloud).pushActionClips(eq(S1), eq(List.of(clip(0), clip(1))));
        doThrow(new BusinessException(EdgeErrorCode.CLOUD_REJECTED, "HTTP 400"))
                .when(cloud).pushActionClips(eq(S1), eq(List.of(clip(1))));
        outbox.submit(Kind.ACTION_CLIP, S1, clip(0));
        clock.advance(Duration.ofMillis(5));
        outbox.submit(Kind.ACTION_CLIP, S1, clip(1));

        outbox.flush();

        verify(cloud).pushActionClips(S1, List.of(clip(0)));
        CloudOutbox.Stats st = outbox.stats();
        assertThat(st.pending()).isZero();
        assertThat(st.delivered()).isEqualTo(1);
        assertThat(st.dead()).isEqualTo(1);
        assertThat(st.consecutiveFailures()).isZero();   // 被拒不算云端不可达,不触发退避
        try (Stream<Path> s = Files.list(root.resolve("outbox/dead/ACTION_CLIP"))) {
            assertThat(s.count()).isEqualTo(1);
        }
    }

    @Test
    void expiredItems_areDropped_notSent() {
        outbox.submit(Kind.FEEDBACK, null, Map.of("eventId", "old"));
        clock.advance(Duration.ofDays(8));
        outbox.submit(Kind.FEEDBACK, null, Map.of("eventId", "new"));

        outbox.flush();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, Object>>> cap = ArgumentCaptor.forClass(List.class);
        verify(cloud).pushFeedback(eq(null), cap.capture());   // 即时反馈允许没有录制
        assertThat(cap.getValue()).containsExactly(Map.of("eventId", "new"));
        assertThat(outbox.stats().dropped()).isEqualTo(1);
    }

    @Test
    void queueFull_dropsOldest() throws Exception {
        props.getOutbox().setMaxItems(2);
        outbox.submit(Kind.FEEDBACK, S1, Map.of("eventId", "e1"));
        clock.advance(Duration.ofMillis(5));
        outbox.submit(Kind.FEEDBACK, S1, Map.of("eventId", "e2"));
        clock.advance(Duration.ofMillis(5));
        outbox.submit(Kind.FEEDBACK, S1, Map.of("eventId", "e3"));

        assertThat(outbox.stats().pending()).isEqualTo(2);
        outbox.flush();
        verify(cloud).pushFeedback(S1, List.of(Map.of("eventId", "e2"), Map.of("eventId", "e3")));
    }

    @Test
    void corruptFile_isMovedToDead_othersStillDelivered() throws Exception {
        outbox.submit(Kind.SESSION, S1, Map.of("status", "CREATED"));
        Path dir = root.resolve("outbox/SESSION");
        String bad = String.format("%013d-000000-bad.json", clock.millis() - 1);
        Files.writeString(dir.resolve(bad), "{not json");

        CloudOutbox o = newOutbox();
        o.flush();

        verify(cloud).reportSession(eq(S1), any());
        assertThat(Files.exists(root.resolve("outbox/dead/SESSION").resolve(bad))).isTrue();
        assertThat(o.stats().pending()).isZero();
    }

    @Test
    void disabled_sendsDirectly_bestEffort() throws Exception {
        props.getOutbox().setEnabled(false);
        doThrow(new BusinessException(EdgeErrorCode.CLOUD_UNREACHABLE, "offline"))
                .when(cloud).pushFeedback(any(), anyList());
        outbox.submit(Kind.ACTION_CLIP, S1, clip(0));
        outbox.submit(Kind.FEEDBACK, S1, Map.of("eventId", "e1"));   // 失败只记日志,不抛

        verify(cloud).pushActionClips(S1, List.of(clip(0)));
        assertThat(Files.exists(root.resolve("outbox"))).isFalse();
        outbox.flush();
        verify(cloud, times(1)).pushActionClips(any(), anyList());
    }
}
