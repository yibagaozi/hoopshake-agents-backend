package com.cnsportiot.edge.service.impl;


import com.cnsportiot.edge.capture.CaptureManager;
import com.cnsportiot.edge.capture.FfmpegCommandBuilder;
import com.cnsportiot.edge.capture.MediaMtxManager;
import com.cnsportiot.edge.capture.RecordingManager;
import com.cnsportiot.edge.capture.source.CaptureSourceRegistry;
import com.cnsportiot.edge.camera.CameraRegistry;
import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.domain.CameraDescriptor;
import com.cnsportiot.edge.domain.CameraStatus;
import com.cnsportiot.edge.dto.ConsoleDtos.CameraState;
import com.cnsportiot.edge.dto.ConsoleDtos.CaptureState;
import com.cnsportiot.edge.dto.ConsoleDtos.DiskState;
import com.cnsportiot.edge.dto.ConsoleDtos.SimulationState;
import com.cnsportiot.edge.domain.enums.ProcessState;
import com.cnsportiot.edge.dto.ConsoleDtos.StateResponse;
import com.cnsportiot.edge.service.CaptureService;
import com.cnsportiot.edge.service.LessonContextService;
import com.cnsportiot.edge.service.SessionService;
import com.cnsportiot.edge.storage.DiskSpace;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class CaptureServiceImpl implements CaptureService {

    private static final Logger log = LoggerFactory.getLogger(CaptureServiceImpl.class);

    private final EdgeProperties props;
    private final CameraRegistry registry;
    private final CaptureManager captureManager;
    private final RecordingManager recordingManager;
    private final MediaMtxManager mediaMtx;
    private final FfmpegCommandBuilder commandBuilder;
    private final SessionService sessionService;
    private final LessonContextService lessonContextService;
    private final CaptureSourceRegistry sources;

    public CaptureServiceImpl(EdgeProperties props,
                              CameraRegistry registry,
                              CaptureManager captureManager,
                              RecordingManager recordingManager,
                              MediaMtxManager mediaMtx,
                              FfmpegCommandBuilder commandBuilder,
                              SessionService sessionService,
                              LessonContextService lessonContextService,
                              CaptureSourceRegistry sources) {
        this.props = props;
        this.registry = registry;
        this.captureManager = captureManager;
        this.recordingManager = recordingManager;
        this.mediaMtx = mediaMtx;
        this.commandBuilder = commandBuilder;
        this.sessionService = sessionService;
        this.lessonContextService = lessonContextService;
        this.sources = sources;
    }

    /** 应用就绪后自动拉起:先 mediamtx,就绪后再推流,顺序不能反 */
    @EventListener(ApplicationReadyEvent.class)
    @Override
    public void startAll() {
        try {
            mediaMtx.start();
            captureManager.startAll();
        } catch (RuntimeException e) {
            log.error("采集自动启动失败,可经 /local/capture/restart 手动重试", e);
        }
    }

    @Override
    public void restart(String camId) {
        if (camId == null || camId.isBlank()) {
            // 不再无条件重启全部机位:那会杀掉正在推流的 publisher,mediamtx 路径消失,
            // 正在读流的 CV / 录制被强制断开(上课瞬间断流 → 收不到事件)。
            // 改为幂等“确保就绪”:活着的机位保持不动(不打断已有 reader),只补起挂掉的。
            captureManager.startAll();   // start() 对 alive 的机位跳过,不触碰健康流
        } else {
            captureManager.restart(camId);   // 指定机位:显式强制重启,用于操作台修单路卡死
        }
    }

    @Override
    public StateResponse state() {
        long stale = registry.staleFrameMillis();

        List<CameraState> cameras = registry.all().stream()
                .map(cam -> toCameraState(cam, registry.status(cam.camId()), stale))
                .toList();

        Map<String, ProcessState> processes = new LinkedHashMap<>();
        registry.all().forEach(cam ->
                processes.put(cam.camId(), captureManager.stateOf(cam.camId())));

        return new StateResponse(
                props.getEdgeId(),
                lessonContextService.current(),
                sessionService.current(),
                cameras,
                new CaptureState(mediaMtx.state(), recordingManager.recording(), processes,
                        sources.current().map(sim -> new SimulationState(new java.util.TreeMap<>(sim.relativeName()),
                                sim.startSeconds(), sim.transcode(), sim.loop(), sim.since())).orElse(null)),
                diskState());
    }

    private CameraState toCameraState(CameraDescriptor cam, CameraStatus st, long stale) {
        return new CameraState(
                cam.camId(), cam.role(), cam.anchor(),
                st.online(stale), st.signal(stale), st.fps(),
                captureManager.stateOf(cam.camId()),
                commandBuilder.rtspUrl(cam.camId()));
    }

    private DiskState diskState() {
        // 按配置的编码码率 × 机位数估算(原固定按四路 8 Mbps);降码率后剩余分钟数随之变化
        Path root = Path.of(props.getDataRoot());
        long free = DiskSpace.usableBytes(root);
        long total = DiskSpace.totalBytes(root);
        long minutes = free / DiskSpace.recordBytesPerSecond(props) / 60;
        return new DiskState(free, total, minutes);
    }
}

