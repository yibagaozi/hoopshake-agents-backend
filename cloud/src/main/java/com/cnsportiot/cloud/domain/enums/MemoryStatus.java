package com.cnsportiot.cloud.domain.enums;

/** 学情记忆状态。只追加不物理删除:被推翻或撤销的记录保留,便于追溯 */
public enum MemoryStatus {
    /** 有效,参与召回 */
    ACTIVE,
    /** 已被新的事实取代,例如弱点经测量确认已纠正 */
    SUPERSEDED,
    /** 人工撤销,例如录入错误 */
    REVOKED
}
