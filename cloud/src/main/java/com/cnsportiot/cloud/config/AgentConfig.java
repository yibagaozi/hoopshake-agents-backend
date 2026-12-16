package com.cnsportiot.cloud.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 启用 Agent 系统与排课的配置属性。 */
@Configuration
@EnableConfigurationProperties({AgentProperties.class, ScheduleProperties.class})
public class AgentConfig {
}

