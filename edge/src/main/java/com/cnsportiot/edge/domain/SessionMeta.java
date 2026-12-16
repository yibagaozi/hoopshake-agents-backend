package com.cnsportiot.edge.domain;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * 录制目录下 meta.json 里与归属有关的字段。meta.json 由边缘端在开录时写入,
 * 是"这段录制属于哪门课、哪个课次"的唯一可信来源;算法交接文件里的同名字段只作参考。
 */
public record SessionMeta(UUID recordingId, UUID lessonId, UUID occurrenceId,
                          LocalDate occurrenceDate, OffsetDateTime startedAt) {

    public static final String FILE = "meta.json";

    private static final ObjectMapper DEFAULT_MAPPER = JsonMapper.builder().build();

    public static Optional<SessionMeta> read(Path sessionDir) {
        return read(sessionDir, DEFAULT_MAPPER);
    }

    /** 读不到或格式不对时返回空,调用方按缺失处理 */
    public static Optional<SessionMeta> read(Path sessionDir, ObjectMapper mapper) {
        Path f = sessionDir.resolve(FILE);
        if (!Files.isRegularFile(f)) {
            return Optional.empty();
        }
        try {
            JsonNode n = mapper.readTree(Files.readString(f));
            return Optional.of(new SessionMeta(
                    uuid(n, "sessionId"),
                    uuid(n, "lessonId"),
                    uuid(n, "occurrenceId"),
                    parse(text(n, "occurrenceDate"), LocalDate::parse),
                    parse(text(n, "startedAt"), OffsetDateTime::parse)));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private static String text(JsonNode n, String key) {
        JsonNode v = n.get(key);
        return v == null || v.isNull() ? null : v.asText(null);
    }

    private static UUID uuid(JsonNode n, String key) {
        return parse(text(n, key), UUID::fromString);
    }

    private static <T> T parse(String s, java.util.function.Function<String, T> f) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return f.apply(s.strip());
        } catch (RuntimeException e) {
            return null;
        }
    }
}
