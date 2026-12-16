package com.cnsportiot.cloud.harness.usage;

/**
 * token 用量来源。落在 {@code token_usage_record.source},用于审计时区分“用量花在哪条链路上”。
 * 用常量而非枚举:历史流水里的旧值不会因为枚举增删而读不出来。
 */
public final class UsageSource {

    private UsageSource() {}

    /** 学生端对话(SSE 流式)。 */
    public static final String STUDENT_CHAT = "STUDENT_CHAT";

    /** 教师端对话(SSE 流式)。 */
    public static final String TEACHER_CHAT = "TEACHER_CHAT";

    /** 运维助手对话。 */
    public static final String OPS_CHAT = "OPS_CHAT";

    /** 路由意图分类等 FAST 档短补全。 */
    public static final String ROUTER = "ROUTER";

    /**
     * 会话摘要压缩。系统为维持上下文质量而发起,不是用户主动提问,
     * 记账留档但不计入周配额(见 {@link #countsTowardQuota})。
     */
    public static final String MEMORY_SUMMARY = "MEMORY_SUMMARY";

    /** 其它/未归类。 */
    public static final String OTHER = "OTHER";

    /** 该来源的用量是否计入账号周配额 */
    public static boolean countsTowardQuota(String source) {
        return !MEMORY_SUMMARY.equals(source);
    }
}
