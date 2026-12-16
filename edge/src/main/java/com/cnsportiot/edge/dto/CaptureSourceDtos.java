package com.cnsportiot.edge.dto;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/** 采集来源:摄像头或本地视频(/local/capture/source、/local/capture/videos) */
public final class CaptureSourceDtos {

    private CaptureSourceDtos() {
    }

    /**
     * 当前采集来源。
     *
     * @param mode         DEVICE 摄像头 / FILE 本地视频
     * @param files        FILE 模式下 机位 → 视频(相对视频目录);没有列出的机位不推流
     * @param available    是否允许切换到本地视频(配置开关)
     */
    public record SourceStatus(
            String mode,
            Map<String, String> files,
            Double startSeconds,
            Boolean transcode,
            Boolean loop,
            OffsetDateTime since,
            String videoDir,
            boolean available) {
    }

    /**
     * 切换到本地视频。{@code files} 与 {@code group} 二选一:
     * 给 group 时按 /local/capture/videos 返回的分组自动对应机位;两者都给时以 files 为准。
     *
     * @param startSeconds 从第几秒开始播放,默认 0
     * @param transcode    是否重新编码,默认取配置
     * @param loop         播完是否循环,默认 true
     */
    public record UseFilesRequest(
            Map<String, String> files,
            String group,
            Double startSeconds,
            Boolean transcode,
            Boolean loop) {
    }

    /** 视频目录里的一个文件,{@code video} 为相对路径,用作 files 的取值 */
    public record VideoFile(String video, long sizeBytes, OffsetDateTime modifiedAt) {
    }

    /**
     * 按文件名自动归成的一组视频。
     *
     * @param name     分组名,用作 group 的取值
     * @param files    机位 → 视频
     * @param complete 是否每个机位都有视频
     */
    public record VideoGroup(String name, Map<String, String> files, boolean complete) {
    }

    /** @param exists 视频目录是否存在 */
    public record VideoCatalog(String videoDir, boolean exists, List<VideoFile> videos, List<VideoGroup> groups) {
    }
}
