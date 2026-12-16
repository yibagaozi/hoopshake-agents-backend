package com.cnsportiot.edge.realtime;

import com.cnsportiot.edge.domain.enums.SessionState;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** WS 事件载荷模型 */
public final class WsEvents {

    private WsEvents() {
    }

    /**
     * 3D 骨架帧
     *
     * @param persons 画面内所有人;未被 ReID 识别的 studentId 为 null
     */
    public record PoseFrame(
            String camId,
            long frameNo,
            List<Person> persons) {

        /**
         * @param keypoints 17 点,顺序按 COCO;每点 [x, y, z, score]
         * @param bbox      [x, y, w, h],归一化到 0~1
         */
        public record Person(
                UUID studentId,
                String displayName,
                double confidence,
                List<double[]> keypoints,
                double[] bbox) {
        }
    }

    /**
     * 动作评测采样(CV 上行 → 实时规则引擎输入)。与 {@link ActionFocus}(大屏展示)分离:
     * 这条只为"逐相位判定"。{@code measured} 是单机位 2D 可算量,如 {@code {"elbow_angle":118,"knee_angle":100}};
     * 腕屈角需手部关键点,COCO-17 不含,故实时层不评腕角(见 docs/edge/realtime-rule-engine.md)。
     */
    public record ActionSample(
            UUID sessionId,
            UUID studentId,
            String displayName,
            String studentNo,
            String actionType,
            String phase,
            java.util.Map<String, Object> measured,
            /** high / medium / low */
            String identityConfidence,
            Double confidence,
            String sourceCamera,
            Double timestampMs,
            OffsetDateTime occurredAt) {
    }

    /**
     * 算法 v2.2.0 直播 {@code action_finalized} 的解析结果(edge 内部载荷)。
     * 身份是算法的 {@code stu_XX}(当堂)/ {@code globalId}(跨课次人脸);edge 经绑定表映射到学号/UUID。
     * {@code angles} 是该动作 [start,end] 区间的逐时刻关节角序列(每行 {t_ms, shooting_elbow, right_knee, ...})
     */
    public record ActionFinalized(
            String algoSessionId,
            String studentLocalId,
            String globalId,
            String actionType,
            Double startMs,
            Double endMs,
            Double releaseMs,
            Boolean made,
            Double confidence,
            String identityConfidence,
            String identitySource,
            List<java.util.Map<String, Object>> phases,
            List<java.util.Map<String, Object>> angles) {
    }

    /** 当前聚焦的动作,大屏中央区用 */
    public record ActionFocus(
            UUID studentId,
            String displayName,
            String studentNo,
            String actionType,
            String actionLabel,
            /** 关键测量值,如 {"elbow_angle": 118, "deviation": 20} */
            java.util.Map<String, Object> measured) {
    }

    /**
     * 待绑定人脸提示(→ 操作台/注册页):直播里出现未绑学号的身份在投篮,提醒教师去 {@code /local/enroll/bind} 输学号。
     * enrollSession 便于前端直接拉该注册 session 的缩略图看脸;stu_XX 无缩略图时前端仅提示“有未登记面孔”。
     */
    public record EnrollNeeded(
            String studentLocalId,
            String globalId,
            String actionType,
            OffsetDateTime occurredAt) {
    }

    /** 即时反馈提示,结构对齐云端 §10.3 items[] */
    public record Cue(
            String eventId,
            UUID studentId,
            String displayName,
            String actionType,
            String checkpointId,
            String checkpointLabel,
            /** MINOR / MAJOR / POSITIVE */
            String severity,
            String cueText,
            java.util.Map<String, Object> measured,
            Double confidence,
            String sourceCamera,
            OffsetDateTime occurredAt) {
    }

    /** 安全告警:词表中 safety=true 的检查点触发 */
    public record SafetyAlert(
            String eventId,
            UUID studentId,
            String displayName,
            String actionType,
            String checkpointId,
            String message,
            OffsetDateTime occurredAt) {
    }

    /** 机位状态,与 GET /local/state 的 cameras[] 同口径 */
    public record CameraStatusEvent(
            String camId,
            String role,
            boolean online,
            boolean signal,
            double fps) {
    }

    /** 会话状态跃迁 */
    public record SessionStatusEvent(
            UUID sessionId,
            UUID lessonId,
            SessionState state,
            List<String> unavailableCameras) {
    }

    /** 现场注册采集进度 */
    public record EnrollProgressEvent(
            UUID taskId,
            String studentNo,
            String status,
            int capturedFrames,
            int totalFrames) {
    }

    /**
     * 会话批处理完成信号(触发出云),由 {@code SessionBatchOrchestrator} 或算法经 /internal/cv/stream 上行发出。
     * {@code SessionPublishListener} 只取 {@code sessionId};{@code source} 供日志区分来源(batch / manual-publish / cv)。
     */
    public record SessionProcessed(UUID sessionId, String source) {
    }

    /**
     * 一个动作的出手关键帧(→ 大屏/操作台)。每个带关键帧的动作一条,与 {@link ActionFocus} 同时发出,
     * 是它的超集:身份、动作、命中之外,多了两张图与该帧的实测标注。
     *
     * @param actionId       同一会话内唯一的动作标识,算法给出;旧版算法缺省时由 edge 拼出
     * @param sessionId      当前录制 id;只开推理未录制时为空
     * @param studentLocalId 算法的当堂编号 stu_XX,未绑定学号时前端可据此提示
     * @param releaseMs      出手时刻(算法时钟,毫秒);非投篮动作为空
     * @param keyframes      按时间先后排列,一般两张;算法这次没取到画面时为空列表,前端退回示意图
     */
    public record ActionKeyframes(
            String actionId,
            UUID sessionId,
            UUID studentId,
            String displayName,
            String studentNo,
            String studentLocalId,
            String globalId,
            String actionType,
            String actionLabel,
            Boolean made,
            Double releaseMs,
            List<Keyframe> keyframes,
            OffsetDateTime occurredAt) {
    }

    /**
     * 一张关键帧。
     *
     * @param kind       load(蓄力,上篮为起跳)/ release(出手);pass、triple_threat 为 load / action
     * @param label      大屏标题,如"蓄力"、"出手"
     * @param url        edge 上的图片地址,同源相对路径,如 /local/live/keyframes/{bucket}/{file}
     * @param tMs        该帧时刻(算法时钟,毫秒)
     * @param camera     取自哪一路机位
     * @param keypoints  COCO-17 关键点,每点 [x, y, score],x/y 归一化到图片宽高(0~1,可能略超出);没认出投篮人时为空
     * @param angles     该帧关节角(度),键同算法 angle_keys;缺测的键不出现
     * @param highlights 该帧对应相位的检查点实测,供前端在图上标注
     */
    public record Keyframe(
            String kind,
            String label,
            String url,
            Double tMs,
            String camera,
            Integer width,
            Integer height,
            List<double[]> keypoints,
            java.util.Map<String, Double> angles,
            List<KeyframeHighlight> highlights) {
    }

    /**
     * 关键帧上的一处检查点标注。
     *
     * @param status     OK 在达标带内 / LOW 低于下界 / HIGH 高于上界 / UNKNOWN 该帧缺测
     * @param jointIndex 标注所在关节的 COCO-17 下标(肘 7/8、腕 9/10、膝 13/14),前端据此在 keypoints 上定位
     */
    public record KeyframeHighlight(
            String checkpointId,
            String label,
            String metric,
            Double value,
            Double min,
            Double max,
            String unit,
            String status,
            Integer jointIndex,
            boolean safety) {
    }
}

