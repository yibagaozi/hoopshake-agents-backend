package com.cnsportiot.edge.capture;

import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;

import com.cnsportiot.edge.capture.source.CaptureSourceRegistry;

import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.edge.camera.CameraRegistry;
import com.cnsportiot.edge.domain.CameraDescriptor;
import com.cnsportiot.edge.domain.CameraStatus;
import com.cnsportiot.edge.domain.enums.ProcessState;
import com.cnsportiot.edge.exception.EdgeErrorCode;
import com.cnsportiot.edge.process.ManagedProcess;
import com.cnsportiot.edge.process.ProcessSpec;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 四路采集进程的托管:每路一个 ffmpeg,常驻推流,与录制解耦 */
@Component
public class CaptureManager {

    private static final Logger log = LoggerFactory.getLogger(CaptureManager.class);

    private final CameraRegistry registry;
    private final FfmpegCommandBuilder commandBuilder;
    private final MediaMtxManager mediaMtx;
    private final TaskExecutor captureIoExecutor;
    private final CaptureSourceRegistry sources;

    private final Map<String, ManagedProcess> processes = new ConcurrentHashMap<>();

    public CaptureManager(CameraRegistry registry,
                          FfmpegCommandBuilder commandBuilder,
                          MediaMtxManager mediaMtx,
                          TaskExecutor captureIoExecutor,
                          CaptureSourceRegistry sources) {
        this.registry = registry;
        this.commandBuilder = commandBuilder;
        this.mediaMtx = mediaMtx;
        this.captureIoExecutor = captureIoExecutor;
        this.sources = sources;
    }

    /** 启动全部机位;必须先确保 mediamtx 就绪,否则 ffmpeg 推流会连不上 */
    public void startAll() {
        if (!mediaMtx.awaitReady()) {
            throw new BusinessException(EdgeErrorCode.MEDIAMTX_NOT_READY);
        }
        registry.all().forEach(cam -> start(cam.camId()));
    }

    public void start(String camId) {
        CameraDescriptor cam = registry.descriptor(camId);
        CameraStatus status = registry.status(camId);
        if (sources.simulated() && sources.fileFor(camId).isEmpty()) {
            // 本地视频模拟中,没有分配视频的机位不推流;否则会去开一个可能并不存在的摄像头,反复失败重启
            stop(camId);
            log.info("本地视频模拟中,机位 {} 未分配视频,不推流", camId);
            return;
        }

        processes.compute(camId, (id, existing) -> {
            if (existing != null && existing.alive()) {
                return existing;
            }
            ManagedProcess p = new ManagedProcess(new ProcessSpec(
                    "capture-" + id,
                    commandBuilder.capture(cam),
                    null, null,
                    stdout -> captureIoExecutor.execute(
                            new FfmpegProgressReader(stdout, status, sources.nominalFps(id))),
                    stderr -> captureIoExecutor.execute(new BlackdetectReader(stderr, status)),
                    true, 5));
            captureIoExecutor.execute(p);
            status.captureState(ProcessState.STARTING);
            log.info("采集进程已提交: {}", id);
            return p;
        });
    }

    public void stop(String camId) {
        ManagedProcess p = processes.remove(camId);
        if (p != null) {
            p.stop();
            registry.status(camId).captureState(ProcessState.STOPPED);
        }
    }

    public void restart(String camId) {
        stop(camId);
        start(camId);
    }

    /**
     * 采集来源切换后调用:先停掉全部采集进程,再按新的来源逐路启动。
     * 必须整体重来:正在推流的进程不会感知来源变化。
     */
    public synchronized void applySources() {
        if (!mediaMtx.awaitReady()) {
            throw new BusinessException(EdgeErrorCode.MEDIAMTX_NOT_READY);
        }
        registry.all().forEach(cam -> stop(cam.camId()));
        registry.all().forEach(cam -> start(cam.camId()));
    }

    /** mediamtx 重启后调用:ffmpeg 的 RTSP 连接已断且不会自愈,必须全部重推 */
    public void restartAll() {
        registry.all().forEach(cam -> restart(cam.camId()));
    }

    public ProcessState stateOf(String camId) {
        ManagedProcess p = processes.get(camId);
        return p == null ? ProcessState.STOPPED : p.state();
    }

    public boolean anyRunning() {
        return processes.values().stream().anyMatch(ManagedProcess::alive);
    }

    /**
     * 应用一开始关闭就停掉采集。销毁顺序里 @PreDestroy 来得较晚,在那之前各路的自动重启循环仍会拉起 ffmpeg;
     * 场边快速重启时,旧实例的这些进程会和新实例抢同一路 RTSP 推流,MediaMTX 反复替换推流方,
     * 恰好在这段时间开始的录像会读到一半被断开。
     */
    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() {
        shutdown();
    }

    @PreDestroy
    public void shutdown() {
        processes.values().forEach(ManagedProcess::stop);
        processes.clear();
    }
}

