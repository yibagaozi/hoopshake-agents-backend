package com.cnsportiot.edge.capture;

import com.cnsportiot.edge.domain.CameraStatus;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** 进度解析:编码时有 frame/fps;直接转封装时只有 out_time,也要能判定在线 */
class FfmpegProgressReaderTest {

    private static ByteArrayInputStream in(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void encodedStream_usesFrameAndFps() {
        CameraStatus st = new CameraStatus("cam_01");
        new FfmpegProgressReader(in("frame=10\nfps=15.0\nout_time_us=600000\nprogress=continue\n"), st).run();
        assertThat(st.online(5000)).isTrue();
        assertThat(st.fps()).isEqualTo(15.0);
    }

    @Test
    void streamCopy_withoutFrameKey_isOnlineFromOutTime_withNominalFps() {
        // ffmpeg 6 转封装时的真实进度块:没有 frame 与 fps
        String block = """
                bitrate=N/A
                total_size=N/A
                out_time_us=1067000
                out_time_ms=1067000
                out_time=00:00:01.067000
                dup_frames=0
                drop_frames=0
                speed=1.55x
                progress=continue
                """;
        CameraStatus st = new CameraStatus("cam_01");
        new FfmpegProgressReader(in(block), st, 15.0).run();
        assertThat(st.online(5000)).isTrue();
        assertThat(st.fps()).isEqualTo(15.0);

        CameraStatus noFps = new CameraStatus("cam_02");
        new FfmpegProgressReader(in(block), noFps, null).run();
        assertThat(noFps.online(5000)).isTrue();
        assertThat(noFps.fps()).isZero();
    }

    @Test
    void streamCopy_atTimeZero_isNotOnlineYet() {
        CameraStatus st = new CameraStatus("cam_01");
        new FfmpegProgressReader(in("out_time_us=0\nprogress=continue\n"), st, 15.0).run();
        assertThat(st.online(5000)).isFalse();
    }
}
