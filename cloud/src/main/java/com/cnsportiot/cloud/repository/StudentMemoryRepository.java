package com.cnsportiot.cloud.repository;

import com.cnsportiot.cloud.domain.entity.StudentMemory;
import com.cnsportiot.cloud.domain.enums.MemoryKind;
import com.cnsportiot.cloud.domain.enums.MemoryStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface StudentMemoryRepository extends JpaRepository<StudentMemory, UUID> {

    /** 召回候选:某学生的有效记忆,最近确认的在前 */
    List<StudentMemory> findByStudentIdAndStatusOrderByLastConfirmedAtDesc(UUID studentId, MemoryStatus status);

    /** 按(学生, 检查点)定位弱点记忆,用于确认或推翻 */
    List<StudentMemory> findByStudentIdAndCheckpointIdAndKindAndStatus(UUID studentId, String checkpointId,
                                                                       MemoryKind kind, MemoryStatus status);
}
