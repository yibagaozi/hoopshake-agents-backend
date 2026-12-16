package com.cnsportiot.contracts.id;

import java.util.Optional;
import java.util.UUID;

/**
 * 跨进程边界(边缘端与算法之间的命令行参数、目录名、事件载荷)使用的带类型前缀的 id 字符串。
 *
 * <p>课程、课次、录制三种 id 都是 UUID,单看字符串无法区分。此前边缘端把课程 id 和录制会话 id
 * 都以 {@code --session} 传给算法,算法侧在关联时把录制会话 id 当成课程 id 处理过。
 * 加上前缀之后,三者在字符串层面就不可能混淆:拿到 {@code rec_} 却期望 {@code occ_} 的一方会直接报错,
 * 而不是静默地关联到错误的对象上。
 *
 * <p>前缀只用于进程边界。云端数据库与云边之间的 JSON 接口仍使用原生 UUID,
 * 那里字段名本身已经区分了类型(lessonId / occurrenceId / sessionId)。
 */
public final class TypedKeys {

    public enum Kind {
        /** 课程:人脸库、标定与同步偏移的作用域,学期内固定不变 */
        LESSON("les_"),
        /** 课次:某门课在某一天的一次上课,直播事件的作用域 */
        OCCURRENCE("occ_"),
        /** 录制:边缘端一次开始到结束的采集,对应云端的训练会话 */
        RECORDING("rec_");

        private final String prefix;

        Kind(String prefix) {
            this.prefix = prefix;
        }

        public String prefix() {
            return prefix;
        }
    }

    private TypedKeys() {}

    public static String encode(Kind kind, UUID id) {
        return id == null ? null : kind.prefix() + id;
    }

    public static String lesson(UUID id) {
        return encode(Kind.LESSON, id);
    }

    public static String occurrence(UUID id) {
        return encode(Kind.OCCURRENCE, id);
    }

    public static String recording(UUID id) {
        return encode(Kind.RECORDING, id);
    }

    /** 识别一个带前缀字符串的类型;无前缀或前缀未知时返回空 */
    public static Optional<Kind> kindOf(String key) {
        if (key == null) {
            return Optional.empty();
        }
        for (Kind k : Kind.values()) {
            if (key.startsWith(k.prefix())) {
                return Optional.of(k);
            }
        }
        return Optional.empty();
    }

    /** 按期望类型解码;类型不符或格式错误时返回空 */
    public static Optional<UUID> decode(Kind expected, String key) {
        if (key == null || !key.startsWith(expected.prefix())) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(key.substring(expected.prefix().length())));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * 按期望类型解码,不符时抛出带明确原因的异常。
     * 错误信息会写明实际拿到的类型,排查"把录制 id 当成课次 id"这类问题时一眼就能看出来。
     */
    public static UUID require(Kind expected, String key) {
        return decode(expected, key).orElseThrow(() -> new IllegalArgumentException(
                "期望" + label(expected) + " id(" + expected.prefix() + "…),实际收到 "
                        + kindOf(key).map(k -> label(k) + " id ").orElse("无类型前缀的值 ") + "'" + key + "'"));
    }

    private static String label(Kind k) {
        return switch (k) {
            case LESSON -> "课程";
            case OCCURRENCE -> "课次";
            case RECORDING -> "录制";
        };
    }
}
