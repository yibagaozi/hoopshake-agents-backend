package com.cnsportiot.edge.capture.source;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 用 ffprobe 读视频的标称帧率。ffprobe 与配置的 ffmpeg 放在同一目录、同样的命名(ffmpeg.exe → ffprobe.exe);
 * 读不到时返回 null,只影响操作台显示的帧率,不影响推流与在线判断。
 */
final class VideoProbe {

    private static final Logger log = LoggerFactory.getLogger(VideoProbe.class);

    private VideoProbe() {
    }

    static String ffprobePath(String ffmpegPath) {
        if (ffmpegPath == null || ffmpegPath.isBlank()) {
            return "ffprobe";
        }
        File f = new File(ffmpegPath);
        String name = f.getName().replaceFirst("(?i)ffmpeg", "ffprobe");
        return f.getParent() == null ? name : new File(f.getParent(), name).getPath();
    }

    static Double frameRate(String ffmpegPath, Path video) {
        List<String> cmd = List.of(ffprobePath(ffmpegPath), "-v", "error", "-select_streams", "v:0",
                "-show_entries", "stream=avg_frame_rate,r_frame_rate", "-of", "default=nw=1:nk=1",
                video.toString());
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            for (String line : out.split("\\R")) {
                Double v = parseRate(line.strip());
                if (v != null) {
                    return v;
                }
            }
        } catch (Exception e) {
            log.debug("ffprobe 读取帧率失败 {}: {}", video, e.toString());
        }
        return null;
    }

    /** 解析 "15/1"、"30000/1001"、"25" 这样的帧率;0 或非法返回 null */
    static Double parseRate(String s) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        try {
            int slash = s.indexOf('/');
            double v = slash < 0 ? Double.parseDouble(s)
                    : Double.parseDouble(s.substring(0, slash)) / Double.parseDouble(s.substring(slash + 1));
            return Double.isFinite(v) && v > 0 ? Math.round(v * 100.0) / 100.0 : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
