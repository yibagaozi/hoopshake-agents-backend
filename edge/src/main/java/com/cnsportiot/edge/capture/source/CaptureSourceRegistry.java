package com.cnsportiot.edge.capture.source;

import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 当前的采集来源:摄像头(默认)或本地视频。只保存在内存里,场边程序重启后回到摄像头,
 * 避免一台现场机器在测试后忘记切回、正式上课时仍在播放视频。
 */
@Component
public class CaptureSourceRegistry {

    /**
     * 一次模拟设置。
     *
     * @param files        机位 → 视频文件(绝对路径);没有列出的机位在模拟期间不推流
     * @param relativeName 机位 → 相对视频目录的路径,用于展示与记录
     * @param startSeconds 从视频的第几秒开始播放
     * @param transcode    是否重新编码
     * @param loop         播放到结尾后是否从头循环
     * @param fps          机位 → 视频的标称帧率(读不到的机位没有条目)
     */
    public record Simulation(
            Map<String, Path> files,
            Map<String, String> relativeName,
            double startSeconds,
            boolean transcode,
            boolean loop,
            OffsetDateTime since,
            Map<String, Double> fps) {

        public Simulation {
            files = Map.copyOf(files);
            relativeName = Map.copyOf(new LinkedHashMap<>(relativeName));
            fps = fps == null ? Map.of() : Map.copyOf(fps);
        }

        public Simulation(Map<String, Path> files, Map<String, String> relativeName, double startSeconds,
                          boolean transcode, boolean loop, OffsetDateTime since) {
            this(files, relativeName, startSeconds, transcode, loop, since, Map.of());
        }
    }

    private volatile Simulation current;

    public Optional<Simulation> current() {
        return Optional.ofNullable(current);
    }

    public boolean simulated() {
        return current != null;
    }

    /** 机位在模拟中对应的文件;摄像头模式或该机位未分配文件时为空 */
    public Optional<Path> fileFor(String camId) {
        Simulation s = current;
        return s == null ? Optional.empty() : Optional.ofNullable(s.files().get(camId));
    }

    /** 机位在模拟中的视频标称帧率;摄像头模式或读不到时为 null */
    public Double nominalFps(String camId) {
        Simulation s = current;
        return s == null ? null : s.fps().get(camId);
    }

    public void use(Simulation simulation) {
        this.current = simulation;
    }

    public void clear() {
        this.current = null;
    }
}
