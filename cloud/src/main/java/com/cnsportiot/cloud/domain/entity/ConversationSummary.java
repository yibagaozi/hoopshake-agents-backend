package com.cnsportiot.cloud.domain.entity;

import com.cnsportiot.cloud.domain.common.AuditableEntity;
import com.cnsportiot.cloud.domain.enums.ChatSurface;
import jakarta.persistence.*;
import lombok.*;

import java.util.UUID;

/**
 * 会话滚动摘要:滑出上下文窗口的较旧轮次被压缩成的文本,每个会话最多一行。
 *
 * <p>{@code uptoMessageId} 是游标:摘要已覆盖到哪条消息(含)。下次压缩只取它之后、
 * 且已滑出窗口的消息,与旧摘要合并成新摘要。
 */
@Entity
@Table(name = "conversation_summary", uniqueConstraints =
        @UniqueConstraint(name = "uk_conversation_summary_session", columnNames = "session_id"))
@Getter @Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class ConversationSummary extends AuditableEntity {

    /** chat_session / teacher_chat_session / ops_chat_session 之一的 id,无外键 */
    @Column(name = "session_id", nullable = false)
    private UUID sessionId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private ChatSurface surface;

    @Column(nullable = false, columnDefinition = "text")
    private String summary;

    @Column(name = "upto_message_id", nullable = false)
    private UUID uptoMessageId;

    @Column(name = "summary_tokens")
    private Integer summaryTokens;

    @Column(name = "compaction_count", nullable = false)
    @Builder.Default
    private int compactionCount = 0;
}
