package com.cnsportiot.edge.capture.source;

import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.contracts.error.ErrorCode;
import com.cnsportiot.edge.camera.CameraRegistry;
import com.cnsportiot.edge.capture.CaptureManager;
import com.cnsportiot.edge.capture.RecordingManager;
import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.domain.CameraDescriptor;
import com.cnsportiot.edge.domain.enums.SessionState;
import com.cnsportiot.edge.dto.CaptureSourceDtos.SourceStatus;
import com.cnsportiot.edge.dto.CaptureSourceDtos.UseFilesRequest;
import com.cnsportiot.edge.dto.CaptureSourceDtos.VideoCatalog;
import com.cnsportiot.edge.dto.CaptureSourceDtos.VideoFile;
import com.cnsportiot.edge.dto.CaptureSourceDtos.VideoGroup;
import com.cnsportiot.edge.dto.SessionDtos.SessionResponse;
import com.cnsportiot.edge.exception.EdgeErrorCode;
import com.cnsportiot.edge.service.SessionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 采集来源的切换:把一个或多个机位改为播放本地视频,或切回摄像头。
 *
 * <p>只改采集进程的输入,推流地址不变,所以录像、直播推理、机位在线判断都按真实上课的链路运行。
 * 录制期间不允许切换:切换会重启采集进程,正在写的录像与正在读流的推理都会断开。
 */
@Service
public class CaptureSourceService {

    private static final Logger log = LoggerFactory.getLogger(CaptureSourceService.class);

    /** 扫描视频目录的最大深度,按 分组目录/视频文件 的习惯放置足够 */
    static final int MAX_DEPTH = 3;

    /** 文件名里的机位编号:cam_01、cam-1、cam1 */
    private static final Pattern CAM_TOKEN = Pattern.compile("(?i)cam[_-]?0*(\\d{1,2})");
    /** 测试集的命名:{组}-{机位}、{组}_{机位} */
    private static final Pattern SUFFIX_INDEX = Pattern.compile("^(.*?)[-_ ]0*(\\d{1,2})$");
    /** 纯数字文件名:1.mkv、2.mkv,分组取所在目录 */
    private static final Pattern ONLY_INDEX = Pattern.compile("^0*(\\d{1,2})$");

    private final CaptureSimulationProperties props;
    private final CaptureSourceRegistry sources;
    private final CameraRegistry cameras;
    private final CaptureManager captureManager;
    private final RecordingManager recordingManager;
    private final ObjectProvider<SessionService> sessionService;
    private final EdgeProperties edgeProps;

    public CaptureSourceService(CaptureSimulationProperties props, CaptureSourceRegistry sources,
                                CameraRegistry cameras, CaptureManager captureManager,
                                RecordingManager recordingManager, ObjectProvider<SessionService> sessionService,
                                EdgeProperties edgeProps) {
        this.edgeProps = edgeProps;
        this.props = props;
        this.sources = sources;
        this.cameras = cameras;
        this.captureManager = captureManager;
        this.recordingManager = recordingManager;
        this.sessionService = sessionService;
    }

    public SourceStatus status() {
        return sources.current()
                .map(s -> new SourceStatus("FILE", new TreeMap<>(s.relativeName()), s.startSeconds(),
                        s.transcode(), s.loop(), s.since(), props.getVideoDir(), props.isEnabled()))
                .orElseGet(() -> new SourceStatus("DEVICE", Map.of(), null, null, null, null,
                        props.getVideoDir(), props.isEnabled()));
    }

