package com.cnsportiot.edge.dto;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** 课后批处理与出云的状态 */
public final class BatchDtos {

    private BatchDtos() {
    }

    /**
     * 一段录制的课后处理状态。
     *
     * @param state           批处理状态:NONE(从未跑过)/ QUEUED / RUNNING / SUCCEEDED / FAILED /
     *                        INTERRUPTED(排队或运行期间场边程序重启,需要重新触发)
     * @param trigger         最近一次由什么触发:auto(下课自动)/ manual / backlog(批量补跑)
     * @param attempts        已尝试的批处理次数
     * @param message         最近一次失败或中断的原因
     * @param rawAvailable    录像文件是否还在(被保留清理删掉之后无法再跑批处理)
     * @param handoff         算法交接文件 cloud/ingest.json 是否存在
     * @param published       出云结果:true 全部成功,false 有步骤失败,null 尚未出云
     * @param publishAttempts 已尝试的出云次数
     * @param processable     现在能否触发批处理
     * @param note            不能触发时的原因,或其他提示
     */
    public record BatchStatus(
            UUID sessionId,
            UUID lessonId,
            UUID occurrenceId,
            OffsetDateTime startedAt,
            OffsetDateTime endedAt,
            String state,
            String trigger,
            int attempts,
            OffsetDateTime queuedAt,
            OffsetDateTime batchStartedAt,
            OffsetDateTime batchFinishedAt,
            Integer exitCode,
            String message,
            boolean rawAvailable,
            boolean handoff,
            Boolean published,
            int publishAttempts,
            OffsetDateTime publishedAt,
            boolean processable,
            String note) {
    }

    /** 批处理总览:开关、是否有任务在跑、各录制状态(最近下课的在前) */
    public record BatchOverview(
            boolean enabled,
            boolean commandConfigured,
            boolean autoOnStop,
            int running,
            int pending,
            List<BatchStatus> sessions) {
    }

    public record Skipped(UUID sessionId, String reason) {
    }

    /** 批量补跑的结果:哪些已排队,哪些被跳过及原因 */
    public record BatchSubmitResult(List<UUID> queued, List<Skipped> skipped) {
    }
}
