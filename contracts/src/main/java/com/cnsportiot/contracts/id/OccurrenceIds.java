package com.cnsportiot.contracts.id;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/**
 * 课次 id 的确定性推导。
 *
 * <p>课次 id = UUIDv5(NAMESPACE, "occurrence:" + 课程 id 小写 + ":" + 日期 yyyy-MM-dd)。
 * 云端、边缘端、算法端与建表脚本(PostgreSQL uuid_generate_v5)按同一规则各自计算,
 * 不需要互相查询就能得到同一个 id;也因此同一门课同一天最多只有一个课次。
 *
 * <p>参考向量(四端一致):
 * <pre>
 * 11111111-1111-1111-1111-111111111111, 2026-10-14 → f22c1a5d-e1c5-5cc0-ae7c-715bc796fa89
 * 0b5e7a2c-9f1d-4c3e-8a6b-2d4f6e8a0c1e, 2027-03-02 → a3908a4e-3af3-5e15-b376-f94edd1fce53
 * </pre>
 * 命名空间一经上线不可更改,否则历史课次 id 全部对不上。
 */
public final class OccurrenceIds {

    /** 课次 id 的命名空间 */
    public static final UUID NAMESPACE = UUID.fromString("e70974bb-6bd4-419e-9d08-290291bdaf40");

    private OccurrenceIds() {}

    /** 某门课某一天的课次 id */
    public static UUID of(UUID lessonId, LocalDate date) {
        return uuid5(NAMESPACE, name(lessonId, date));
    }

    /** 参与哈希的名称串,供其他语言实现对照 */
    public static String name(UUID lessonId, LocalDate date) {
        Objects.requireNonNull(lessonId, "lessonId");
        Objects.requireNonNull(date, "date");
        return "occurrence:" + lessonId.toString().toLowerCase() + ":" + date;
    }

    /** occurrenceId 是否确实由该课程与日期推导而来 */
    public static boolean matches(UUID occurrenceId, UUID lessonId, LocalDate date) {
        return occurrenceId != null && lessonId != null && date != null && occurrenceId.equals(of(lessonId, date));
    }

    /** RFC 4122 第 5 版(SHA-1)UUID */
    static UUID uuid5(UUID namespace, String name) {
        MessageDigest sha1;
        try {
            sha1 = MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-1", e);
        }
        ByteBuffer ns = ByteBuffer.allocate(16);
        ns.putLong(namespace.getMostSignificantBits());
        ns.putLong(namespace.getLeastSignificantBits());
        sha1.update(ns.array());
        byte[] hash = sha1.digest(name.getBytes(StandardCharsets.UTF_8));
        hash[6] = (byte) ((hash[6] & 0x0f) | 0x50);
        hash[8] = (byte) ((hash[8] & 0x3f) | 0x80);
        ByteBuffer bb = ByteBuffer.wrap(hash, 0, 16);
        return new UUID(bb.getLong(), bb.getLong());
    }
}
