package com.cnsportiot.edge.rules;

import com.cnsportiot.edge.cloudsync.CloudOutbox;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 即时反馈上云:{@link RuleHit} 转成云端 {@code /api/ingest/feedback} 的条目后交给待发队列。
 * 队列先落盘再按录制分批投递,断网或云端不可用时保留重试(此前失败即丢弃整批);eventId 幂等,重复投递不重复入库。
 */
@Component
public class FeedbackForwarder {

    private final CloudOutbox outbox;

    public FeedbackForwarder(CloudOutbox outbox) {
        this.outbox = outbox;
    }

    public void enqueue(UUID sessionId, RuleHit hit) {
        outbox.submit(CloudOutbox.Kind.FEEDBACK, sessionId, toItem(hit));
    }

    /** 转成云端 InstantFeedbackBatchRequest.Item 的 JSON 形状(字段名对齐)。 */
    private static Map<String, Object> toItem(RuleHit h) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("eventId", h.eventId());
        m.put("studentId", h.studentId().toString());
        m.put("occurredAt", h.occurredAt().toString());
        if (h.timestampMs() != null) {
            m.put("timestampMs", h.timestampMs());
        }
        m.put("actionType", h.actionType());
        m.put("checkpointId", h.checkpointId());
        m.put("severity", h.severity().name());
        m.put("cueText", h.cueText());
        m.put("measured", Map.of(h.metric(), h.value()));
        if (h.confidence() != null) {
            m.put("confidence", h.confidence());
        }
        if (h.sourceCamera() != null) {
            m.put("sourceCamera", h.sourceCamera());
        }
        return m;
    }
}
