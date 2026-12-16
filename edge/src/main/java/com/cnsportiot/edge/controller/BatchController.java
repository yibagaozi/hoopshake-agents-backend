package com.cnsportiot.edge.controller;

import com.cnsportiot.contracts.common.ApiResponse;
import com.cnsportiot.edge.cloudsync.CloudOutbox;
import com.cnsportiot.edge.cloudsync.SessionBatchOrchestrator;
import com.cnsportiot.edge.dto.BatchDtos.BatchOverview;
import com.cnsportiot.edge.dto.BatchDtos.BatchStatus;
import com.cnsportiot.edge.dto.BatchDtos.BatchSubmitResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * 课后批处理与出云:查看各段录制的处理状态、单段触发、批量补跑、直接出云;以及课堂事件待发队列的现状。
 *
 * <p>批处理线程只有一个,排上队的录制依次运行。上课录制期间默认拒绝手动触发与批量补跑
 * (与直播推理争用 GPU),确需运行时带 {@code force=true}。
 */
@RestController
public class BatchController {

    private final SessionBatchOrchestrator orchestrator;
    private final CloudOutbox outbox;

    public BatchController(SessionBatchOrchestrator orchestrator, CloudOutbox outbox) {
        this.orchestrator = orchestrator;
        this.outbox = outbox;
    }

    /** 批处理总览:开关、在跑数量、待处理数量、最近 limit 段录制的状态 */
    @GetMapping("/local/batch")
    public ApiResponse<BatchOverview> overview(@RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(orchestrator.overview(Math.min(Math.max(limit, 1), 500)));
    }

    /** 批量补跑:已下课、录像还在、还没有交接文件的录制,按下课时间从早到晚排队,最多 limit 段 */
    @PostMapping("/local/batch/process-pending")
    public ApiResponse<BatchSubmitResult> processPending(@RequestParam(defaultValue = "5") int limit,
                                                         @RequestParam(defaultValue = "false") boolean force) {
        return ApiResponse.ok(orchestrator.processPending(Math.min(Math.max(limit, 1), 8), force));
    }

    /** 某段录制的处理状态 */
    @GetMapping("/local/session/{sessionId}/batch")
    public ApiResponse<BatchStatus> status(@PathVariable UUID sessionId) {
        return ApiResponse.ok(orchestrator.status(sessionId));
    }

    /** 对某段录制跑算法批处理,成功后自动出云。需已启用批处理并配置命令 */
    @PostMapping("/local/session/{sessionId}/process")
    public ApiResponse<BatchStatus> process(@PathVariable UUID sessionId,
                                            @RequestParam(defaultValue = "false") boolean force) {
        return ApiResponse.ok(orchestrator.triggerProcess(sessionId, force));
    }

    /** 把已有的交接文件直接出云,不跑批处理(算法已手工跑好,或上次出云失败想立即重试) */
    @PostMapping("/local/session/{sessionId}/publish")
    public ApiResponse<BatchStatus> publish(@PathVariable UUID sessionId) {
        orchestrator.triggerPublish(sessionId);
        return ApiResponse.ok(orchestrator.status(sessionId));
    }

    /** 课堂事件待发队列:待发条数、已送达、被云端拒绝、因过期或队列满放弃的条数、最近一次失败原因 */
    @GetMapping("/local/outbox")
    public ApiResponse<CloudOutbox.Stats> outbox() {
        return ApiResponse.ok(outbox.stats());
    }
}
