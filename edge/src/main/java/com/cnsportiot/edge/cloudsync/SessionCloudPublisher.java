package com.cnsportiot.edge.cloudsync;

import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.domain.SessionMeta;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 会话结束出云:读算法交接文件 {@code {session}/cloud/ingest.json} → 上传逐帧 motion / gallery 特征到对象存储 →
 * 回填 uri → 调 {@link CloudIngestClient} 的 upsertSession / pushActionClips / registerGallery。
 *
 * <p>整体尽力而为:每一步独立 try/catch,单步失败(网络/磁盘)只记日志不中断其余步骤,逐帧文件可回头补传。
 * 同步方法便于测试;由 {@link SessionPublishListener} 交 cloudIoExecutor 异步执行。
 */
@Component
public class SessionCloudPublisher {

    private static final Logger log = LoggerFactory.getLogger(SessionCloudPublisher.class);
    /** 出云结果(相对 session 目录);录像清理在 requirePublished=true 时只清 ok=true 的会话。 */
    static final String PUBLISHED_REL = "cloud/published.json";

    private final EdgeProperties props;
    private final ObjectStore objectStore;
    private final CloudIngestClient cloud;
    private final ObjectMapper objectMapper;

    public SessionCloudPublisher(EdgeProperties props, ObjectStore objectStore, CloudIngestClient cloud,
                                 ObjectMapper objectMapper) {
        this.props = props;
        this.objectStore = objectStore;
        this.cloud = cloud;
        this.objectMapper = objectMapper;
    }

    public void publish(UUID sessionId) {
        if (!props.getPublish().isEnabled()) {
            return;
        }
        Path dir = Path.of(props.getDataRoot(), "sessions", sessionId.toString());
        Path handoffPath = dir.resolve(props.getPublish().getHandoffRelPath());
        if (!Files.exists(handoffPath)) {
            log.warn("交接文件不存在,跳过出云 session={} path={}", sessionId, handoffPath);
            return;
        }
        SessionHandoff handoff;
        try {
            handoff = objectMapper.readValue(Files.readString(handoffPath), SessionHandoff.class);
        } catch (Exception e) {
            log.error("交接文件解析失败,放弃出云 session={}: {}", sessionId, e.getMessage());
            // 也要留下结果:否则自动重试无从计数,会对一个坏文件一直重试下去
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok", false);
            r.put("publishedAt", OffsetDateTime.now().toString());
            r.put("error", "交接文件解析失败: " + e.getMessage());
            saveResult(sessionId, dir, r);
            return;
        }

        boolean motionRequired = handoff.session() != null && handoff.session().motionExportRelPath() != null;
        String motionUri = uploadMotion(sessionId, dir, handoff);
        boolean sessionOk = upsertSession(sessionId, dir, handoff, motionUri);
        boolean clipsOk = pushClips(sessionId, handoff, motionUri);
        int[] galleries = pushGalleries(sessionId, dir, handoff);
        boolean motionOk = !motionRequired || motionUri != null;
        boolean ok = motionOk && sessionOk && clipsOk && galleries[1] == 0;
        writeResult(sessionId, dir, ok, motionOk, sessionOk, clipsOk, handoff, galleries);
        log.info("会话出云完成 session={} ok={} clips={} galleries={}", sessionId, ok,
                handoff.clips() == null ? 0 : handoff.clips().size(),
                handoff.galleries() == null ? 0 : handoff.galleries().size());
    }

