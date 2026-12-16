package com.cnsportiot.cloud.harness.memory;

import com.cnsportiot.cloud.domain.entity.StudentMemory;
import com.cnsportiot.cloud.domain.enums.MemoryKind;
import com.cnsportiot.cloud.domain.enums.MemorySource;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** 记忆相关的出参。工具直接把它们回注给模型,字段名即含义 */
public final class MemoryDtos {

    private MemoryDtos() {}

    /** 一条被召回的学情记忆 */
    public record RecalledMemory(
            UUID memoryId,
            MemoryKind kind,
            String content,
            String actionType,
            String checkpointId,
            MemorySource source,
            double score,
            OffsetDateTime lastConfirmedAt) {

        static RecalledMemory of(StudentMemory m, double score) {
            return new RecalledMemory(m.getId(), m.getKind(), m.getContent(), m.getActionType(),
                    m.getCheckpointId(), m.getSource(), Math.round(score * 1000.0) / 1000.0, m.getLastConfirmedAt());
        }
    }

    /** 某学生当前的学情记忆 */
    public record StudentMemoryView(UUID studentId, List<RecalledMemory> memories, String note) {}

    /**
     * 写入一条学情记忆的入参。
     *
     * @param importance 0..1,为空取默认值
     */
    public record RememberCommand(
            UUID studentId,
            MemoryKind kind,
            String content,
            String actionType,
            String checkpointId,
            Double importance,
            MemorySource source,
            UUID createdBy) {}
}
