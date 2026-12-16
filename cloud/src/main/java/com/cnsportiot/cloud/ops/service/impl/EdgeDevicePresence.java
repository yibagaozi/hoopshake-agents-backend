package com.cnsportiot.cloud.ops.service.impl;

import com.cnsportiot.cloud.ops.entity.EdgeDevice;
import com.cnsportiot.cloud.ops.repository.EdgeDeviceRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.OffsetDateTime;

/**
 * 按遥测上报刷新设备的最后在线时间。
 *
 * <p>设备列表与在线判断原先只依赖心跳,场边若没有发心跳,设备表一直为空。场边每隔几秒就会上报遥测,
 * 收到遥测同样说明设备在线:设备不存在时按 edgeId 登记,存在时把 last_seen_at 往后推。
 * 只更新在线时间,不改心跳写入的名称、状态、版本与指标。
 *
 * <p>单独开事务:与心跳同时首次登记同一台设备时可能撞上唯一约束,这种失败不能让整批遥测回滚。
 */
@Component
@RequiredArgsConstructor
public class EdgeDevicePresence {

    /** 同一设备两次刷新的最小间隔,避免每批遥测都写一次设备表 */
    static final Duration MIN_TOUCH_INTERVAL = Duration.ofSeconds(10);

    private final EdgeDeviceRepository repo;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void touch(String deviceId, OffsetDateTime seenAt) {
        EdgeDevice device = repo.findByDeviceId(deviceId).orElse(null);
        if (device == null) {
            repo.save(EdgeDevice.builder().deviceId(deviceId).lastSeenAt(seenAt).build());
            return;
        }
        OffsetDateTime last = device.getLastSeenAt();
        if (last == null || last.plus(MIN_TOUCH_INTERVAL).isBefore(seenAt)) {
            device.setLastSeenAt(seenAt);
            repo.save(device);
        }
    }
}
