package com.cnsportiot.edge.capture.source;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * 本地视频模拟采集:用本地视频文件代替摄像头,推到与真实采集相同的 RTSP 路径,
 * 录像、直播推理、机位状态都按真实上课的链路运行。
 *
 * <pre>
 * hoopshake:
 *   edge:
 *     simulation:
 *       enabled: true                       # 环境变量 EDGE_SIMULATION_ENABLED;现场机器可关闭
 *       video-dir: C:/hoopshake/sim_videos  # 环境变量 EDGE_SIM_VIDEO_DIR;只能选这个目录里的文件
 *       transcode: false                    # false 直接转封装(省 CPU);true 重新编码
 *       transcode-args: [-c:v, libx264, -preset, veryfast, -tune, zerolatency, -pix_fmt, yuv420p]
 * </pre>
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "hoopshake.edge.simulation")
public class CaptureSimulationProperties {

    /** 是否允许切换到本地视频。关闭后接口返回不可用,采集始终使用摄像头 */
    private boolean enabled = true;

    /** 模拟视频所在目录,支持子目录。接口只接受此目录内的文件 */
    private String videoDir = "C:/hoopshake/sim_videos";

    /**
     * 默认是否重新编码。直接转封装要求视频本身是 H.264 或 H.265;
     * 编码不兼容、分辨率与真实机位差异大或循环衔接处报时间戳错误时改为 true
     */
    private boolean transcode = false;

    /** 重新编码时使用的参数,放在输入之后、输出之前 */
    private List<String> transcodeArgs = new ArrayList<>(List.of(
            "-c:v", "libx264", "-preset", "veryfast", "-tune", "zerolatency", "-pix_fmt", "yuv420p"));

    /** 可选的视频扩展名 */
    private List<String> extensions = new ArrayList<>(List.of("mkv", "mp4", "mov", "avi", "ts", "flv"));
}
