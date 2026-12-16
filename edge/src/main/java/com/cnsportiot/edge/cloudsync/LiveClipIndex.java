package com.cnsportiot.edge.cloudsync;

import com.cnsportiot.edge.config.EdgeProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 直播动作片段的序号:同一段录制里某个学生的第几次动作。
 *
 * <p>云端以(录制, 学生, 序号)作为片段的唯一键。序号此前只存在内存里,场边程序在课中重启后又从 0 开始,
 * 重启之后的片段会与课前半段的片段撞键,被云端当作重复丢弃。这里把计数写在录制目录下的
 * {@code live/clip_index.json},重启后接着往下数。录制目录不存在时(开发场景)只在内存里计数。
 */
@Component
public class LiveClipIndex {

    private static final Logger log = LoggerFactory.getLogger(LiveClipIndex.class);
    static final String REL_PATH = "live/clip_index.json";

    private final EdgeProperties props;
    private final ObjectMapper mapper;

    /** 只缓存最近用到的一段录制:一台场边主机同一时刻只有一段录制 */
    private UUID cachedSession;
    private Map<String, Integer> counters = new LinkedHashMap<>();

    public LiveClipIndex(EdgeProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    /** 取下一个序号并持久化 */
    public synchronized int next(UUID sessionId, String idKey) {
        if (!sessionId.equals(cachedSession)) {
            counters = load(sessionId);
            cachedSession = sessionId;
        }
        int index = counters.merge(idKey, 1, Integer::sum) - 1;
        save(sessionId);
        return index;
    }

    private Path file(UUID sessionId) {
        return Path.of(props.getDataRoot() == null ? "." : props.getDataRoot(),
                "sessions", sessionId.toString()).resolve(REL_PATH);
    }

    private Map<String, Integer> load(UUID sessionId) {
        Path f = file(sessionId);
        if (Files.isRegularFile(f)) {
            try {
                return new LinkedHashMap<>(mapper.readValue(Files.readString(f),
                        new TypeReference<Map<String, Integer>>() { }));
            } catch (Exception e) {
                log.warn("片段序号文件无法读取,从 0 重新计数(之后的片段可能与已上报的撞键) {}: {}", f, e.getMessage());
            }
        }
        return new LinkedHashMap<>();
    }

    private void save(UUID sessionId) {
        Path f = file(sessionId);
        Path sessionDir = f.getParent().getParent();
        if (!Files.isDirectory(sessionDir)) {
            return;   // 没有录制目录:只在内存里计数
        }
        try {
            Files.createDirectories(f.getParent());
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            Files.writeString(tmp, mapper.writeValueAsString(counters));
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            log.warn("片段序号写盘失败 {}: {}", f, e.getMessage());
        }
    }
}
