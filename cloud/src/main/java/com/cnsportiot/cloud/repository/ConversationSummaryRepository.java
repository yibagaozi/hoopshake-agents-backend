package com.cnsportiot.cloud.repository;

import com.cnsportiot.cloud.domain.entity.ConversationSummary;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface ConversationSummaryRepository extends JpaRepository<ConversationSummary, UUID> {

    Optional<ConversationSummary> findBySessionId(UUID sessionId);
}
