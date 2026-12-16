package com.cnsportiot.edge.controller;

import com.cnsportiot.edge.keyframe.KeyframeStore;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * 出手关键帧图片。地址由 actionKeyframes 事件的 {@code keyframes[].url} 给出,前端直接用作图片地址。
 * 文件名由 edge 生成且不复用,内容不会变,允许浏览器长缓存。
 */
@RestController
@RequestMapping("/local/live/keyframes")
public class LiveKeyframeController {

    private final KeyframeStore store;

    public LiveKeyframeController(KeyframeStore store) {
        this.store = store;
    }

    @GetMapping("/{bucket}/{file:.+}")
    public ResponseEntity<byte[]> image(@PathVariable String bucket, @PathVariable String file) {
        Path p = store.resolve(bucket, file).orElse(null);
        if (p == null) {
            return ResponseEntity.notFound().build();
        }
        try {
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(KeyframeStore.contentTypeOf(file)))
                    .cacheControl(CacheControl.maxAge(Duration.ofDays(1)).cachePublic().immutable())
                    .body(Files.readAllBytes(p));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().build();
        }
    }
}
