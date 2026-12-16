package com.cnsportiot.edge.capture.source;

import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.edge.camera.CameraRegistry;
import com.cnsportiot.edge.capture.CaptureManager;
import com.cnsportiot.edge.capture.RecordingManager;
import com.cnsportiot.edge.domain.enums.SessionState;
import com.cnsportiot.edge.dto.CaptureSourceDtos.UseFilesRequest;
import com.cnsportiot.edge.dto.CaptureSourceDtos.VideoGroup;
import com.cnsportiot.edge.dto.SessionDtos.SessionResponse;
import com.cnsportiot.edge.service.SessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CaptureSourceServiceTest {

    @TempDir
    Path dir;

    private CaptureSimulationProperties sim;
    private CaptureSourceRegistry registry;
    private CaptureManager capture;
    private RecordingManager recording;
    private SessionService sessions;
    private CaptureSourceService service;

    @BeforeEach
    void setup() throws Exception {
        sim = new CaptureSimulationProperties();
        sim.setVideoDir(dir.toString());
        registry = new CaptureSourceRegistry();
        var edgeProps = CaptureSourceSupport.props();
        CameraRegistry cameras = CaptureSourceSupport.cameras(edgeProps);
        capture = mock(CaptureManager.class);
        recording = mock(RecordingManager.class);
        sessions = mock(SessionService.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<SessionService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(sessions);
        service = new CaptureSourceService(sim, registry, cameras, capture, recording, provider, edgeProps);

        // 三种常见命名:测试集 {组}-{机位}、录制目录 {时间}_cam_0N、按目录放 1..4
        Files.createDirectories(dir.resolve("v3"));
        for (int c = 1; c <= 4; c++) {
            Files.writeString(dir.resolve("v3/1-" + c + ".mkv"), "x");
        }
        Files.createDirectories(dir.resolve("rec"));
        for (int c = 1; c <= 3; c++) {
            Files.writeString(dir.resolve("rec/20261111080000_cam_0" + c + ".mkv"), "x");
        }
        Files.createDirectories(dir.resolve("demo"));
        for (int c = 1; c <= 4; c++) {
            Files.writeString(dir.resolve("demo/" + c + ".mp4"), "x");
        }
        Files.writeString(dir.resolve("demo/readme.txt"), "not a video");
        Files.writeString(dir.resolve("demo/cam_09.mp4"), "x");   // 没有这个机位,忽略
    }

    @Test
    void catalog_listsVideos_andGroupsThreeNamingStyles() {
        var cat = service.catalog();

        assertThat(cat.exists()).isTrue();
        assertThat(cat.videos()).extracting(v -> v.video())
                .contains("v3/1-1.mkv", "rec/20261111080000_cam_01.mkv", "demo/1.mp4")
                .doesNotContain("demo/readme.txt");
        assertThat(cat.groups()).extracting(VideoGroup::name)
                .containsExactly("demo", "rec/20261111080000", "v3/1");
        VideoGroup v3 = cat.groups().stream().filter(g -> g.name().equals("v3/1")).findFirst().orElseThrow();
        assertThat(v3.complete()).isTrue();
        assertThat(v3.files()).containsEntry("cam_01", "v3/1-1.mkv").containsEntry("cam_04", "v3/1-4.mkv");
        VideoGroup rec = cat.groups().stream().filter(g -> g.name().equals("rec/20261111080000")).findFirst().orElseThrow();
        assertThat(rec.complete()).isFalse();
        assertThat(rec.files()).hasSize(3);
        VideoGroup demo = cat.groups().stream().filter(g -> g.name().equals("demo")).findFirst().orElseThrow();
        assertThat(demo.files()).doesNotContainKey("cam_09").hasSize(4);
    }

    @Test
    void catalog_missingDirectory_isReportedNotThrown() {
        sim.setVideoDir(dir.resolve("nope").toString());
        var cat = service.catalog();
        assertThat(cat.exists()).isFalse();
        assertThat(cat.videos()).isEmpty();
    }

    @Test
    void useFiles_byGroup_setsRegistry_andRestartsCapture() {
        var status = service.useFiles(new UseFilesRequest(null, "v3/1", 12.5, null, null));

        assertThat(status.mode()).isEqualTo("FILE");
        assertThat(status.files()).hasSize(4).containsEntry("cam_02", "v3/1-2.mkv");
        assertThat(status.startSeconds()).isEqualTo(12.5);
        assertThat(status.loop()).isTrue();
        assertThat(status.transcode()).isFalse();
        assertThat(registry.fileFor("cam_03")).contains(dir.resolve("v3/1-3.mkv").toAbsolutePath().normalize());
        verify(capture).applySources();
    }

    @Test
    void useFiles_explicitMapping_partialCameras() {
        var status = service.useFiles(new UseFilesRequest(
                Map.of("cam_03", "demo\\3.mp4"), null, null, true, false));

        assertThat(status.files()).containsOnlyKeys("cam_03");
        assertThat(status.transcode()).isTrue();
        assertThat(status.loop()).isFalse();
        assertThat(registry.fileFor("cam_01")).isEmpty();
    }

    @Test
    void useFiles_rejectsPathsOutsideTheDirectoryAndBadInput() {
        for (String bad : new String[]{"../etc/passwd.mkv", "/abs/a.mkv", "C:/x/a.mkv", "v3/../../a.mkv",
                "demo/readme.txt", "v3/missing.mkv", " "}) {
            assertThatThrownBy(() -> service.useFiles(new UseFilesRequest(Map.of("cam_01", bad), null, null, null, null)))
                    .as(bad).isInstanceOf(BusinessException.class);
        }
        assertThatThrownBy(() -> service.useFiles(new UseFilesRequest(Map.of("cam_99", "demo/1.mp4"), null, null, null, null)))
                .isInstanceOf(BusinessException.class).hasMessageContaining("cam_99");
        assertThatThrownBy(() -> service.useFiles(new UseFilesRequest(null, "no-such-group", null, null, null)))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.useFiles(new UseFilesRequest(Map.of("cam_01", "demo/1.mp4"), null, -1.0, null, null)))
                .isInstanceOf(BusinessException.class);
        assertThat(registry.simulated()).isFalse();
        verify(capture, never()).applySources();
    }

    @Test
    void switching_isRejectedWhileRecording() {
        SessionResponse rec = mock(SessionResponse.class);
        when(rec.state()).thenReturn(SessionState.RECORDING);
        when(sessions.current()).thenReturn(rec);

        assertThatThrownBy(() -> service.useFiles(new UseFilesRequest(null, "v3/1", null, null, null)))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).errorCode().code()).isEqualTo(40910));

        when(rec.state()).thenReturn(SessionState.ENDED);
        when(recording.recording()).thenReturn(true);   // 录像进程还在收尾
        assertThatThrownBy(() -> service.useDevices()).isInstanceOf(BusinessException.class);
        verify(capture, never()).applySources();
    }

    @Test
    void disabled_rejectsFileMode_butCanAlwaysGoBackToDevices() {
        service.useFiles(new UseFilesRequest(null, "v3/1", null, null, null));
        sim.setEnabled(false);

        assertThatThrownBy(() -> service.useFiles(new UseFilesRequest(null, "v3/1", null, null, null)))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).errorCode().code()).isEqualTo(50334));

        var status = service.useDevices();
        assertThat(status.mode()).isEqualTo("DEVICE");
        assertThat(registry.simulated()).isFalse();
    }
}
