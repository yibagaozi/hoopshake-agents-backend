package com.cnsportiot.edge.cloudsync;

import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.exception.EdgeErrorCode;
import com.cnsportiot.edge.telemetry.TelemetryCollector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * 课堂事件待发队列:录制登记、直播动作片段、即时反馈先落盘,再投递云端。
 *
 * <p>此前这三类数据都是"发一次,失败只记日志":校园网抖动几秒,这几秒里的投篮记录和提示就永久丢失;
 * 开录登记失败时,云端在整节课里都看不到这段录制。现在每条数据先写成队列目录下的一个小文件,
 * 定时任务按写入顺序分批投递,成功后删除文件:
 * <ul>
 *   <li>云端不可达(网络错误、超时、5xx、401/403/429):文件保留,按 2 秒起、逐次加倍的间隔重试;</li>
 *   <li>云端明确拒绝(400/404/409/422):重发也不会成功。整批被拒时逐条重发,以免一条坏数据连累同批的其他条目;
 *       单条仍被拒的移入 {@code dead/} 目录留待排查,不再重试;</li>
 *   <li>场边程序重启:目录里剩下的文件在启动后继续投递。</li>
 * </ul>
 * 云端三个接口都是幂等的(录制按 id、片段按 录制+学生+序号、反馈按 eventId),重复投递没有副作用。
 *
 * <p>目录结构:{@code {dir}/{SESSION|ACTION_CLIP|FEEDBACK}/{毫秒时间戳}-{序号}-{随机}.json}。
 * 文件名按字典序即写入顺序。投递顺序固定为先录制登记、再片段、再反馈,保证云端先有录制记录。
 */
@Component
public class CloudOutbox {

    private static final Logger log = LoggerFactory.getLogger(CloudOutbox.class);

    /** 待发数据的种类,声明顺序即投递顺序 */
    public enum Kind { SESSION, ACTION_CLIP, FEEDBACK }

    /** 队列现状,供操作台与排查使用 */
    public record Stats(boolean enabled, int pending, long delivered, long dead, long dropped,
                        int consecutiveFailures, OffsetDateTime nextAttemptAt, String lastError) {
    }

    private static final String SUFFIX = ".json";
    private static final String DEAD_DIR = "dead";
    private static final long BASE_BACKOFF_MILLIS = 2_000;

    private final EdgeProperties props;
    private final CloudIngestClient cloud;
    private final ObjectMapper mapper;
    private final TaskExecutor cloudIoExecutor;
    private final TelemetryCollector telemetry;

    private final ReentrantLock flushLock = new ReentrantLock();
    private final AtomicInteger pending = new AtomicInteger();
    private final AtomicInteger seq = new AtomicInteger();
    private final AtomicLong delivered = new AtomicLong();
    private final AtomicLong dead = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private volatile int consecutiveFailures;
    private volatile Instant nextAttemptAt = Instant.EPOCH;
    private volatile String lastError;
    private volatile boolean counted;
    private volatile Instant lastMetricAt = Instant.EPOCH;
    private Clock clock = Clock.systemDefaultZone();

    public CloudOutbox(EdgeProperties props, CloudIngestClient cloud, ObjectMapper mapper,
                       @Qualifier("cloudIoExecutor") TaskExecutor cloudIoExecutor, TelemetryCollector telemetry) {
        this.props = props;
        this.cloud = cloud;
        this.mapper = mapper;
        this.cloudIoExecutor = cloudIoExecutor;
        this.telemetry = telemetry;
    }

    void setClock(Clock clock) {
        this.clock = clock;
    }

    // =====================================================================
    // 写入
    // =====================================================================

    /**
     * 放入一条待发数据。只写磁盘,不做网络调用,可以在事件接收线程上直接调用。
     *
     * @param sessionId 录制 id;即时反馈在没有录制时可以为空
     * @param item      请求体(录制登记)或请求体 items 中的一项(片段、反馈)
     */
    public void submit(Kind kind, UUID sessionId, Map<String, Object> item) {
        Objects.requireNonNull(kind, "kind");
        if (item == null || item.isEmpty()) {
            return;
        }
        if (!props.getOutbox().isEnabled()) {
            sendDirect(kind, sessionId, item);
            return;
        }
        ensureCounted();
        try {
            Path dir = kindDir(kind);
            Files.createDirectories(dir);
            if (pending.get() >= Math.max(1, props.getOutbox().getMaxItems())) {
                dropOldest();
            }
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("kind", kind.name());
            envelope.put("sessionId", sessionId == null ? null : sessionId.toString());
            envelope.put("createdAt", OffsetDateTime.now(clock).toString());
            envelope.put("item", item);
            String name = String.format("%013d-%06d-%s", clock.millis(),
                    seq.getAndIncrement() % 1_000_000, UUID.randomUUID().toString().substring(0, 8));
            Path tmp = dir.resolve(name + ".tmp");
            Files.writeString(tmp, mapper.writeValueAsString(envelope));
            Files.move(tmp, dir.resolve(name + SUFFIX), StandardCopyOption.ATOMIC_MOVE);
            pending.incrementAndGet();
        } catch (IOException | RuntimeException e) {
            // 磁盘写不进去时退回直接发送,尽量不丢
            log.warn("待发队列写盘失败,改为直接发送 kind={} session={}: {}", kind, sessionId, e.toString());
            sendDirect(kind, sessionId, item);
        }
    }

