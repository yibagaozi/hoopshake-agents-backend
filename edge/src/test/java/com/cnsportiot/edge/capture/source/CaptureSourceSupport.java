package com.cnsportiot.edge.capture.source;

import com.cnsportiot.edge.camera.CameraRegistry;
import com.cnsportiot.edge.config.EdgeProperties;

import java.lang.reflect.Method;

/** 测试辅助:四路机位的 CameraRegistry */
final class CaptureSourceSupport {

    private CaptureSourceSupport() {
    }

    static EdgeProperties props() {
        EdgeProperties p = new EdgeProperties();
        p.setFfmpegPath("ffmpeg");
        for (int i = 1; i <= 4; i++) {
            EdgeProperties.Camera c = new EdgeProperties.Camera();
            c.setCamId("cam_0" + i);
            c.setDeviceName("HDPro " + i);
            c.setRole("side");
            p.getCameras().add(c);
        }
        return p;
    }

    static CameraRegistry cameras(EdgeProperties p) {
        CameraRegistry r = new CameraRegistry(p);
        try {
            Method init = CameraRegistry.class.getDeclaredMethod("init");
            init.setAccessible(true);
            init.invoke(r);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return r;
    }
}
