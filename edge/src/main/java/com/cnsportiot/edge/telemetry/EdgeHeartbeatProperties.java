package com.cnsportiot.edge.telemetry;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 场边心跳。
 *
 * <pre>
 * hoopshake:
 *   edge:
 *     heartbeat:
 *       enabled: true          # 环境变量 EDGE_HEARTBEAT_ENABLED
 *       interval: 30s          # 需明显小于云端 hoopshake.ops.edge.online-within(默认 90s)
 *       name: 一号馆东场        # 运维台显示名,可空
 *       court-id: court-01     # 场地标识,可空
 *       app-version:           # 留空时取 jar 包清单里的版本
 * </pre>
 *
 * 设备 id 用 {@code hoopshake.edge.edge-id},与遥测上报一致,云端按它把心跳和遥测对到同一台设备。
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "hoopshake.edge.heartbeat")
public class EdgeHeartbeatProperties {

    private boolean enabled = true;
    private Duration interval = Duration.ofSeconds(30);
    private String name;
    private String courtId;
    private String appVersion;
}
