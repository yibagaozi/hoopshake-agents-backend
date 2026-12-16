package com.cnsportiot.edge.cv;

import com.cnsportiot.contracts.id.OccurrenceIds;
import com.cnsportiot.contracts.id.TypedKeys;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;
import java.util.UUID;

/**
 * 一次直播推理进程的作用域。
 *
 * <p>算法侧的产物按三种作用域存放,边缘端拉起进程时分别给出:
 * <ul>
 *   <li>课程(lesson):人脸库、标定、同步偏移。一学期内不变,每周复用,命令行占位符 {@code {lesson}},裸 UUID;</li>
 *   <li>课次(occurrence):直播事件 events.jsonl。每周一份,占位符 {@code {occurrence}},形如 {@code occ_<uuid>};</li>
 *   <li>录制(recording):一节课中途重启采集会有多段。直播进程不按它分目录,
 *       占位符 {@code {recording}} 只供日志与将来的批处理使用,形如 {@code rec_<uuid>}。</li>
 * </ul>
 * 课次与录制带类型前缀,是为了让三类 UUID 在算法侧不会再被混用:算法回显 {@code occ_…} 时,
 * 边缘端一眼就能判断它是不是当前这节课。
 *
 * @param fallbackSession 没有课程时(纯录制、手动按钮不带参数)使用的会话名,如配置的 default-session
 */
public record CvLaunch(UUID lessonId, UUID occurrenceId, UUID recordingId, String fallbackSession) {

    /** 上课录制时拉起 */
    public static CvLaunch forRecording(UUID lessonId, UUID occurrenceId, UUID recordingId) {
        return new CvLaunch(lessonId, occurrenceId, recordingId, null);
    }

    /**
     * 操作台手动拉起({@code POST /local/cv/start?session=…})。传入的是课程 id 时,课次取学校时区的今天;
     * 不是 UUID 的值(如开发用的 {@code live})原样作为会话名,行为与改造前一致。
     */
    public static CvLaunch manual(String session, ZoneId zone) {
        if (session == null || session.isBlank()) {
            return new CvLaunch(null, null, null, null);
        }
        UUID lessonId = TypedKeys.decode(TypedKeys.Kind.LESSON, session.strip())
                .or(() -> parseUuid(session.strip()))
                .orElse(null);
        if (lessonId == null) {
            return new CvLaunch(null, null, null, session.strip());
        }
        return new CvLaunch(lessonId, OccurrenceIds.of(lessonId, LocalDate.now(zone)), null, null);
    }

    /** 课程作用域的键:课程 id;没有课程时为会话名 */
    public String lessonKey(String defaultSession) {
        return lessonId != null ? lessonId.toString() : fallback(defaultSession);
    }

    /** 课次作用域的键:{@code occ_<uuid>};没有课次时退回课程键,与改造前的单一会话名一致 */
    public String occurrenceKey(String defaultSession) {
        return occurrenceId != null ? TypedKeys.occurrence(occurrenceId) : lessonKey(defaultSession);
    }

    /** 录制作用域的键:{@code rec_<uuid>};手动拉起时没有录制,为空串 */
    public String recordingKey() {
        return recordingId != null ? TypedKeys.recording(recordingId) : "";
    }

    private String fallback(String defaultSession) {
        return fallbackSession != null ? fallbackSession : defaultSession;
    }

    private static Optional<UUID> parseUuid(String s) {
        try {
            return Optional.of(UUID.fromString(s));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