    private void sendDirect(Kind kind, UUID sessionId, Map<String, Object> item) {
        try {
            cloudIoExecutor.execute(() -> {
                try {
                    send(kind, sessionId, List.of(item));
                } catch (RuntimeException e) {
                    log.warn("课堂事件上云失败,已丢弃 kind={} session={}: {}", kind, sessionId, e.getMessage());
                }
            });
        } catch (RuntimeException e) {
            log.warn("课堂事件发送任务提交失败,已丢弃 kind={} session={}: {}", kind, sessionId, e.getMessage());
        }
    }

    // =====================================================================
    // 投递
    // =====================================================================

    /** 定时投递。上一轮还没结束、或处于失败后的退避期内时直接返回 */
    @Scheduled(fixedDelayString = "${hoopshake.edge.outbox.flush-interval:1s}")
    public void flush() {
        if (!props.getOutbox().isEnabled() || !flushLock.tryLock()) {
            return;
        }
        try {
            ensureCounted();
            reportMetric();
            if (pending.get() <= 0 || clock.instant().isBefore(nextAttemptAt)) {
                return;
            }
            for (Kind kind : Kind.values()) {
                if (!flushKind(kind)) {
                    return;   // 云端不可达:后面的种类也不必再试
                }
            }
            if (consecutiveFailures > 0) {
                log.info("云端恢复,待发队列继续投递,剩余 {} 条", Math.max(0, pending.get()));
            }
            consecutiveFailures = 0;
            lastError = null;
        } catch (RuntimeException e) {
            log.warn("待发队列投递异常: {}", e.toString());
        } finally {
            flushLock.unlock();
        }
    }

    /** @return false 表示云端不可达,本轮中止 */
    private boolean flushKind(Kind kind) {
        int batchSize = Math.max(1, props.getOutbox().getBatchSize());
        List<Entry> entries = load(kind, batchSize * 4);
        int i = 0;
        while (i < entries.size()) {
            // 连续的、同一录制的条目合成一批
            List<Entry> group = new ArrayList<>();
            UUID sid = entries.get(i).sessionId();
            int limit = kind == Kind.SESSION ? 1 : batchSize;
            while (i < entries.size() && group.size() < limit && Objects.equals(sid, entries.get(i).sessionId())) {
                group.add(entries.get(i++));
            }
            if (!deliver(kind, sid, group)) {
                return false;
            }
        }
        return true;
    }

    private boolean deliver(Kind kind, UUID sessionId, List<Entry> group) {
        try {
            send(kind, sessionId, group.stream().map(Entry::item).toList());
            group.forEach(this::remove);
            delivered.addAndGet(group.size());
            return true;
        } catch (BusinessException e) {
            if (e.errorCode() != EdgeErrorCode.CLOUD_REJECTED) {
                return fail(e);
            }
            if (group.size() == 1) {
                moveToDead(group.get(0), e.getMessage());
                return true;
            }
            // 整批被拒:逐条重发,把坏的那条挑出来
            for (Entry one : group) {
                if (!deliver(kind, sessionId, List.of(one))) {
                    return false;
                }
            }
            return true;
        } catch (RuntimeException e) {
            return fail(e);
        }
    }

    private boolean fail(RuntimeException e) {
        consecutiveFailures++;
        long max = Math.max(BASE_BACKOFF_MILLIS, props.getOutbox().getMaxBackoff().toMillis());
        long delay = Math.min(max, BASE_BACKOFF_MILLIS << Math.min(consecutiveFailures - 1, 10));
        nextAttemptAt = clock.instant().plusMillis(delay);
        lastError = e.getMessage();
        if (consecutiveFailures == 1 || consecutiveFailures % 20 == 0) {
            log.warn("课堂事件上云失败,保留在待发队列稍后重试(待发 {} 条,已连续失败 {} 次): {}",
                    Math.max(0, pending.get()), consecutiveFailures, e.getMessage());
        }
        return false;
    }

    private void send(Kind kind, UUID sessionId, List<Map<String, Object>> items) {
        switch (kind) {
            case SESSION -> {
                for (Map<String, Object> body : items) {
                    cloud.reportSession(sessionId, body);
                }
            }
            case ACTION_CLIP -> cloud.pushActionClips(sessionId, items);
            case FEEDBACK -> cloud.pushFeedback(sessionId, items);
        }
    }

    // =====================================================================
    // 磁盘
    // =====================================================================

    private record Entry(Path file, UUID sessionId, Map<String, Object> item) {
    }

    private Path root() {
        String dir = props.getOutbox().getDir();
        return dir == null || dir.isBlank()
                ? Path.of(props.getDataRoot() == null ? "." : props.getDataRoot(), "outbox") : Path.of(dir);
    }

    private Path kindDir(Kind kind) {
        return root().resolve(kind.name());
    }

