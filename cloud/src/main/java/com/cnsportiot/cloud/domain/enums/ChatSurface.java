package com.cnsportiot.cloud.domain.enums;

/**
 * 对话链路。三条链路的消息都落在 chat_message,靠 chat_session_id 区分会话;
 * 会话摘要按同一个 id 存一行,这个枚举只用于审计与排查,查询不依赖它。
 */
public enum ChatSurface {
    STUDENT,
    TEACHER,
    OPS
}
