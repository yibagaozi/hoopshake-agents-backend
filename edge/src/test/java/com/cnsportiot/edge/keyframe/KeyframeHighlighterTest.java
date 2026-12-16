package com.cnsportiot.edge.keyframe;

import com.cnsportiot.edge.realtime.WsEvents.KeyframeHighlight;
import com.cnsportiot.edge.rules.CheckpointProperties;
import com.cnsportiot.edge.rules.CheckpointRule;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 关键帧标注:按关键帧对应的相位挑检查点,量出数值、判定达标、定位关节 */
class KeyframeHighlighterTest {

    private static CheckpointRule rule(String id, String action, String phase, String metric, Double min, Double max) {
        CheckpointRule r = new CheckpointRule();
        r.setId(id);
        r.setActionType(action);
        r.setPhase(phase);
        r.setMetric(metric);
        r.setMin(min);
        r.setMax(max);
        r.setCheckpointLabel(id);
        return r;
    }

    private static KeyframeHighlighter highlighter() {
        CheckpointProperties p = new CheckpointProperties();
        p.setCheckpoints(List.of(
                rule("ft.load.knee", "free_throw", "load", "knee_angle", 110.0, 140.0),
                rule("ft.set.elbow", "free_throw", "set", "elbow_angle", 70.0, 100.0),
                rule("ft.release.elbow", "free_throw", "release", "elbow_angle", 160.0, 180.0),
                rule("ft.release.wrist", "free_throw", "release", "wrist_angle", 30.0, null),
                rule("ft.release.height", "free_throw", "release", "release_height", 1.0, null),
                rule("ft.follow.elbow", "free_throw", "follow_through", "elbow_angle", 165.0, 180.0),
                rule("js.release.elbow", "jump_shot", "release", "elbow_angle", 160.0, 180.0),
                rule("safety.trunk_lean", "*", "release", "trunk_lean", null, 30.0)));
        return new KeyframeHighlighter(p);
    }

    private static KeyframeHighlight byId(List<KeyframeHighlight> hs, String id) {
        return hs.stream().filter(h -> h.checkpointId().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void loadFrame_marksKneeOnTheMoreBentSide_andSkipsOtherPhases() {
        List<KeyframeHighlight> hs = highlighter().highlight("free_throw", "load",
                Map.of("right_knee", 100.0, "left_knee", 121.4), "right");

        assertThat(hs).extracting(KeyframeHighlight::checkpointId).containsExactly("ft.load.knee");
        KeyframeHighlight knee = hs.get(0);
        assertThat(knee.value()).isEqualTo(100.0);
        assertThat(knee.status()).isEqualTo("LOW");
        assertThat(knee.jointIndex()).isEqualTo(14);
    }

    @Test
    void releaseFrame_marksShootingElbowAndWrist_skipsUnmeasurableAndWildcards() {
        List<KeyframeHighlight> hs = highlighter().highlight("free_throw", "release",
                Map.of("shooting_elbow", 150.04), "right");

        assertThat(hs).extracting(KeyframeHighlight::checkpointId)
                .containsExactlyInAnyOrder("ft.release.elbow", "ft.release.wrist");
        assertThat(byId(hs, "ft.release.elbow").value()).isEqualTo(150.0);
        assertThat(byId(hs, "ft.release.elbow").status()).isEqualTo("LOW");
        assertThat(byId(hs, "ft.release.elbow").jointIndex()).isEqualTo(8);
        assertThat(byId(hs, "ft.release.wrist").status()).isEqualTo("UNKNOWN");
        assertThat(byId(hs, "ft.release.wrist").jointIndex()).isEqualTo(10);
    }

    @Test
    void leftHandedShooter_usesLeftJoints() {
        List<KeyframeHighlight> hs = highlighter().highlight("free_throw", "release",
                Map.of("left_elbow", 170.0, "right_elbow", 120.0), "left");
        KeyframeHighlight elbow = byId(hs, "ft.release.elbow");
        assertThat(elbow.value()).isEqualTo(170.0);
        assertThat(elbow.status()).isEqualTo("OK");
        assertThat(elbow.jointIndex()).isEqualTo(7);
    }

    @Test
    void unknownKindOrAction_givesNothing_andStatusBoundsAreInclusive() {
        assertThat(highlighter().highlight("free_throw", "follow", Map.of(), null)).isEmpty();
        assertThat(highlighter().highlight(null, "release", Map.of(), null)).isEmpty();
        assertThat(highlighter().highlight("layup", "release", Map.of("shooting_elbow", 170.0), null)).isEmpty();
        assertThat(KeyframeHighlighter.status(160.0, 160.0, 180.0)).isEqualTo("OK");
        assertThat(KeyframeHighlighter.status(180.0, 160.0, 180.0)).isEqualTo("OK");
        assertThat(KeyframeHighlighter.status(181.0, 160.0, 180.0)).isEqualTo("HIGH");
    }
}
