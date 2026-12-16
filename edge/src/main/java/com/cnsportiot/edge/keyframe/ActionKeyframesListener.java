package com.cnsportiot.edge.keyframe;

import com.cnsportiot.edge.cloudsync.LiveActionListener;
import com.cnsportiot.edge.domain.enums.SessionState;
import com.cnsportiot.edge.dto.SessionDtos.SessionResponse;
import com.cnsportiot.edge.identity.IdentityBindingStore;
import com.cnsportiot.edge.realtime.EdgeEvent;
import com.cnsportiot.edge.realtime.EdgeEventPublisher;
import com.cnsportiot.edge.realtime.WsEventType;
import com.cnsportiot.edge.realtime.WsEvents.ActionKeyframes;
import com.cnsportiot.edge.realtime.WsEvents.Keyframe;
import com.cnsportiot.edge.rules.CheckpointProperties;
import com.cnsportiot.edge.service.SessionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 出手关键帧接线:订阅算法的 actionFinalized,事件里带 {@code keyframes} 时,
 * 把图片转存到 edge({@link KeyframeStore})、套上检查点标注({@link KeyframeHighlighter}),
 * 发一条 {@link WsEventType#ACTION_KEYFRAMES} 给大屏和操作台。
 *
 * <p>与 {@code LiveActionListener} 并列订阅同一事件,互不依赖:那边负责 actionFocus、提示与落库,
 * 这边只负责图。旧版算法不带 {@code keyframes} 字段时不发任何东西,前端沿用 actionFocus 与示意图;
 * 带了但为空列表时照常发,keyframes 为空,前端据此退回示意图,不会把上一个人的图留在这一个人名下。
 */
@Component
public class ActionKeyframesListener {

    private static final Logger log = LoggerFactory.getLogger(ActionKeyframesListener.class);

    /** 与 cloud /api/meta/vocabulary 的 actions[].label 一致 */
    private static final Map<String, String> ACTION_LABELS = Map.of(
            "free_throw", "罚篮",
            "jump_shot", "跳投",
            "layup", "上篮",
            "triple_threat", "突破",
            "pass", "传球");

    private final KeyframeProperties props;
    private final KeyframeStore store;
    private final KeyframeHighlighter highlighter;
    private final IdentityBindingStore bindings;
    private final SessionService sessionService;
    private final EdgeEventPublisher publisher;
    private final ObjectMapper objectMapper;

    public ActionKeyframesListener(KeyframeProperties props, KeyframeStore store, CheckpointProperties rules,
                                   IdentityBindingStore bindings, SessionService sessionService,
                                   EdgeEventPublisher publisher, ObjectMapper objectMapper) {
        this.props = props;
        this.store = store;
        this.highlighter = new KeyframeHighlighter(rules);
        this.bindings = bindings;
        this.sessionService = sessionService;
        this.publisher = publisher;
        this.objectMapper = objectMapper;
    }

    @EventListener
    public void onEdgeEvent(EdgeEvent event) {
        if (event.type() != WsEventType.ACTION_FINALIZED || !props.isEnabled()) {
            return;
        }
        try {
            JsonNode n = event.payload() instanceof JsonNode jn ? jn : objectMapper.valueToTree(event.payload());
            JsonNode raw = n.get("keyframes");
            if (raw == null || !raw.isArray()) {
                return;
            }
            publisher.publish(WsEventType.ACTION_KEYFRAMES, build(n, raw));
        } catch (RuntimeException e) {
            // 关键帧只是展示增强,出错不能影响同一事件的其他订阅方
            log.warn("出手关键帧处理失败,忽略: {}", e.toString());
        }
    }

    ActionKeyframes build(JsonNode n, JsonNode raw) {
        String localId = text(n, "student_id");
        String globalId = text(n, "global_id");
        String actionType = text(n, "action_type");
        Double releaseMs = num(n, "release_ms");
        Double startMs = num(n, "start_ms");

        // 归属口径与 LiveActionListener 一致:绑定按课程查(人脸库是课程级的),
        // 回显的会话不属于当前课次时只上屏,不归属身份,也不存进当前录制目录
        SessionResponse current = sessionService.current();
        LiveActionListener.Scope scope = LiveActionListener.scopeOf(text(n, "session_id"), current);
        Optional<IdentityBindingStore.Binding> bound = scope.foreign() || scope.bindKey() == null
                ? Optional.empty() : bindings.resolve(scope.bindKey(), globalId, localId);
        UUID recordingId = !scope.foreign() && current != null
                && (current.state() == SessionState.RECORDING || current.state() == SessionState.PAUSED)
                ? current.sessionId() : null;

        String actionId = text(n, "action_id");
        if (actionId == null) {
            Double anchor = releaseMs != null ? releaseMs : startMs;
            actionId = (localId == null ? "unknown" : localId) + "-" + (anchor == null ? 0 : Math.round(anchor));
        }

        List<Keyframe> keyframes = new ArrayList<>();
        for (JsonNode kf : raw) {
            String kind = text(kf, "kind");
            if (kind == null) {
                continue;
            }
            Optional<KeyframeStore.Stored> stored = store.store(text(kf, "path"), text(kf, "image_b64"),
                    recordingId, actionId, kind);
            if (stored.isEmpty()) {
                continue;
            }
            Double tMs = num(kf, "t_ms");
            Map<String, Double> angles = anglesOf(kf.get("angles"));
            if (angles.isEmpty() && tMs != null) {
                angles = nearestAngles(n.get("angles"), tMs);
            }
            keyframes.add(new Keyframe(
                    kind,
                    text(kf, "label"),
                    stored.get().url(),
                    tMs,
                    text(kf, "camera"),
                    integer(kf, "width"),
                    integer(kf, "height"),
                    keypoints(kf.get("keypoints")),
                    angles,
                    highlighter.highlight(actionType, kind, angles, text(kf, "shooting_hand"))));
        }
        keyframes.sort(Comparator.comparing(Keyframe::tMs, Comparator.nullsLast(Comparator.naturalOrder())));

        String displayName = bound.map(IdentityBindingStore.Binding::displayName)
                .filter(s -> !s.isBlank()).orElse(localId);
        return new ActionKeyframes(
                actionId,
                recordingId,
                bound.map(IdentityBindingStore.Binding::studentId).map(ActionKeyframesListener::uuid).orElse(null),
                displayName,
                bound.map(IdentityBindingStore.Binding::studentNo).orElse(null),
                localId,
                globalId,
                actionType,
                actionType == null ? null : ACTION_LABELS.getOrDefault(actionType, actionType),
                bool(n, "made"),
                releaseMs,
                keyframes,
                OffsetDateTime.now());
    }

    // ---- 解析 ----

    private static Map<String, Double> anglesOf(JsonNode node) {
        Map<String, Double> out = new LinkedHashMap<>();
        if (node == null || !node.isObject()) {
            return out;
        }
        for (Map.Entry<String, JsonNode> e : node.properties()) {
            if (e.getValue() != null && e.getValue().isNumber() && !"t_ms".equals(e.getKey())) {
                double v = e.getValue().asDouble();
                if (Double.isFinite(v)) {
                    out.put(e.getKey(), v);
                }
            }
        }
        return out;
    }

    /** 关键帧没自带关节角时,取事件 angles[] 中离该帧最近(60ms 内)的一行 */
    private static Map<String, Double> nearestAngles(JsonNode rows, double tMs) {
        if (rows == null || !rows.isArray()) {
            return Map.of();
        }
        JsonNode best = null;
        double bestD = Double.MAX_VALUE;
        for (JsonNode row : rows) {
            Double t = num(row, "t_ms");
            if (t != null && Math.abs(t - tMs) < bestD) {
                bestD = Math.abs(t - tMs);
                best = row;
            }
        }
        return best != null && bestD <= 60.0 ? anglesOf(best) : Map.of();
    }

    private static List<double[]> keypoints(JsonNode node) {
        if (node == null || !node.isArray()) {
            return null;
        }
        List<double[]> out = new ArrayList<>();
        for (JsonNode p : node) {
            if (!p.isArray() || p.size() < 2) {
                return null;   // 结构不对就整组不要,免得前端画出错位的骨架
            }
            out.add(new double[]{p.get(0).asDouble(), p.get(1).asDouble(), p.size() > 2 ? p.get(2).asDouble() : 1.0});
        }
        return out.size() == 17 ? out : null;
    }

    private static String text(JsonNode n, String key) {
        JsonNode v = n == null ? null : n.get(key);
        return v == null || v.isNull() ? null : v.asText(null);
    }

    private static Double num(JsonNode n, String key) {
        JsonNode v = n == null ? null : n.get(key);
        return v == null || !v.isNumber() ? null : v.asDouble();
    }

    private static Integer integer(JsonNode n, String key) {
        JsonNode v = n == null ? null : n.get(key);
        return v == null || !v.isNumber() ? null : v.asInt();
    }

    private static Boolean bool(JsonNode n, String key) {
        JsonNode v = n == null ? null : n.get(key);
        return v == null || !v.isBoolean() ? null : v.asBoolean();
    }

    private static UUID uuid(String s) {
        try {
            return s == null || s.isBlank() ? null : UUID.fromString(s.strip());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
