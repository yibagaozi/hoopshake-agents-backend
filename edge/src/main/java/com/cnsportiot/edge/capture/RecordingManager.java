package com.cnsportiot.edge.capture;

import com.cnsportiot.edge.capture.source.CaptureSourceRegistry;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.util.LinkedHashMap;

import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.contracts.error.ErrorCode;
import com.cnsportiot.edge.camera.CameraRegistry;
import com.cnsportiot.edge.domain.RecordingSegment;
import com.cnsportiot.edge.process.ManagedProcess;
import com.cnsportiot.edge.process.ProcessSpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 录制进程托管:每路一个 ffmpeg,从本地 RTSP 拉流 {@code -c copy} 落盘 */
@Component
public class RecordingManager {

    private static final Logger log = LoggerFactory.getLogger(RecordingManager.class);
    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    /** 本地视频模拟期间录制的标记文件 */
    public static final String SIMULATION_MARKER = "capture-source.json";

    private final CameraRegistry registry;
    private final FfmpegCommandBuilder commandBuilder;
    private final TaskExecutor captureIoExecutor;
    private final CaptureSourceRegistry sources;
    private final ObjectMapper objectMapper;

    private final Map<String, ManagedProcess> processes = new ConcurrentHashMap<>();

    public RecordingManager(CameraRegistry registry,
                            FfmpegCommandBuilder commandBuilder,
                            TaskExecutor captureIoExecutor,
                            CaptureSourceRegistry sources,
                            ObjectMapper objectMapper) {
        this.registry = registry;
        this.commandBuilder = commandBuilder;
        this.captureIoExecutor = captureIoExecutor;
        this.sources = sources;
        this.objectMapper = objectMapper;
    }

    /** 启动指定机位的录制,产出一段(每路一个文件) */
    public synchronized List<RecordingSegment> startSegment(Path dataDir, List<String> camIds) {
        if (recording()) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "录制进程未清空");
        }
        processes.clear();

        OffsetDateTime now = OffsetDateTime.now();
        String ts = LocalDateTime.now().format(FILE_TS);
        List<RecordingSegment> segments = new ArrayList<>();
        markSimulated(dataDir, ts, now);

        for (String camId : camIds) {
            registry.descriptor(camId);   // 校验机位存在
            String fileName = ts + "_" + camId + ".mkv";
            Path file = dataDir.resolve(fileName);

            ManagedProcess p = new ManagedProcess(new ProcessSpec(
                    "record-" + camId,
                    commandBuilder.record(camId, file.toString()),
                    null,
                    null,
                    null,
                    stderr -> captureIoExecutor.execute(() -> drain(camId, stderr)),
                    // 中途崩溃若自动重启会覆盖同名文件,故不自动重启,
                    // 由 /local/session/health 暴露给操作台人工处理
                    false, 1,
                    // **停止时先给 ffmpeg 一个 q**,让它自己写完 Matroska 的 Cues 与时长。
                    // 少了这个参数,Windows 上 destroy() 就是强杀(见 ManagedProcess.stop),
                    // 录出来的文件播放器里没有时长、拖不动进度条 —— 画面其实一帧不少,
                    // 缺的只是文件末尾那段索引
                    "q"));
            captureIoExecutor.execute(p);

            processes.put(camId, p);
            segments.add(new RecordingSegment(camId, fileName, file.toString(), now, null));
            log.info("录制已启动: {} → {}", camId, file);
        }
        return segments;
    }

    /**
     * 停止全部录制
     *
     * <p>逐个 stop 是**串行**的:每路最多等 10s 宽限,四路最坏 40s。
     * 实测写 Cues 在百毫秒级,真等满说明那一路已经卡死,那时慢一点也无所谓 ——
     * 比起并行收尾省下的几秒,一个能拖进度条的文件重要得多
     */
    public synchronized void stopSegment() {
        processes.values().forEach(ManagedProcess::stop);
        processes.clear();
        log.info("录制片段已收尾");
    }

    /**
     * 本地视频模拟期间录的段,在录制目录里留下 capture-source.json,写明每路来自哪个视频。
     * 这些录像与真实上课的录像在目录结构上完全一样,没有这个文件就无法分辨。
     */
    private void markSimulated(Path dataDir, String segmentTs, OffsetDateTime at) {
        sources.current().ifPresent(sim -> {
            try {
                Path marker = dataDir.resolve(SIMULATION_MARKER);
                Map<String, Object> segment = new LinkedHashMap<>();
                segment.put("segment", segmentTs);
                segment.put("startedAt", at.toString());
                segment.put("files", sim.relativeName());
                segment.put("startSeconds", sim.startSeconds());
                segment.put("transcode", sim.transcode());
                segment.put("loop", sim.loop());
                Map<String, Object> doc = new LinkedHashMap<>();
                List<Object> segments = new ArrayList<>();
                if (Files.isRegularFile(marker)) {
                    Object old = objectMapper.readValue(marker.toFile(), Map.class).get("segments");
                    if (old instanceof List<?> l) {
                        segments.addAll(l);
                    }
                }
                segments.add(segment);
                doc.put("mode", "FILE");
                doc.put("note", "这段录制的画面来自本地视频,不是摄像头");
                doc.put("segments", segments);
                Files.createDirectories(dataDir);
                objectMapper.writerWithDefaultPrettyPrinter().writeValue(marker.toFile(), doc);
                log.warn("录制来自本地视频模拟,已写入 {}", marker);
            } catch (Exception e) {
                log.warn("写入模拟录制标记失败 {}: {}", dataDir, e.toString());
            }
        });
    }

    public boolean recording() {
        return processes.values().stream().anyMatch(ManagedProcess::alive);
    }

    public Map<String, Boolean> aliveByCam() {
        Map<String, Boolean> m = new LinkedHashMap<>();
        processes.forEach((camId, p) -> m.put(camId, p.alive()));
        return m;
    }

    private void drain(String camId, java.io.InputStream in) {
        try (var reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                log.warn("[record-{}] {}", camId, line);
            }
        } catch (Exception ignored) {
            // 流关闭即进程退出
        }
    }
}

