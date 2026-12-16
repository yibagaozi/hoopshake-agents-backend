package com.cnsportiot.edge.capture;

import com.cnsportiot.edge.domain.CameraStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** 解析 ffmpeg {@code -progress pipe:1} 的 key=value 流,提取 frame / fps */
public class FfmpegProgressReader implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(FfmpegProgressReader.class);

    private final InputStream stdout;
    private final CameraStatus status;
    /** 播放本地视频时的标称帧率;摄像头采集为 null */
    private final Double nominalFps;

    public FfmpegProgressReader(InputStream stdout, CameraStatus status) {
        this(stdout, status, null);
    }

    /**
     * @param nominalFps 本地视频的标称帧率。直接转封装(-c copy)时 ffmpeg 的进度里没有 frame 与 fps,
     *                   只有 out_time;此时用 out_time 是否推进判断在线,帧率取标称值
     */
    public FfmpegProgressReader(InputStream stdout, CameraStatus status, Double nominalFps) {
        this.stdout = stdout;
        this.status = status;
        this.nominalFps = nominalFps;
    }

    @Override
    public void run() {
        long frame = -1;
        double fps = 0;
        long outTimeUs = -1;
        boolean sawFrame = false;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(stdout, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                int eq = line.indexOf('=');
                if (eq < 0) {
                    continue;
                }
                String key = line.substring(0, eq).trim();
                String value = line.substring(eq + 1).trim();
                switch (key) {
                    case "frame" -> {
                        frame = parseLong(frame, value);
                        sawFrame = true;
                    }
                    case "fps" -> fps = parseDouble(fps, value);
                    case "out_time_us" -> outTimeUs = parseLong(outTimeUs, value);
                    // 一个进度块结束,提交读数
                    case "progress" -> {
                        if (sawFrame && frame >= 0) {
                            status.onProgress(frame, fps);
                        } else if (!sawFrame && outTimeUs > 0) {
                            // 转封装:用输出时间(微秒)当作递增计数,推进即视为有新帧
                            status.onProgress(outTimeUs, nominalFps == null ? 0 : nominalFps);
                        }
                    }
                    default -> { }
                }
            }
        } catch (Exception e) {
            log.debug("progress 流结束: {}", status.camId(), e);
        }
    }

    private static long parseLong(long fallback, String v) {
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static double parseDouble(double fallback, String v) {
        try {
            return Double.parseDouble(v);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}

