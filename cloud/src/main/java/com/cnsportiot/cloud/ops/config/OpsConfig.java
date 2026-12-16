package com.cnsportiot.cloud.ops.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 运维包配置装配;启用定时任务(遥测保留期清理) */
@Configuration
@EnableScheduling
@EnableConfigurationProperties(OpsProperties.class)
public class OpsConfig {
}
