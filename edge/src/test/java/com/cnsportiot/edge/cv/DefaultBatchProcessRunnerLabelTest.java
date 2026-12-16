package com.cnsportiot.edge.cv;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 一次性进程在遥测里的类型与名称:批处理、人脸采集、球场标定要能区分 */
class DefaultBatchProcessRunnerLabelTest {

    @Test
    void enrollAndCalibration_areRecognizedBySubcommand() {
        List<String> enroll = List.of("C:/py/python.exe", "scripts/run_live_ws.py", "enroll", "--session", "abc");
        List<String> calib = List.of("C:/py/python.exe", "scripts/run_live_ws.py", "calibrate", "--session", "abc");
        List<String> batch = List.of("C:/py/python.exe", "scripts/run_edge_session.py", "--manifest", "x.json");

        assertThat(DefaultBatchProcessRunner.processType(enroll)).isEqualTo("enroll");
        assertThat(DefaultBatchProcessRunner.processType(calib)).isEqualTo("calibration");
        assertThat(DefaultBatchProcessRunner.processType(batch)).isEqualTo("batch");
    }

    @Test
    void processName_isTheScript_notTheInterpreter() {
        assertThat(DefaultBatchProcessRunner.processName(
                List.of("C:\\py\\python.exe", "scripts\\run_live_ws.py", "enroll"), "enroll"))
                .isEqualTo("run_live_ws.py");
        assertThat(DefaultBatchProcessRunner.processName(List.of("/usr/bin/ffmpeg", "-i", "a.mp4"), "batch"))
                .isEqualTo("ffmpeg");
        assertThat(DefaultBatchProcessRunner.processName(List.of(), "batch")).isEqualTo("batch");
    }
}
