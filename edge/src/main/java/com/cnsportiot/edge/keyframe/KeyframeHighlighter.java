package com.cnsportiot.edge.keyframe;

import com.cnsportiot.edge.realtime.WsEvents.KeyframeHighlight;
import com.cnsportiot.edge.rules.CheckpointProperties;
import com.cnsportiot.edge.rules.CheckpointRule;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把检查点词表套到关键帧上:这一帧对应哪些检查点、实测值多少、在不在达标带内、标在哪个关节。
 *
 * <p>只做展示用的标注,不产生提示也不落库。提示仍由规则引擎按相位代表帧评估并带冷却,
 * 两者取帧不同,数值可能相差几度,以提示为准。
 *
 * <p>关键帧与相位的对应:蓄力帧(load)对应 load、takeoff、gather 相位的检查点,出手帧(release)只对应 release,
 * 传球与三威胁的动作帧(action)对应 action。set、follow_through、finish 这些相位的检查点不标:
 * 它们发生在两张关键帧之外,拿关键帧上的数值去比会误导。
 */
public class KeyframeHighlighter {

    private static final Map<String, Set<String>> PHASES_OF_KIND = Map.of(
            "load", Set.of("load", "takeoff", "gather"),
            "release", Set.of("release"),
            "action", Set.of("action"));

    // COCO-17 下标
    private static final int L_ELBOW = 7, R_ELBOW = 8, L_WRIST = 9, R_WRIST = 10, L_KNEE = 13, R_KNEE = 14;

    private final CheckpointProperties rules;

    public KeyframeHighlighter(CheckpointProperties rules) {
        this.rules = rules;
    }

    /**
     * @param actionType   动作类型
     * @param kind         关键帧类型
     * @param angles       该帧关节角,键同算法 angle_keys
     * @param shootingHand 出手手 right / left;未知按右手
     */
    public List<KeyframeHighlight> highlight(String actionType, String kind, Map<String, Double> angles,
                                             String shootingHand) {
        List<KeyframeHighlight> out = new ArrayList<>();
        Set<String> phases = PHASES_OF_KIND.get(kind);
        if (phases == null || actionType == null || rules == null || rules.getCheckpoints() == null) {
            return out;
        }
        boolean left = "left".equalsIgnoreCase(shootingHand);
        for (CheckpointRule r : rules.getCheckpoints()) {
            if (!r.isEnabled() || r.getMetric() == null || !phases.contains(r.getPhase())) {
                continue;
            }
            if (!actionType.equals(r.getActionType())) {
                continue;   // 通配 "*" 的多为安全项,不对应某一张关键帧
            }
            Measure m = measure(r.getMetric(), angles == null ? Map.of() : angles, left);
            if (m == null) {
                continue;   // 关键帧上量不出来的指标(出手高度、躯干前倾等)不标
            }
            out.add(new KeyframeHighlight(r.getId(), r.getCheckpointLabel(), r.getMetric(),
                    m.value == null ? null : Math.round(m.value * 10.0) / 10.0,
                    r.getMin(), r.getMax(), r.getUnit(), status(m.value, r.getMin(), r.getMax()),
                    m.joint, r.isSafety()));
        }
        return out;
    }

    private record Measure(Double value, Integer joint) {}

    /** 与 LiveActionListener 把算法关节角折成 measured 的口径一致 */
    private static Measure measure(String metric, Map<String, Double> a, boolean leftHand) {
        switch (metric) {
            case "elbow_angle": {
                Double v = first(a, "shooting_elbow", leftHand ? "left_elbow" : "right_elbow",
                        leftHand ? "right_elbow" : "left_elbow");
                return new Measure(v, leftHand ? L_ELBOW : R_ELBOW);
            }
            case "wrist_angle": {
                Double v = first(a, "shooting_wrist", leftHand ? "left_wrist" : "right_wrist",
                        leftHand ? "right_wrist" : "left_wrist");
                return new Measure(v, leftHand ? L_WRIST : R_WRIST);
            }
            case "knee_angle": {
                Double r = a.get("right_knee");
                Double l = a.get("left_knee");
                if (r != null && (l == null || r <= l)) {
                    return new Measure(r, R_KNEE);
                }
                if (l != null) {
                    return new Measure(l, L_KNEE);
                }
                return new Measure(null, leftHand ? L_KNEE : R_KNEE);
            }
            default:
                return null;
        }
    }

    private static Double first(Map<String, Double> a, String... keys) {
        for (String k : keys) {
            Double v = a.get(k);
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    static String status(Double value, Double min, Double max) {
        if (value == null) {
            return "UNKNOWN";
        }
        if (min != null && value < min) {
            return "LOW";
        }
        if (max != null && value > max) {
            return "HIGH";
        }
        return "OK";
    }
}
