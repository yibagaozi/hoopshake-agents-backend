package com.cnsportiot.cloud.service;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.data.domain.Page;

import com.cnsportiot.cloud.domain.enums.LessonStatus;
import com.cnsportiot.cloud.dto.request.LessonRequests;
import com.cnsportiot.cloud.dto.request.ScheduleRequests;
import com.cnsportiot.cloud.dto.response.LessonDtos;
import com.cnsportiot.cloud.dto.response.ScheduleDtos;

public interface LessonService {

    /** §5.1 创建课程 */
    LessonDtos.LessonResponse create(LessonRequests.CreateLessonRequest request, UUID loginTeacherId);

    /** §5.2 课程分页列表 */
    Page<LessonDtos.LessonResponse> findTeacherLessons(UUID loginTeacherId,
                                                       List<LessonStatus> statusList,
                                                       OffsetDateTime fromTime,
                                                       OffsetDateTime toTime,
                                                       int page,
                                                       int size);

    /** §5.3 课程详情 */
    LessonDtos.LessonResponse getDetail(UUID lessonId, UUID loginTeacherId);

    /** §5.4 更新课程 */
    LessonDtos.LessonResponse update(UUID lessonId, LessonRequests.UpdateLessonRequest request, UUID loginTeacherId);

    /** §5.5 状态推进 */
    LessonDtos.LessonResponse updateStatus(UUID lessonId, LessonRequests.UpdateLessonStatusRequest request, UUID loginTeacherId);

    /** §5.9 课堂实况 */
    LessonDtos.LessonLiveResponse getLive(UUID lessonId, UUID loginTeacherId);

    // ---- 学期与课次 ----

    /** 可选学期,创建周期课时选择 */
    List<ScheduleDtos.TermResponse> listTerms();

    /** 课程的全部课次,按日期升序,包含已取消的 */
    List<ScheduleDtos.OccurrenceResponse> listOccurrences(UUID lessonId, UUID loginTeacherId);

    /** 添加补课 */
    ScheduleDtos.OccurrenceResponse addMakeup(UUID lessonId, ScheduleRequests.MakeupOccurrenceRequest request,
                                              UUID loginTeacherId);

    /** 取消某一次课 */
    ScheduleDtos.OccurrenceResponse cancelOccurrence(UUID lessonId, UUID occurrenceId, String note,
                                                     UUID loginTeacherId);

    /** 恢复某一次已取消的课 */
    ScheduleDtos.OccurrenceResponse restoreOccurrence(UUID lessonId, UUID occurrenceId, UUID loginTeacherId);
}
