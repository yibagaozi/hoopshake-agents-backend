package com.cnsportiot.edge.capture.source;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class VideoProbeTest {

    @Test
    void ffprobeSitsNextToFfmpeg() {
        assertThat(VideoProbe.ffprobePath("C:/Program Files/ffmpeg/bin/ffmpeg.exe"))
                .isEqualTo(new java.io.File("C:/Program Files/ffmpeg/bin", "ffprobe.exe").getPath());
        assertThat(VideoProbe.ffprobePath("ffmpeg")).isEqualTo("ffprobe");
        assertThat(VideoProbe.ffprobePath(null)).isEqualTo("ffprobe");
    }

    @Test
    void parsesFrameRates() {
        assertThat(VideoProbe.parseRate("15/1")).isEqualTo(15.0);
        assertThat(VideoProbe.parseRate("30000/1001")).isEqualTo(29.97);
        assertThat(VideoProbe.parseRate("25")).isEqualTo(25.0);
        assertThat(VideoProbe.parseRate("0/0")).isNull();
        assertThat(VideoProbe.parseRate("N/A")).isNull();
        assertThat(VideoProbe.parseRate("")).isNull();
    }
}
