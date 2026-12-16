package com.cnsportiot.edge.controller;

import com.cnsportiot.contracts.common.ApiResponse;
import com.cnsportiot.edge.capture.source.CaptureSourceService;
import com.cnsportiot.edge.dto.CaptureSourceDtos.SourceStatus;
import com.cnsportiot.edge.dto.CaptureSourceDtos.UseFilesRequest;
import com.cnsportiot.edge.dto.CaptureSourceDtos.VideoCatalog;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 采集来源:用本地视频代替摄像头,模拟真实上课的录制与推理。
 * 切换后推流地址不变,录像、直播推理、机位状态照常工作;录制期间不能切换。
 */
@RestController
@RequestMapping("/local/capture")
public class CaptureSourceController {

    private final CaptureSourceService service;

    public CaptureSourceController(CaptureSourceService service) {
        this.service = service;
    }

    /** 视频目录里的视频,以及按文件名自动归成的分组 */
    @GetMapping("/videos")
    public ApiResponse<VideoCatalog> videos() {
        return ApiResponse.ok(service.catalog());
    }

    /** 当前采集来源 */
    @GetMapping("/source")
    public ApiResponse<SourceStatus> source() {
        return ApiResponse.ok(service.status());
    }

    /** 切换到本地视频:按 files 指定各机位的视频,或按 group 使用一个分组 */
    @PutMapping("/source")
    public ApiResponse<SourceStatus> useFiles(@RequestBody UseFilesRequest request) {
        return ApiResponse.ok(service.useFiles(request));
    }

    /** 切回摄像头 */
    @DeleteMapping("/source")
    public ApiResponse<SourceStatus> useDevices() {
        return ApiResponse.ok(service.useDevices());
    }
}
