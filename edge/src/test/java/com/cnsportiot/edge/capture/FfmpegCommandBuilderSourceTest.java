package com.cnsportiot.edge.capture;

import com.cnsportiot.edge.capture.source.CaptureSimulationProperties;
import com.cnsportiot.edge.capture.source.CaptureSourceRegistry;
import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.domain.CameraDescriptor;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 采集命令:摄像头与本地视频两种来源 */
class FfmpegCommandBuilderSourceTest {

    private final EdgeProperties props = new EdgeProperties();
    private final CaptureSourceRegistry registry = new CaptureSourceRegistry();
    private final CaptureSimulationProperties sim = new CaptureSimulationProperties();
    private final FfmpegCommandBuilder builder;
    private final CameraDescriptor cam1 = new CameraDescriptor("cam_01", "HDPro 1", "side", false);
    private final CameraDescriptor cam2 = new CameraDescriptor("cam_02", "HDPro 2", "side", false);

    FfmpegCommandBuilderSourceTest() {
        props.setFfmpegPath("ffmpeg");
        builder = new FfmpegCommandBuilder(props, registry, sim);
    }

    private void simulate(double start, boolean transcode, boolean loop) {
        registry.use(new CaptureSourceRegistry.Simulation(
                Map.of("cam_01", Path.of("/videos/v3/1-1.mkv")), Map.of("cam_01", "v3/1-1.mkv"),
                start, transcode, loop, OffsetDateTime.now()));
    }

    @Test
    void deviceMode_isUnchanged() {
        List<String> cmd = builder.capture(cam1);
        assertThat(cmd).contains("-video_size", "-framerate").anyMatch(a -> a.contains("blackdetect"));
        assertThat(cmd).doesNotContain("-stream_loop", "-re");
    }

    @Test
    void fileMode_streamsTheFileInRealTimeOnTheSameRtspPath() {
        simulate(12.5, false, true);
        List<String> cmd = builder.capture(cam1);

        assertThat(String.join(" ", cmd)).contains(
                "-re -stream_loop -1 -ss 12.500 -fflags +genpts -i " + Path.of("/videos/v3/1-1.mkv"),
                "-map 0:v:0 -an -c:v copy -f rtsp -rtsp_transport tcp " + builder.rtspUrl("cam_01"),
                "-progress pipe:1");
        assertThat(cmd).noneMatch(a -> a.contains("blackdetect"));
        // -re、-stream_loop、-ss 都是输入选项,必须在 -i 之前
        assertThat(cmd.indexOf("-re")).isLessThan(cmd.indexOf("-i"));
        assertThat(cmd.indexOf("-ss")).isLessThan(cmd.indexOf("-i"));
    }

    @Test
    void fileMode_transcodeAndNoLoop() {
        simulate(0, true, false);
        String cmd = String.join(" ", builder.capture(cam1));
        assertThat(cmd).doesNotContain("-stream_loop", "-ss", "-c:v copy");
        assertThat(cmd).contains("-c:v libx264 -preset veryfast -tune zerolatency -pix_fmt yuv420p -g "
                + props.getEncode().getGop());
    }

    @Test
    void cameraWithoutFile_duringSimulation_keepsDeviceCommand() {
        simulate(0, false, true);
        // 命令构造本身不决定是否启动;CaptureManager 在模拟期间不会为没有视频的机位启动进程
        assertThat(builder.capture(cam2)).contains("-video_size");
    }
}