    private List<Path> list(Kind kind, int limit) {
        Path dir = kindDir(kind);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().endsWith(SUFFIX)).sorted().limit(limit).toList();
        } catch (IOException e) {
            log.warn("读取待发队列目录失败 {}: {}", dir, e.getMessage());
            return List.of();
        }
    }

    /** 读出最早的若干条;过期的直接放弃,读不出来的移入 dead */
    private List<Entry> load(Kind kind, int limit) {
        long expireBefore = clock.millis() - Math.max(0, props.getOutbox().getMaxAge().toMillis());
        List<Entry> out = new ArrayList<>();
        int expired = 0;
        for (Path file : list(kind, limit)) {
            if (createdMillis(file) < expireBefore) {
                deleteQuietly(file);
                expired++;
                continue;
            }
            try {
                Map<String, Object> env = mapper.readValue(Files.readString(file),
                        new TypeReference<Map<String, Object>>() { });
                Object sid = env.get("sessionId");
                Object item = env.get("item");
                if (!(item instanceof Map<?, ?> m)) {
                    throw new IllegalStateException("缺 item");
                }
                Map<String, Object> typed = new LinkedHashMap<>();
                m.forEach((k, v) -> typed.put(String.valueOf(k), v));
                UUID sessionId = sid == null ? null : UUID.fromString(String.valueOf(sid));
                if (sessionId == null && kind != Kind.FEEDBACK) {
                    throw new IllegalStateException("缺 sessionId");
                }
                out.add(new Entry(file, sessionId, typed));
            } catch (Exception e) {
                moveToDead(new Entry(file, null, Map.of()), "无法解析: " + e.getMessage());
            }
        }
        if (expired > 0) {
            dropped.addAndGet(expired);
            log.warn("待发队列中 {} 条 {} 超过保留期 {} 仍未送达,已放弃", expired, kind, props.getOutbox().getMaxAge());
        }
        return out;
    }

    private static long createdMillis(Path file) {
        String name = file.getFileName().toString();
        try {
            return Long.parseLong(name.substring(0, Math.min(13, name.length())));
        } catch (NumberFormatException e) {
            return Long.MAX_VALUE;   // 文件名不合规:不按过期处理,交给解析去判断
        }
    }

    private void remove(Entry e) {
        deleteQuietly(e.file());
    }

    private void deleteQuietly(Path file) {
        try {
            if (Files.deleteIfExists(file)) {
                pending.updateAndGet(n -> Math.max(0, n - 1));
            }
        } catch (IOException ex) {
            log.warn("待发队列文件删除失败 {}: {}", file, ex.getMessage());
        }
    }

    private void moveToDead(Entry e, String reason) {
        Path file = e.file();
        try {
            Path deadDir = root().resolve(DEAD_DIR).resolve(file.getParent().getFileName().toString());
            Files.createDirectories(deadDir);
            Files.move(file, deadDir.resolve(file.getFileName()), StandardCopyOption.REPLACE_EXISTING);
            pending.updateAndGet(n -> Math.max(0, n - 1));
        } catch (IOException ex) {
            deleteQuietly(file);
        }
        dead.incrementAndGet();
        log.warn("课堂事件被云端拒绝,不再重试,已移入 {}/{}: {} 原因={}", DEAD_DIR,
                file.getParent().getFileName(), file.getFileName(), reason);
    }

    private void dropOldest() {
        for (Kind kind : new Kind[]{Kind.FEEDBACK, Kind.ACTION_CLIP, Kind.SESSION}) {
            List<Path> oldest = list(kind, 1);
            if (!oldest.isEmpty()) {
                deleteQuietly(oldest.get(0));
                if (dropped.incrementAndGet() % 100 == 1) {
                    log.warn("待发队列已满({} 条),开始丢弃最旧的条目;请检查云端连通性", props.getOutbox().getMaxItems());
                }
                return;
            }
        }
    }

    /** 启动后第一次使用时清点磁盘上的遗留条目 */
    private void ensureCounted() {
        if (counted) {
            return;
        }
        synchronized (this) {
            if (counted) {
                return;
            }
            int n = 0;
            for (Kind kind : Kind.values()) {
                n += list(kind, Integer.MAX_VALUE).size();
            }
            pending.set(n);
            counted = true;
            if (n > 0) {
                log.info("待发队列中有 {} 条上次未送达的课堂事件,继续投递", n);
            }
        }
    }

    private void reportMetric() {
        Instant now = clock.instant();
        if (Duration.between(lastMetricAt, now).getSeconds() < 60) {
            return;
        }
        lastMetricAt = now;
        telemetry.metric("edge.outbox.pending", Math.max(0, pending.get()), "count", null);
    }

    // =====================================================================
    // 状态
    // =====================================================================

    public Stats stats() {
        ensureCounted();
        Instant next = nextAttemptAt;
        return new Stats(props.getOutbox().isEnabled(), Math.max(0, pending.get()), delivered.get(), dead.get(),
                dropped.get(), consecutiveFailures,
                consecutiveFailures > 0 ? OffsetDateTime.ofInstant(next, clock.getZone()) : null, lastError);
    }
}
