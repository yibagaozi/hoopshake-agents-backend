package com.cnsportiot.edge.cloudsync;

import com.cnsportiot.edge.config.EdgeProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 片段序号要跨场边程序重启延续,否则重启后的片段会与之前的撞键被云端丢弃 */
class LiveClipIndexTest {

    private static final UUID S1 = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001");
    private static final UUID S2 = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000002");
    private final ObjectMapper mapper = JsonMapper.builder().build();

    private EdgeProperties props(Path root) {
        EdgeProperties p = new EdgeProperties();
        p.setDataRoot(root.toString());
        return p;
    }

    @Test
    void countsPerStudent_andContinuesAfterRestart(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("sessions").resolve(S1.toString()));
        LiveClipIndex idx = new LiveClipIndex(props(root), mapper);
        assertThat(idx.next(S1, "2021001")).isZero();
        assertThat(idx.next(S1, "2021001")).isEqualTo(1);
        assertThat(idx.next(S1, "2021002")).isZero();

        LiveClipIndex restarted = new LiveClipIndex(props(root), mapper);
        assertThat(restarted.next(S1, "2021001")).isEqualTo(2);
        assertThat(restarted.next(S1, "2021002")).isEqualTo(1);
        assertThat(Files.exists(root.resolve("sessions").resolve(S1.toString()).resolve("live/clip_index.json"))).isTrue();
    }

    @Test
    void eachRecordingCountsFromZero_andSwitchingBackReloads(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("sessions").resolve(S1.toString()));
        Files.createDirectories(root.resolve("sessions").resolve(S2.toString()));
        LiveClipIndex idx = new LiveClipIndex(props(root), mapper);
        assertThat(idx.next(S1, "a")).isZero();
        assertThat(idx.next(S2, "a")).isZero();
        assertThat(idx.next(S1, "a")).isEqualTo(1);
    }

    @Test
    void withoutRecordingDir_countsInMemoryOnly(@TempDir Path root) {
        LiveClipIndex idx = new LiveClipIndex(props(root), mapper);
        assertThat(idx.next(S1, "a")).isZero();
        assertThat(idx.next(S1, "a")).isEqualTo(1);
        assertThat(Files.exists(root.resolve("sessions"))).isFalse();
    }
}
