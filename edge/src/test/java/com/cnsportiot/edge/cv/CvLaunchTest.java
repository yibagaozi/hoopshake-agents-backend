package com.cnsportiot.edge.cv;

import com.cnsportiot.contracts.id.OccurrenceIds;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 直播推理的三种作用域与命令行占位符 */
class CvLaunchTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final UUID LESSON = UUID.fromString("cccccccc-0000-0000-0000-000000000001");
    private static final UUID REC = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001");

    @Test
    void forRecording_givesTypedKeysPerScope() {
        UUID occ = OccurrenceIds.of(LESSON, LocalDate.of(2026, 10, 14));
        CvLaunch l = CvLaunch.forRecording(LESSON, occ, REC);

        assertThat(l.lessonKey("live")).isEqualTo(LESSON.toString());
        assertThat(l.occurrenceKey("live")).isEqualTo("occ_" + occ);
        assertThat(l.recordingKey()).isEqualTo("rec_" + REC);
    }

    // 操作台手动启动传课程 id:课次取今天,与上课自动拉起的参数一致,不会因手动重启换目录
    @Test
    void manual_withLessonId_usesTodaysOccurrence() {
        CvLaunch l = CvLaunch.manual(LESSON.toString(), ZONE);

        assertThat(l.lessonId()).isEqualTo(LESSON);
        assertThat(l.occurrenceId()).isEqualTo(OccurrenceIds.of(LESSON, LocalDate.now(ZONE)));
        assertThat(l.recordingKey()).isEmpty();
        assertThat(CvLaunch.manual("les_" + LESSON, ZONE).lessonId()).isEqualTo(LESSON);
    }

    // 开发用会话名与不带参数:行为与改造前一致,三个键都是同一个会话名
    @Test
    void manual_withDevSessionOrNothing_keepsLegacyBehaviour() {
        CvLaunch dev = CvLaunch.manual("live_test", ZONE);
        assertThat(dev.lessonKey("live")).isEqualTo("live_test");
        assertThat(dev.occurrenceKey("live")).isEqualTo("live_test");

        CvLaunch none = CvLaunch.manual(null, ZONE);
        assertThat(none.lessonKey("live")).isEqualTo("live");
        assertThat(none.occurrenceKey("live")).isEqualTo("live");
    }

    @Test
    void resolveCommand_replacesAllPlaceholdersIncludingInsideArguments() {
        List<String> cmd = CvProcessManager.resolveCommand(
                List.of("python", "run_live_ws.py", "run", "--session", "{occurrence}",
                        "--gallery-session", "{lesson}", "--calib-dir", "{calibDir}",
                        "--sync-json", "data/outputs/live/{lesson}/sync.json", "--legacy", "{session}"),
                Map.of("{lesson}", "L", "{occurrence}", "occ_X", "{recording}", "",
                        "{calibDir}", "data/calibration/live_L", "{session}", "L"));

        assertThat(cmd).containsExactly("python", "run_live_ws.py", "run", "--session", "occ_X",
                "--gallery-session", "L", "--calib-dir", "data/calibration/live_L",
                "--sync-json", "data/outputs/live/L/sync.json", "--legacy", "L");
    }
}
