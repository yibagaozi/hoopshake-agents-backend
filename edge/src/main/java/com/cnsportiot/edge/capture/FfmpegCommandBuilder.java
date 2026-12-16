package com.cnsportiot.edge.capture;

import com.cnsportiot.edge.capture.source.CaptureSimulationProperties;
import com.cnsportiot.edge.capture.source.CaptureSourceRegistry;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;

import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.domain.CameraDescriptor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/** ffmpeg 命令行构造。采集与录制拆成两个进程, 录制端从 RTSP 拉流而非直连设备 */
@Component
public class FfmpegCommandBuilder {

    private final EdgeProperties props;
    private final CaptureSourceRegistry sources;
    private final CaptureSimulationProperties simulation;

    public FfmpegCommandBuilder(EdgeProperties props) {
        this(props, new CaptureSourceRegistry(), new CaptureSimulationProperties());
    }

    @Autowired
    public FfmpegCommandBuilder(EdgeProperties props, CaptureSourceRegistry sources,
                                CaptureSimulationProperties simulation) {
        this.props = props;
        this.sources = sources;
        this.simulation = simulation;
    }

    /** 采集进程:设备 → 编码 → 推流,附带黑屏检测分支;机位被分配了本地视频时改为从文件推流 */
    public List<String> capture(CameraDescriptor cam) {
        Optional<CaptureSourceRegistry.Simulation> sim = sources.current();
        Optional<Path> file = sources.fileFor(cam.camId());
        if (sim.isPresent() && file.isPresent()) {
            return captureFromFile(cam, file.get(), sim.get());
        }
        EdgeProperties.Encode enc = props.getEncode();
        List<String> cmd = new ArrayList<>();

        cmd.add(props.getFfmpegPath());
        cmd.add("-hide_banner");
        cmd.add("-loglevel");
        cmd.add("info");

        // ── 输入:采集卡
        cmd.add("-f");
        cmd.add(inputFormat());
        cmd.add("-rtbufsize");
        cmd.add(enc.getRtbufsize());
        cmd.add("-video_size");
        cmd.add(enc.getVideoSize());
        cmd.add("-framerate");
        cmd.add(String.valueOf(enc.getFramerate()));
        cmd.add("-i");
        cmd.add(inputSpec(cam));

        // ── 输出一:编码后推 RTSP
        cmd.add("-map");
        cmd.add("0:v");
        cmd.addAll(encodeArgs(enc));
        cmd.add("-f");
        cmd.add("rtsp");
        cmd.add("-rtsp_transport");
        cmd.add("tcp");
        cmd.add(rtspUrl(cam.camId()));

        // ── 输出二:1fps 解码分支,仅供 blackdetect;
        //    黑屏检测是滤镜,需解码帧,无法挂在 -c copy 路径上
        cmd.add("-map");
        cmd.add("0:v");
        cmd.add("-vf");
        cmd.add("fps=1,blackdetect=d=2:pic_th=0.98");
        cmd.add("-f");
        cmd.add("null");
        cmd.add("-");

        // ── 进度输出到 stdout,日志留在 stderr,两个 reader 各读各的
        cmd.add("-progress");
        cmd.add("pipe:1");
        cmd.add("-nostats");

        return cmd;
    }

    /**
     * 模拟采集:本地视频 → 推流。
     *
     * <ul>
     *   <li>{@code -re} 按原始帧率读取,下游看到的节奏与摄像头一致;</li>
     *   <li>{@code -stream_loop -1} 播完从头循环,ffmpeg 会顺延时间戳,录像与推理不会看到时间倒退;</li>
     *   <li>默认直接转封装,不占编码资源;配置或请求要求时按 transcode-args 重新编码;</li>
     *   <li>不挂黑屏检测分支:视频文件不存在"连着但黑屏"的问题,省一路解码。</li>
     * </ul>
     */
    public List<String> captureFromFile(CameraDescriptor cam, Path file, CaptureSourceRegistry.Simulation sim) {
        List<String> cmd = new ArrayList<>();
        cmd.add(props.getFfmpegPath());
        cmd.add("-hide_banner");
        cmd.add("-loglevel");
        cmd.add("info");

        cmd.add("-re");
        if (sim.loop()) {
            cmd.add("-stream_loop");
            cmd.add("-1");
        }
        if (sim.startSeconds() > 0) {
            cmd.add("-ss");
            cmd.add(String.format(Locale.ROOT, "%.3f", sim.startSeconds()));
        }
        cmd.add("-fflags");
        cmd.add("+genpts");
        cmd.add("-i");
        cmd.add(file.toString());

        cmd.add("-map");
        cmd.add("0:v:0");
        cmd.add("-an");
        if (sim.transcode()) {
            cmd.addAll(simulation.getTranscodeArgs());
            cmd.add("-g");
            cmd.add(String.valueOf(props.getEncode().getGop()));
        } else {
            cmd.add("-c:v");
            cmd.add("copy");
        }
        cmd.add("-f");
        cmd.add("rtsp");
        cmd.add("-rtsp_transport");
        cmd.add("tcp");
        cmd.add(rtspUrl(cam.camId()));

        cmd.add("-progress");
        cmd.add("pipe:1");
        cmd.add("-nostats");
        return cmd;
    }

    /** 录制进程:从 RTSP 拉流直存,不再编码 */
    public List<String> record(String camId, String outputFile) {
        List<String> cmd = new ArrayList<>();
        cmd.add(props.getFfmpegPath());
        cmd.add("-hide_banner");
        cmd.add("-loglevel");
        cmd.add("warning");
        cmd.add("-rtsp_transport");
        cmd.add("tcp");
        cmd.add("-i");
        cmd.add(rtspUrl(camId));
        cmd.add("-c");
        cmd.add("copy");
        cmd.add("-f");
        cmd.add("matroska");
        cmd.add(outputFile);
        return cmd;
    }

    private List<String> encodeArgs(EdgeProperties.Encode enc) {
        return List.of(
                "-c:v", enc.getCodec(),
                "-preset", enc.getPreset(),
                "-rc", "vbr",
                "-cq", String.valueOf(enc.getCq()),
                "-b:v", enc.getBitrate(),
                "-maxrate", enc.getMaxrate(),
                "-g", String.valueOf(enc.getGop()),
                "-pix_fmt", enc.getPixFmt());
    }

    public String rtspUrl(String camId) {
        return props.getMediamtx().getRtspBase() + "/" + camId;
    }

    private String inputFormat() {
        return isWindows() ? "dshow" : "v4l2";
    }

    /** Windows 的 dshow 需要 {@code video=设备名} 前缀 */
    private String inputSpec(CameraDescriptor cam) {
        return isWindows() ? "video=" + cam.deviceName() : cam.deviceName();
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }
}

