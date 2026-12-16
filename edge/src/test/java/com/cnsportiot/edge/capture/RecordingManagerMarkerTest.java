package com.cnsportiot.edge.capture;

import com.cnsportiot.edge.camera.CameraRegistry;
import com.cnsportiot.edge.capture.source.CaptureSourceRegistry;
import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.domain.CameraDescriptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.task.TaskExecutor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 模拟期间录的段在录制目录里留下 capture-source.json;摄像头录制不写 */
class RecordingManagerMarkerTest {

    private final ObjectMapper mapper = JsonMapper.builder().build();
    private final CaptureSourceRegistry sources = new CaptureSourceRegistry();
    private final TaskExecutor noRun = task -> { };   // 不真正启动 ffmpeg

    private RecordingManager manager() {
        CameraRegistry cams = mock(CameraRegistry.class);
        when(cams.descriptor("cam_01")).thenReturn(new CameraDescriptor("cam_01", "d", "side", false));
        EdgeProperties props = new EdgeProperties();
        props.setFfmpegPath("ffmpeg");
        return new RecordingManager(cams, new FfmpegCommandBuilder(props), noRun, sources, mapper);
    }

    @Test
    void deviceRecording_writesNoMarker(@TempDir Path dir) {
        manager().startSegment(dir, List.of("cam_01"));
        assertThat(dir.resolve(RecordingManager.SIMULATION_MARKER)).doesNotExist();
    }

    @Test
    void simulatedRecording_appendsOneEntryPerSegment(@TempDir Path dir) throws Exception {
        sources.use(new CaptureSourceRegistry.Simulation(Map.of("cam_01", dir.resolve("a.mkv")),
                Map.of("cam_01", "v3/1-1.mkv"), 5, false, true, OffsetDateTime.now()));
        RecordingManager m = manager();
        m.startSegment(dir, List.of("cam_01"));
        m.stopSegment();
        m.startSegment(dir, List.of("cam_01"));

        JsonNode doc = mapper.readTree(dir.resolve(RecordingManager.SIMULATION_MARKER).toFile());
        assertThat(doc.path("mode").asText()).isEqualTo("FILE");
        assertThat(doc.path("segments").size()).isEqualTo(2);
        assertThat(doc.path("segments").get(0).path("files").path("cam_01").asText()).isEqualTo("v3/1-1.mkv");
        assertThat(doc.path("segments").get(0).path("startSeconds").asDouble()).isEqualTo(5.0);
    }
}
