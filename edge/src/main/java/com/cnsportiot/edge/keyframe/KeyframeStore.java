package com.cnsportiot.edge.keyframe;

import com.cnsportiot.edge.config.EdgeProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 关键帧转存:把算法写在自己输出目录里的图片复制到 edge 的数据目录,再经
 * {@code GET /local/live/keyframes/{bucket}/{file}} 提供给大屏。
 *
 * <p>不直接读算法目录对外提供,原因有二:算法目录随会话清理,录制中的关键帧要跟录制一起留存,课后可复盘或上传;
 * 对外只暴露 edge 自己生成的文件名,不让请求里的路径触达算法目录。
 *
 * <p>存放位置:录制中为 {@code {data-root}/sessions/{录制id}/keyframes/},桶名为录制 id;
 * 未在录制时(只开了推理)为 {@code {data-root}/keyframes/live/},桶名为 {@code live},按 retention-days 清理。
 */
@Component
public class KeyframeStore {

    private static final Logger log = LoggerFactory.getLogger(KeyframeStore.class);

    public static final String LIVE_BUCKET = "live";
    public static final String URL_PREFIX = "/local/live/keyframes/";

    private static final Pattern SAFE_FILE = Pattern.compile("[A-Za-z0-9_.-]{1,160}");
    private static final Pattern SAFE_PART = Pattern.compile("[^A-Za-z0-9_-]+");

    private final EdgeProperties edgeProps;
    private final KeyframeProperties props;
    /** live 桶最近一次清理的日期,一天最多清理一次 */
    private final AtomicReference<LocalDate> lastPrune = new AtomicReference<>();

    public KeyframeStore(EdgeProperties edgeProps, KeyframeProperties props) {
        this.edgeProps = edgeProps;
        this.props = props;
    }

    /** 一张已转存的关键帧 */
    public record Stored(String bucket, String file, String url, String contentType) {}