    /** 写 cloud/published.json:每次出云覆盖;某步失败时 ok=false,重新出云成功后变为 true。 */
    private void writeResult(UUID sessionId, Path dir, boolean ok, boolean motionOk, boolean sessionOk,
                             boolean clipsOk, SessionHandoff h, int[] galleries) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", ok);
        r.put("publishedAt", OffsetDateTime.now().toString());
        r.put("motion", motionOk);
        r.put("session", sessionOk);
        r.put("clips", clipsOk);
        r.put("clipCount", h.clips() == null ? 0 : h.clips().size());
        r.put("galleriesOk", galleries[0]);
        r.put("galleriesFailed", galleries[1]);
        saveResult(sessionId, dir, r);
    }

    /** 落盘出云结果,并累计出云次数(自动重试据此设上限) */
    private void saveResult(UUID sessionId, Path dir, Map<String, Object> r) {
        Path p = dir.resolve(PUBLISHED_REL);
        int attempts = 0;
        try {
            if (Files.isRegularFile(p)) {
                attempts = objectMapper.readTree(Files.readString(p)).path("attempts").asInt(1);
            }
        } catch (Exception ignored) {
            // 旧结果损坏:从头计数
        }
        r.put("attempts", attempts + 1);
        try {
            Files.createDirectories(p.getParent());
            Files.writeString(p, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(r));
        } catch (Exception e) {
            log.warn("出云结果写入失败 session={}: {}", sessionId, e.getMessage());
        }
    }

    private String uploadMotion(UUID sessionId, Path dir, SessionHandoff h) {
        if (h.session() == null || h.session().motionExportRelPath() == null) {
            return null;
        }
        Path motion = dir.resolve(h.session().motionExportRelPath());
        if (!Files.exists(motion)) {
            log.warn("motion 文件缺失,motion_uri 留空 session={} path={}", sessionId, motion);
            return null;
        }
        try {
            String key = "sessions/" + sessionId + "/" + motion.getFileName();
            return objectStore.put(key, motion, "application/x-ndjson").uri();
        } catch (RuntimeException e) {
            log.warn("motion 上传失败 session={}: {}", sessionId, e.getMessage());
            return null;
        }
    }

    private boolean upsertSession(UUID sessionId, Path dir, SessionHandoff h, String motionUri) {
        try {
            SessionHandoff.SessionPart sp = h.session();
            Map<String, Object> body = new LinkedHashMap<>();
            SessionMeta meta = SessionMeta.read(dir, objectMapper).orElse(null);
            UUID lessonId = resolveLessonId(sessionId, meta, sp == null ? null : sp.lessonId());
            if (lessonId != null) {
                body.put("lessonId", lessonId.toString());
            }
            if (meta != null && meta.occurrenceId() != null && lessonId != null && lessonId.equals(meta.lessonId())) {
                body.put("occurrenceId", meta.occurrenceId().toString());
                if (meta.occurrenceDate() != null) {
                    body.put("occurrenceDate", meta.occurrenceDate().toString());
                }
            }
            if (meta != null && meta.startedAt() != null) {
                body.put("recordedAt", meta.startedAt().toString());
            }
            body.put("status", sp != null && sp.status() != null ? sp.status() : "SCORED");
            if (sp != null) {
                if (sp.coordinateSystem() != null) {
                    body.put("coordinateSystem", sp.coordinateSystem());
                }
                if (sp.cameraConfigRef() != null) {
                    body.put("cameraConfigRef", sp.cameraConfigRef());
                }
                if (sp.generatedAt() != null) {
                    body.put("generatedAt", sp.generatedAt());
                }
            }
            body.put("dataDir", dir.toString());
            if (motionUri != null) {
                body.put("motionExportUri", motionUri);
            }
            cloud.reportSession(sessionId, body);
            return true;
        } catch (RuntimeException e) {
            log.warn("会话状态上报失败 session={}: {}", sessionId, e.getMessage());
            return false;
        }
    }

    private boolean pushClips(UUID sessionId, SessionHandoff h, String motionUri) {
        if (h.clips() == null || h.clips().isEmpty()) {
            return true;
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (SessionHandoff.ClipPart c : h.clips()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("studentId", c.studentId() == null ? null : c.studentId().toString());
            if (c.studentNo() != null && !c.studentNo().isBlank()) {
                m.put("studentNo", c.studentNo());   // 云端据学号解析 studentId(算法自管人脸→学号绑定)
            }
            m.put("clipIndex", c.clipIndex());
            m.put("actionType", c.actionType());
            m.put("startMs", c.startMs());
            m.put("endMs", c.endMs());
            if (c.releaseMs() != null) {
                m.put("releaseMs", c.releaseMs());
            }
            if (c.anchorCamera() != null) {
                m.put("anchorCamera", c.anchorCamera());
            }
            if (c.zoneId() != null) {
                m.put("zoneId", c.zoneId());
            }
            if (c.phases() != null) {
                m.put("phases", c.phases());
            }
            if (c.shotMade() != null) {
                m.put("shotMade", c.shotMade());
            }
            if (c.score() != null) {
                m.put("score", c.score());
            }
            if (motionUri != null) {
                m.put("motionUri", motionUri);   // 同 session 各 clip 共用逐帧文件,motionRange 区分
            }
            if (c.motionRange() != null) {
                m.put("motionRange", c.motionRange());
            }
            items.add(m);
        }
        try {
            // 批处理结果是这段录制完整、权威的片段集合:替换直播期间先落的片段(序号同样从 0 开始,不替换会被当作重复)
            cloud.pushActionClips(sessionId, items, props.getPublish().isReplaceLiveClips());
            return true;
        } catch (RuntimeException e) {
            log.warn("动作片段上报失败 session={} clips={}: {}", sessionId, items.size(), e.getMessage());
            return false;
        }
    }

    /** @return [成功数, 失败数];特征文件缺失/上传失败(登记了占位 uri)也算失败 */
    private int[] pushGalleries(UUID sessionId, Path dir, SessionHandoff h) {
        int[] result = {0, 0};
        if (h.galleries() == null) {
            return result;
        }
        for (SessionHandoff.GalleryPart g : h.galleries()) {
            try {
                int version = g.version() != null ? g.version() : 1;
                String storageUri = null;
                if (g.storageRelPath() != null) {
                    Path gp = dir.resolve(g.storageRelPath());
                    if (Files.exists(gp)) {
                        String key = "gallery/" + g.studentId() + "/v" + version + "/" + gp.getFileName();
                        storageUri = objectStore.put(key, gp, null).uri();
                    } else {
                        log.warn("gallery 特征文件缺失 session={} path={}", sessionId, gp);
                    }
                }
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("studentId", g.studentId() == null ? null : g.studentId().toString());
                body.put("version", version);
                // storage_uri 云端 @NotBlank:上传失败则给占位 uri,元数据先登记,特征回头补传
                body.put("storageUri", storageUri != null ? storageUri
                        : "s3://" + props.getMinio().getBucket() + "/gallery/" + g.studentId() + "/v" + version);
                if (g.faceModel() != null) {
                    body.put("faceModel", g.faceModel());
                }
                if (g.bodyModel() != null) {
                    body.put("bodyModel", g.bodyModel());
                }
                if (g.faceDim() != null) {
                    body.put("faceDim", g.faceDim());
                }
                if (g.bodyDim() != null) {
                    body.put("bodyDim", g.bodyDim());
                }
                if (g.sampleCount() != null) {
                    body.put("sampleCount", g.sampleCount());
                }
                if (g.enrolledCamera() != null) {
                    body.put("enrolledCamera", g.enrolledCamera());
                }
                if (g.enrolledAt() != null) {
                    body.put("enrolledAt", g.enrolledAt());
                }
                cloud.registerGallery(body);
                // 没有真实特征文件(未给路径、文件缺失或上传失败)时登记的是占位 uri,算失败
                result[storageUri != null ? 0 : 1]++;
            } catch (RuntimeException e) {
                log.warn("gallery 登记失败 session={} student={}: {}", sessionId, g.studentId(), e.getMessage());
                result[1]++;
            }
        }
        return result;
    }

    /**
     * 录制归属的课程。以边缘端开录时写的 meta.json 为准:它是在选课、开录的那一刻记下的。
     * 算法交接文件里的 lessonId 只在 meta.json 缺失时采用;两者不一致时记告警。
     * 交接文件把录制 id 写进 lessonId 是此前出过的问题,单独拦下,不往云端报。
     */
    private UUID resolveLessonId(UUID sessionId, SessionMeta meta, UUID handoffLessonId) {
        UUID fromMeta = meta == null ? null : meta.lessonId();
        if (handoffLessonId != null && handoffLessonId.equals(sessionId)) {
            log.warn("交接文件把录制 id 当作了 lessonId,忽略该字段 session={}", sessionId);
            handoffLessonId = null;
        }
        if (fromMeta != null) {
            if (handoffLessonId != null && !handoffLessonId.equals(fromMeta)) {
                log.warn("交接文件的 lessonId 与录制元数据不一致,以元数据为准 session={} meta={} handoff={}",
                        sessionId, fromMeta, handoffLessonId);
            }
            return fromMeta;
        }
        return handoffLessonId;
    }
}