    /** 列出视频目录里的视频,并按文件名归组 */
    public VideoCatalog catalog() {
        Path root = root();
        if (!Files.isDirectory(root)) {
            return new VideoCatalog(props.getVideoDir(), false, List.of(), List.of());
        }
        List<VideoFile> videos = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root, MAX_DEPTH)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> isVideoName(p.getFileName().toString()))
                    .sorted()
                    .forEach(p -> videos.add(toVideoFile(root, p)));
        } catch (IOException e) {
            log.warn("扫描模拟视频目录失败 {}: {}", root, e.toString());
        }
        return new VideoCatalog(props.getVideoDir(), true, videos, group(videos));
    }

    /** 切换到本地视频,并立即按新来源重启采集 */
    public SourceStatus useFiles(UseFilesRequest req) {
        requireEnabled();
        requireNotRecording();
        Map<String, String> wanted = req == null ? null : req.files();
        if ((wanted == null || wanted.isEmpty()) && req != null && req.group() != null && !req.group().isBlank()) {
            wanted = catalog().groups().stream()
                    .filter(g -> g.name().equals(req.group().strip()))
                    .findFirst()
                    .map(VideoGroup::files)
                    .orElseThrow(() -> new BusinessException(ErrorCode.PARAM_INVALID,
                            "视频目录里没有这个分组: " + req.group()));
        }
        if (wanted == null || wanted.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "至少为一个机位指定视频(files 或 group)");
        }
        Set<String> camIds = cameras.all().stream().map(CameraDescriptor::camId).collect(Collectors.toSet());
        Map<String, Path> files = new LinkedHashMap<>();
        Map<String, String> names = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : new TreeMap<>(wanted).entrySet()) {
            if (!camIds.contains(e.getKey())) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "没有这个机位: " + e.getKey());
            }
            Path file = resolve(e.getValue());
            files.put(e.getKey(), file);
            names.put(e.getKey(), relative(root(), file));
        }
        double start = req.startSeconds() == null ? 0 : req.startSeconds();
        if (start < 0 || Double.isNaN(start) || Double.isInfinite(start)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "startSeconds 不能为负数");
        }
        Map<String, Double> fps = new LinkedHashMap<>();
        files.forEach((cam, file) -> {
            Double r = VideoProbe.frameRate(edgeProps.getFfmpegPath(), file);
            if (r != null) {
                fps.put(cam, r);
            }
        });
        CaptureSourceRegistry.Simulation sim = new CaptureSourceRegistry.Simulation(files, names, start,
                req.transcode() == null ? props.isTranscode() : req.transcode(),
                req.loop() == null || req.loop(),
                OffsetDateTime.now(), fps);
        sources.use(sim);
        log.warn("采集来源切换为本地视频: {} 起始 {} 秒 转码 {} 循环 {}", names, start, sim.transcode(), sim.loop());
        captureManager.applySources();
        return status();
    }

    /** 切回摄像头 */
    public SourceStatus useDevices() {
        requireNotRecording();
        if (sources.simulated()) {
            sources.clear();
            log.warn("采集来源切回摄像头");
            captureManager.applySources();
        }
        return status();
    }

    // ---- 校验 ----

    private void requireEnabled() {
        if (!props.isEnabled()) {
            throw new BusinessException(EdgeErrorCode.SIMULATION_UNAVAILABLE);
        }
    }

    private void requireNotRecording() {
        SessionService ss = sessionService.getIfAvailable();
        SessionResponse cur = ss == null ? null : ss.current();
        boolean sessionActive = cur != null
                && (cur.state() == SessionState.RECORDING || cur.state() == SessionState.PAUSED);
        if (sessionActive || recordingManager.recording()) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT,
                    "录制中不能切换视频来源:切换会重启采集,正在写的录像和推理都会断开。请先下课");
        }
    }

    /**
     * 解析相对视频目录的路径。拒绝绝对路径、盘符、任何 .. 段,规范化后必须仍在目录内,
     * 符号链接展开后也必须在目录内;只接受配置的视频扩展名。
     */
    Path resolve(String video) {
        if (video == null || video.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "视频路径为空");
        }
        String rel = video.strip().replace('\\', '/');
        if (rel.startsWith("/") || rel.matches("^[A-Za-z]:.*") || ("/" + rel + "/").contains("/../")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "视频须为视频目录内的相对路径: " + video);
        }
        Path root = root();
        Path file = root.resolve(rel).normalize();
        if (!file.startsWith(root) || !isVideoName(file.getFileName().toString())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "视频须为视频目录内的视频文件(" + String.join("/", props.getExtensions()) + "): " + video);
        }
        if (!Files.isRegularFile(file)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "视频不存在: " + video);
        }
        try {
            if (!file.toRealPath().startsWith(root.toRealPath())) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "视频须位于视频目录内: " + video);
            }
        } catch (IOException e) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "视频不可读: " + video);
        }
        return file;
    }

    private Path root() {
        return Path.of(props.getVideoDir()).toAbsolutePath().normalize();
    }

    private boolean isVideoName(String name) {
        int dot = name.lastIndexOf('.');
        return !name.startsWith(".") && dot > 0
                && props.getExtensions().contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    // ---- 分组 ----

    /**
     * 按文件名把视频归成可以直接用的一组:
     * 名字里带 cam_01 之类的,去掉机位部分后相同的归一组;
     * 形如 {组}-{机位}、{组}_{机位} 的归入 {组};纯数字的归入所在目录。
     * 编号对应到 cam_01 这种机位 id,场边没有的机位忽略。
     */
    List<VideoGroup> group(List<VideoFile> videos) {
        Set<String> camIds = cameras.all().stream().map(CameraDescriptor::camId).collect(Collectors.toSet());
        Map<String, Map<String, String>> groups = new TreeMap<>();
        for (VideoFile v : videos) {
            String path = v.video();
            int slash = path.lastIndexOf('/');
            String dir = slash < 0 ? "" : path.substring(0, slash);
            String file = slash < 0 ? path : path.substring(slash + 1);
            String base = file.substring(0, file.lastIndexOf('.'));

            String prefix;
            Integer index;
            Matcher m = CAM_TOKEN.matcher(base);
            if (m.find()) {
                index = Integer.valueOf(m.group(1));
                prefix = (base.substring(0, m.start()) + base.substring(m.end())).replaceAll("^[-_ ]+|[-_ ]+$", "");
            } else if ((m = SUFFIX_INDEX.matcher(base)).matches()) {
                index = Integer.valueOf(m.group(2));
                prefix = m.group(1);
            } else if ((m = ONLY_INDEX.matcher(base)).matches()) {
                index = Integer.valueOf(m.group(1));
                prefix = "";
            } else {
                continue;
            }
            String camId = String.format(Locale.ROOT, "cam_%02d", index);
            if (!camIds.contains(camId)) {
                continue;
            }
            String name = dir.isEmpty() ? prefix : (prefix.isEmpty() ? dir : dir + "/" + prefix);
            if (name.isEmpty()) {
                name = "(根目录)";
            }
            groups.computeIfAbsent(name, k -> new TreeMap<>()).putIfAbsent(camId, path);
        }
        List<VideoGroup> out = new ArrayList<>();
        groups.forEach((name, files) -> out.add(new VideoGroup(name, files, files.keySet().containsAll(camIds))));
        return out;
    }

    private static VideoFile toVideoFile(Path root, Path p) {
        long size;
        OffsetDateTime modified;
        try {
            size = Files.size(p);
            modified = OffsetDateTime.ofInstant(Files.getLastModifiedTime(p).toInstant(), ZoneId.systemDefault());
        } catch (IOException e) {
            size = -1;
            modified = null;
        }
        return new VideoFile(relative(root, p), size, modified);
    }

    private static String relative(Path root, Path p) {
        return root.relativize(p).toString().replace('\\', '/');
    }
}