    /**
     * 转存一张关键帧。算法给的路径必须落在源目录之内、是常见图片格式、大小不超过上限;
     * 任何一项不满足都只记日志并返回空,不影响同一动作的另一张。
     *
     * @param sourcePath  相对源目录的路径(算法 keyframes[].path)
     * @param inline      base64 图片(算法 keyframes[].image_b64),与 sourcePath 二选一
     * @param recordingId 当前录制;为空时存入 live 桶
     * @param actionId    动作标识,用于生成文件名
     * @param kind        load / release / action
     */
    public Optional<Stored> store(String sourcePath, String inline, UUID recordingId, String actionId, String kind) {
        try {
            String ext = extension(sourcePath, inline);
            if (ext == null) {
                log.debug("关键帧格式不支持或缺少来源 path={}", sourcePath);
                return Optional.empty();
            }
            byte[] inlineBytes = null;
            Path source = null;
            if (sourcePath != null && !sourcePath.isBlank()) {
                source = resolveSource(sourcePath);
                if (source == null) {
                    return Optional.empty();
                }
                if (Files.size(source) > props.getMaxImageBytes()) {
                    log.warn("关键帧超过大小上限,不转存 path={}", sourcePath);
                    return Optional.empty();
                }
            } else {
                if (!props.isAllowInline()) {
                    return Optional.empty();
                }
                inlineBytes = Base64.getDecoder().decode(inline.strip());
                if (inlineBytes.length == 0 || inlineBytes.length > props.getMaxImageBytes()) {
                    return Optional.empty();
                }
            }

            String bucket = recordingId != null ? recordingId.toString() : LIVE_BUCKET;
            Path dir = bucketDir(bucket);
            Files.createDirectories(dir);
            if (recordingId == null) {
                pruneLiveBucket(dir);
            }
            // 文件名由 edge 生成,带时间后缀:算法重启后 action_id 可能重复,不能互相覆盖
            String file = part(actionId) + "-" + part(kind) + "-"
                    + Long.toString(System.currentTimeMillis(), 36) + "." + ext;
            Path target = dir.resolve(file);
            Path tmp = dir.resolve(file + ".part");
            if (source != null) {
                Files.copy(source, tmp, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.write(tmp, inlineBytes);
            }
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return Optional.of(new Stored(bucket, file, URL_PREFIX + bucket + "/" + file, contentType(ext)));
        } catch (IOException | IllegalArgumentException e) {   // 后者含非法路径与非法 base64
            log.warn("关键帧转存失败 path={}: {}", sourcePath, e.toString());
            return Optional.empty();
        }
    }

    /** 按桶名与文件名找到已转存的图片;名称不合法或文件不存在时返回空 */
    public Optional<Path> resolve(String bucket, String file) {
        if (bucket == null || file == null || !SAFE_FILE.matcher(file).matches() || file.endsWith(".part")
                || contentTypeOf(file) == null) {
            return Optional.empty();
        }
        if (!LIVE_BUCKET.equals(bucket)) {
            try {
                bucket = UUID.fromString(bucket).toString();
            } catch (IllegalArgumentException e) {
                return Optional.empty();
            }
        }
        Path p = bucketDir(bucket).resolve(file);
        return Files.isRegularFile(p) ? Optional.of(p) : Optional.empty();
    }

    /** 按扩展名推断的图片类型;不是支持的图片时返回空 */
    public static String contentTypeOf(String file) {
        int dot = file.lastIndexOf('.');
        return dot < 0 ? null : contentType(file.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    // ---- 内部 ----

    private Path sourceRoot() {
        String root = props.getSourceRoot();
        if (root == null || root.isBlank()) {
            root = edgeProps.getLive().getAlgoOutputsDir();
        }
        return Path.of(root).toAbsolutePath().normalize();
    }

    /** 算法给的相对路径解析到源目录内;越界、绝对路径、符号链接指向外部都拒绝 */
    private Path resolveSource(String rel) throws IOException {
        Path root = sourceRoot();
        Path p = root.resolve(rel).normalize();
        if (Path.of(rel).isAbsolute() || !p.startsWith(root)) {
            log.warn("关键帧路径越出算法输出目录,已拒绝: {}", rel);
            return null;
        }
        if (!Files.isRegularFile(p)) {
            log.warn("关键帧文件不存在: {}", p);
            return null;
        }
        if (!p.toRealPath().startsWith(root.toRealPath())) {
            log.warn("关键帧路径经链接指向算法输出目录之外,已拒绝: {}", rel);
            return null;
        }
        return p;
    }

    private Path bucketDir(String bucket) {
        Path dataRoot = Path.of(edgeProps.getDataRoot());
        return LIVE_BUCKET.equals(bucket)
                ? dataRoot.resolve("keyframes").resolve(LIVE_BUCKET)
                : dataRoot.resolve("sessions").resolve(bucket).resolve("keyframes");
    }

    private void pruneLiveBucket(Path dir) {
        int days = props.getRetentionDays();
        LocalDate today = LocalDate.now();
        if (days <= 0 || today.equals(lastPrune.getAndSet(today))) {
            return;
        }
        Instant cutoff = Instant.now().minus(Duration.ofDays(days));
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(Files::isRegularFile).forEach(f -> {
                try {
                    if (Files.getLastModifiedTime(f).toInstant().isBefore(cutoff)) {
                        Files.deleteIfExists(f);
                    }
                } catch (IOException e) {
                    log.debug("清理过期关键帧失败 {}: {}", f, e.toString());
                }
            });
        } catch (IOException e) {
            log.debug("清理 live 关键帧目录失败: {}", e.toString());
        }
    }

    private static String extension(String path, String inline) {
        if (path != null && !path.isBlank()) {
            int dot = path.lastIndexOf('.');
            String ext = dot < 0 ? "" : path.substring(dot + 1).toLowerCase(Locale.ROOT);
            return contentType(ext) == null ? null : ("jpeg".equals(ext) ? "jpg" : ext);
        }
        return inline != null && !inline.isBlank() ? "jpg" : null;
    }

    private static String contentType(String ext) {
        return switch (ext) {
            case "jpg", "jpeg" -> "image/jpeg";
            case "png" -> "image/png";
            case "webp" -> "image/webp";
            default -> null;
        };
    }

    private static String part(String s) {
        String v = s == null ? "" : SAFE_PART.matcher(s).replaceAll("_");
        v = v.length() > 64 ? v.substring(v.length() - 64) : v;
        return v.isBlank() ? "x" : v;
    }
}
