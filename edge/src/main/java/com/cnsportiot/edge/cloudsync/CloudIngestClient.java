package com.cnsportiot.edge.cloudsync;

import com.cnsportiot.contracts.error.BusinessException;
import com.cnsportiot.edge.config.EdgeProperties;
import com.cnsportiot.edge.domain.RosterEntry;
import com.cnsportiot.edge.exception.EdgeErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 云端 /api/ingest 客户端,edge 出云的唯一边界 */
@Component
public class CloudIngestClient {

    private static final Logger log = LoggerFactory.getLogger(CloudIngestClient.class);
    private static final String SERVICE_TOKEN_HEADER = "X-Service-Token";

    private final RestClient restClient;

    public CloudIngestClient(EdgeProperties props) {
        // 超时必须显式设置:默认不限时,云端挂起时会把调用线程(含定时任务线程)一直占住
        EdgeProperties.Cloud c = props.getCloud();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(1, c.getConnectTimeoutMillis()))).build());
        factory.setReadTimeout(Duration.ofMillis(Math.max(1, c.getReadTimeoutMillis())));
        this.restClient = RestClient.builder()
                .requestFactory(factory)
                .baseUrl(props.getCloud().getBaseUrl())
                .defaultHeader(SERVICE_TOKEN_HEADER, props.getCloud().getServiceToken())
                .build();
    }

    /**
     * 参课名单 + gallery 预拉取
     *
     * @throws BusinessException CLOUD_UNREACHABLE 网络不可达;CLOUD_REJECTED 云端返回非 0
     */
    @SuppressWarnings("unchecked")
    public List<RosterEntry> fetchRoster(UUID lessonId) {
        try {
            Map<String, Object> envelope = restClient.get()
                    .uri("/api/ingest/gallery/pull?lessonId={id}", lessonId)
                    .retrieve()
                    .body(Map.class);

            if (envelope == null || !Integer.valueOf(0).equals(envelope.get("code"))) {
                throw new BusinessException(EdgeErrorCode.CLOUD_REJECTED,
                        envelope == null ? "空响应" : String.valueOf(envelope.get("message")));
            }
            Map<String, Object> data = (Map<String, Object>) envelope.get("data");
            List<Map<String, Object>> students = (List<Map<String, Object>>) data.get("students");
            return students.stream().map(CloudIngestClient::toRosterEntry).toList();

        } catch (RestClientException e) {
            log.error("拉取名单失败 lessonId={}", lessonId, e);
            throw new BusinessException(EdgeErrorCode.CLOUD_UNREACHABLE, "拉取参课名单失败");
        }
    }

    @SuppressWarnings("unchecked")
    private static RosterEntry toRosterEntry(Map<String, Object> m) {
        Map<String, Object> g = (Map<String, Object>) m.get("gallery");
        boolean faceBound = Boolean.TRUE.equals(m.get("faceBound"));
        return new RosterEntry(
                UUID.fromString((String) m.get("studentId")),
                (String) m.get("studentNo"),
                (String) m.get("displayName"),
                (String) m.get("dominantHand"),
                faceBound,
                g == null ? null : UUID.fromString((String) g.get("galleryId")),
                g == null ? null : (Integer) g.get("version"),
                g == null ? null : (String) g.get("storageUri"),
                g == null ? null : (String) g.get("faceModel"),
                g == null ? null : (String) g.get("bodyModel"));
    }

    /** Session 生命周期上报 */
    public void reportSession(UUID sessionId, Map<String, Object> body) {
        try {
            restClient.put()
                    .uri("/api/ingest/sessions/{id}", sessionId)
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientException e) {
            throw failure(e, "Session 上报失败");
        }
    }

    /** 现场人脸身份绑定同步(global_id ↔ 学号/studentId);断网时由调用方保留本地绑定。 */
    public void syncFaceBinding(UUID lessonId, String localId, String globalId,
            String studentId, String studentNo, String edgeId) {
        if (globalId == null || globalId.isBlank()) {
            return;
        }
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        if (studentId != null) {
            body.put("studentId", studentId);
        }
        body.put("studentNo", studentNo);
        body.put("globalId", globalId);
        body.put("localId", localId);
        if (lessonId != null) {
            body.put("lessonId", lessonId.toString());
        }
        body.put("edgeId", edgeId);
        try {
            restClient.post()
                    .uri("/api/ingest/face-bindings")
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientException e) {
            throw new BusinessException(EdgeErrorCode.CLOUD_UNREACHABLE, "人脸绑定同步失败");
        }
    }

    /** 场边遥测批量上报(logs/metrics/runs 三类数据)。 */
    @SuppressWarnings("unchecked")
    public void pushEdgeTelemetry(Map<String, Object> body) {
        try {
            Map<String, Object> envelope = restClient.post()
                    .uri("/api/ingest/edge/telemetry")
                    .body(body)
                    .retrieve()
                    .body(Map.class);
            if (envelope == null || !Integer.valueOf(0).equals(envelope.get("code"))) {
                throw new BusinessException(EdgeErrorCode.CLOUD_REJECTED,
                        envelope == null ? "空响应" : String.valueOf(envelope.get("message")));
            }
        } catch (RestClientException e) {
            throw new BusinessException(EdgeErrorCode.CLOUD_UNREACHABLE, "场边遥测上报失败");
        }
    }

    /**
     * 即时反馈批量上云({@code POST /api/ingest/feedback},逐条以 eventId 幂等)。
     * {@code sessionId} 可空(实时时会话可能尚未建全,云端按 timestamp_ms 事后回填 clip)。
     *
     * @throws BusinessException CLOUD_UNREACHABLE 网络不可达
     */
    public void pushFeedback(UUID sessionId, List<Map<String, Object>> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        if (sessionId != null) {
            body.put("sessionId", sessionId.toString());
        }
        body.put("items", items);
        try {
            restClient.post()
                    .uri("/api/ingest/feedback")
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientException e) {
            throw failure(e, "即时反馈上报失败");
        }
    }

    /**
     * 动作片段批量上云({@code POST /api/ingest/action-clips},以 session+student+clipIndex
     * 幂等)。
     * 课后批处理产物出云主通道;云端据此派生 session_aggregate。
     *
     * @throws BusinessException CLOUD_UNREACHABLE 网络不可达
     */
    public void pushActionClips(UUID sessionId, List<Map<String, Object>> items) {
        pushActionClips(sessionId, items, false);
    }

    /**
     * 同上;{@code replaceExisting=true} 表示这一批是该录制完整、权威的片段集合(课后批处理结果),
     * 云端先删除该录制已有的片段(直播期间落的)再写入。
     */
    public void pushActionClips(UUID sessionId, List<Map<String, Object>> items, boolean replaceExisting) {
        if (items == null || items.isEmpty()) {
            return;
        }
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("sessionId", sessionId.toString());
        if (replaceExisting) {
            body.put("replaceExisting", true);
        }
        body.put("items", items);
        try {
            restClient.post()
                    .uri("/api/ingest/action-clips")
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientException e) {
            throw failure(e, "动作片段上报失败");
        }
    }

    /**
     * ReID gallery 登记({@code POST /api/ingest/gallery/register},敏感操作,云端记
     * audit_log)。
     * 注册完成后调用,把 face/body 模型与维度、样本数、storageUri 登记到云端。
     *
     * @throws BusinessException CLOUD_UNREACHABLE 网络不可达
     */
    public void registerGallery(Map<String, Object> body) {
        try {
            restClient.post()
                    .uri("/api/ingest/gallery/register")
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientException e) {
            throw new BusinessException(EdgeErrorCode.CLOUD_UNREACHABLE, "gallery 登记失败");
        }
    }

    /**
     * 区分"云端拒绝"与"云端不可达"。请求本身有问题(400/404/409/422 等)重发也不会成功,归为 CLOUD_REJECTED;
     * 网络错误、超时、5xx,以及 401/403/408/429(配置或限流问题,修好后重发可成功)归为 CLOUD_UNREACHABLE。
     * 待发队列据此决定重试还是放弃。
     */
    private static BusinessException failure(RestClientException e, String what) {
        if (e instanceof RestClientResponseException r) {
            int status = r.getStatusCode().value();
            boolean rejected = status >= 400 && status < 500
                    && status != 401 && status != 403 && status != 408 && status != 429;
            if (rejected) {
                return new BusinessException(EdgeErrorCode.CLOUD_REJECTED, what + "(HTTP " + status + ")");
            }
            return new BusinessException(EdgeErrorCode.CLOUD_UNREACHABLE, what + "(HTTP " + status + ")");
        }
        return new BusinessException(EdgeErrorCode.CLOUD_UNREACHABLE, what);
    }
}
