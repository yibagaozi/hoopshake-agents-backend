package com.cnsportiot.edge.keyframe;

import com.cnsportiot.edge.config.EdgeProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 关键帧转存:只接受算法输出目录内的图片,按录制分桶,文件名由 edge 生成 */
class KeyframeStoreTest {

    private static final UUID REC = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001");
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x01, 0x02, (byte) 0xFF, (byte) 0xD9};

    @TempDir
    Path root;
    private EdgeProperties edgeProps;
    private KeyframeProperties props;
    private KeyframeStore store;

    @BeforeEach
    void setUp() throws Exception {
        edgeProps = new EdgeProperties();
        edgeProps.setDataRoot(root.resolve("data").toString());
        edgeProps.getLive().setAlgoOutputsDir(root.resolve("algo").toString());
        props = new KeyframeProperties();
        store = new KeyframeStore(edgeProps, props);
        Path kf = root.resolve("algo/occ_x/keyframes");
        Files.createDirectories(kf);
        Files.write(kf.resolve("stu_00-2000-load.jpg"), JPEG);
        Files.writeString(kf.resolve("notes.txt"), "x");
    }

    @Test
    void storesIntoRecordingBucket_andServesBack() throws Exception {
        var s = store.store("occ_x/keyframes/stu_00-2000-load.jpg", null, REC, "stu_00-2000", "load").orElseThrow();

        assertThat(s.bucket()).isEqualTo(REC.toString());
        assertThat(s.file()).startsWith("stu_00-2000-load-").endsWith(".jpg");
        assertThat(s.url()).isEqualTo("/local/live/keyframes/" + REC + "/" + s.file());
        assertThat(s.contentType()).isEqualTo("image/jpeg");
        Path p = store.resolve(s.bucket(), s.file()).orElseThrow();
        assertThat(p).startsWith(root.resolve("data/sessions/" + REC + "/keyframes"));
        assertThat(Files.readAllBytes(p)).isEqualTo(JPEG);
        try (var files = Files.list(p.getParent())) {
            assertThat(files.map(f -> f.getFileName().toString())).noneMatch(n -> n.endsWith(".part"));
        }
    }

    @Test
    void withoutRecording_goesToLiveBucket() {
        var s = store.store("occ_x/keyframes/stu_00-2000-load.jpg", null, null, "stu_00-2000", "load").orElseThrow();
        assertThat(s.bucket()).isEqualTo("live");
        assertThat(store.resolve("live", s.file()).orElseThrow()).startsWith(root.resolve("data/keyframes/live"));
    }

    @Test
    void rejectsPathsOutsideAlgoOutputs_nonImages_missingAndOversized() throws Exception {
        Files.write(root.resolve("secret.jpg"), JPEG);
        assertThat(store.store("../secret.jpg", null, REC, "a", "load")).isEmpty();
        assertThat(store.store(root.resolve("secret.jpg").toString(), null, REC, "a", "load")).isEmpty();
        assertThat(store.store("occ_x/keyframes/notes.txt", null, REC, "a", "load")).isEmpty();
        assertThat(store.store("occ_x/keyframes/missing.jpg", null, REC, "a", "load")).isEmpty();
        props.setMaxImageBytes(3);
        assertThat(store.store("occ_x/keyframes/stu_00-2000-load.jpg", null, REC, "a", "load")).isEmpty();
    }

    @Test
    void inlineBase64_honoursSwitchAndRejectsGarbage() {
        String b64 = Base64.getEncoder().encodeToString(JPEG);
        var s = store.store(null, b64, REC, "a", "release").orElseThrow();
        assertThat(s.file()).endsWith(".jpg");
        assertThat(store.store(null, "%%%not-base64%%%", REC, "a", "release")).isEmpty();
        props.setAllowInline(false);
        assertThat(store.store(null, b64, REC, "a", "release")).isEmpty();
        assertThat(store.store(null, null, REC, "a", "release")).isEmpty();
    }

    @Test
    void resolve_rejectsUnsafeNames() throws Exception {
        var s = store.store("occ_x/keyframes/stu_00-2000-load.jpg", null, REC, "a", "load").orElseThrow();
        assertThat(store.resolve("../" + REC, s.file())).isEmpty();
        assertThat(store.resolve("not-a-uuid", s.file())).isEmpty();
        assertThat(store.resolve(REC.toString(), "../" + s.file())).isEmpty();
        assertThat(store.resolve(REC.toString(), s.file() + ".part")).isEmpty();
        Files.writeString(root.resolve("data/sessions/" + REC + "/keyframes/meta.json"), "{}");
        assertThat(store.resolve(REC.toString(), "meta.json")).isEmpty();
    }

    @Test
    void liveBucket_prunesFilesOlderThanRetention() throws Exception {
        Path live = root.resolve("data/keyframes/live");
        Files.createDirectories(live);
        Path old = live.resolve("old-load-1.jpg");
        Files.write(old, JPEG);
        Files.setLastModifiedTime(old, FileTime.from(Instant.now().minus(10, ChronoUnit.DAYS)));
        Path recent = live.resolve("recent-load-1.jpg");
        Files.write(recent, JPEG);

        store.store("occ_x/keyframes/stu_00-2000-load.jpg", null, null, "a", "load").orElseThrow();

        assertThat(old).doesNotExist();
        assertThat(recent).exists();
    }

    @Test
    void sameActionStoredTwice_getsDistinctFiles() throws Exception {
        var a = store.store("occ_x/keyframes/stu_00-2000-load.jpg", null, REC, "stu_00-2000", "load").orElseThrow();
        Thread.sleep(5);
        var b = store.store("occ_x/keyframes/stu_00-2000-load.jpg", null, REC, "stu_00-2000", "load").orElseThrow();
        assertThat(a.file()).isNotEqualTo(b.file());
    }
}
