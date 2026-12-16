# A 至 E 增量包的前端接入清单

本文汇总增量包 A(场边存储与视频注册)、B(周期课程与对话记忆)、C(出手关键帧)、D(课堂事件待发队列与课后批处理)、E(运维遥测)带给前端的新接口、新字段与需要修改的地方。每一项写明所属应用、接口、字段和要做的改动;细节较多的部分给出对应的设计文档。

## 1. 总览

所有改动对现有前端都是向后兼容的:新字段追加在响应末尾,原有字段的含义不变,不传新增的请求字段时按原逻辑处理。唯一必须在周期课正式使用前完成的修改是教师端课程详情的“结束课程”按钮,见 2.1。

| 应用 | 来源 | 内容 | 优先级 |
| --- | --- | --- | --- |
| 教师端 | B | 课程详情的“结束课程”按钮改造 | 必须,周期课上线前完成 |
| 教师端 | B | 周期课程的新建、列表、详情、设置、课次日历 | 高 |
| 教师端(管理员) | B | 学期与节假日维护页面 | 高,周期课依赖学期 |
| 教师端(运维) | E | 首屏遥测卡片、设备详情、高频错误、日志与运行详情、指标趋势 | 中 |
| 教师端(运维) | B | 模型用量来源新增“记忆摘要” | 低 |
| 场边端 | A | 存储状态与清理、录制保留 | 高,已在 develop |
| 场边端 | A | 人脸注册支持视频导入 | 高,已在 develop |
| 场边端 | A | 开课时磁盘不足的提示 | 高,已在 develop |
| 场边端 | B | 选课列表显示今天的课次,顶部显示课次 | 中 |
| 场边端(大屏) | C | 出手关键帧展示 | 中,依赖算法侧合入 |
| 场边端 | D | 待上传状态 | 中 |
| 场边端 | D | 课后处理页面 | 低,等批处理正式开启 |
| 场边端 | 本地视频模拟 | 视频来源面板与模拟中的提示 | 中,测试与演示用 |
| 学生端 | B | 无必须修改 | 无 |

## 2. 教师端

### 2.1 周期课程(B)

完整设计见 `periodic-lessons-frontend.md`,以下是接口与字段的摘要。

课程请求(新建与修改)新增字段:

| 字段 | 说明 |
| --- | --- |
| `scheduleType` | `ONCE` 单次课(默认),`WEEKLY` 每周 |
| `termId` | 学期 id,周期课使用 |
| `weekday` | 每周几上课,1 为周一,7 为周日 |
| `startTime` | 上课开始时间,格式 `HH:mm` |
| `startDate`、`endDate` | 起止日期,格式 `yyyy-MM-dd`;不传则随学期 |

周期课提交时不传 `scheduledAt`。

课程响应新增 `scheduleType`、`termId`、`weekday`、`startTime`、`startDate`、`endDate` 与 `nextOccurrence`(下一次待上的课次,本学期没有时为空)。课堂实况响应新增 `occurrence`,表示今天的课次。

课次结构 `OccurrenceResponse`:`occurrenceId`、`lessonId`、`date`、`startsAt`、`endsAt`、`seqNo`(第几次课)、`status`、`origin`、`cancelReason`、`note`。

| 枚举 | 取值 |
| --- | --- |
| `status` | `SCHEDULED` 待上课,`ONGOING` 上课中,`FINISHED` 已上,`CANCELLED` 已取消 |
| `origin` | `RULE` 常规,`SINGLE` 单次,`MAKEUP` 补课,`AD_HOC` 临时 |
| `cancelReason` | `HOLIDAY` 放假,`TEACHER` 教师取消 |

新接口(教师角色):

| 接口 | 用途 |
| --- | --- |
| `GET /api/teacher/terms` | 新建周期课时的学期下拉 |
| `GET /api/teacher/lessons/{lessonId}/occurrences` | 课次日历 |
| `POST /api/teacher/lessons/{lessonId}/occurrences` | 添加补课,请求 `{date, startTime, note}` |
| `POST /api/teacher/lessons/{lessonId}/occurrences/{occurrenceId}/cancel` | 取消课次,请求 `{note}`,说明最多 128 字 |
| `POST /api/teacher/lessons/{lessonId}/occurrences/{occurrenceId}/restore` | 恢复课次 |

必须修改的一处:课程详情页的“开始上课”与“结束课程”。周期课被点一次“结束课程”,整个学期剩下的课次都会被取消。周期课不显示“开始上课”;“结束课程”改名为“结课”,放进“更多”菜单,并二次确认将被取消的课次数。单次课保持现状。

日期与时间的显示:`startsAt`、`endsAt` 等带偏移的时间戳转成本地时间显示;`date`、`startDate`、`endDate` 是不带时区的日期,直接显示,不要再做时区换算。

### 2.2 学期与节假日(B,管理员)

新接口(管理员角色):

| 接口 | 用途 |
| --- | --- |
| `GET /api/admin/terms` | 学期列表,每项 `{termId, name, startDate, endDate}` |
| `POST /api/admin/terms`、`PUT /api/admin/terms/{termId}`、`DELETE /api/admin/terms/{termId}` | 新建、修改、删除学期,请求 `{name, startDate, endDate}`;删除被课程引用的学期会被拒绝 |
| `GET /api/admin/holidays?year=` | 某年的节假日,每项 `{day, kind, name, followsWeekday, source}` |
| `POST /api/admin/holidays/import` | 批量导入,请求 `{items: [{day, kind, name, followsWeekday}], source, replaceYear}`,返回 `{changedDays, lessonsResynced}` |
| `DELETE /api/admin/holidays/{day}` | 删除某一天 |

`kind` 为 `HOLIDAY` 放假或 `WORKDAY` 调休上班;`followsWeekday` 只对调休上班日有效,表示当天按周几的课表上课,不上课时为空。

没有单独的“新增或修改一天”接口:单条新增或修改用导入接口提交一条 `items`,不要带 `replaceYear`。带 `replaceYear` 时,该年中本次没有提供的日期会被删除,页面应明确提示。

页面放在运维导航下,路由建议 `/ops/terms` 与 `/ops/holidays`。

### 2.3 运维台遥测(E)

接口参数与字段的完整说明见 `ops-telemetry.md` 第 3 节。

| 接口 | 页面上的用法 |
| --- | --- |
| `GET /api/ops/overview` 新增字段 `telemetry` | 首屏卡片:近 24 小时有上报的设备数、错误条数、告警条数、失败的进程运行数、运行中的进程数、最近上报时间。该字段可能为 `null`,此时隐藏卡片 |
| `GET /api/ops/edge/telemetry/brief?windowHours=` | 单独刷新首屏卡片 |
| `GET /api/ops/edge/devices`、`/edge/devices/{deviceId}` | 返回结构不变。场边现在会发心跳,设备会出现在列表里,见下表 |
| `GET /api/ops/edge/telemetry/summary?edgeId=&windowHours=` | 遥测页概览:按设备统计、高频错误、运行中与最近的进程 |
| `GET /api/ops/edge/telemetry/errors/top?edgeId=&level=&windowHours=&limit=` | 高频错误列表,`level` 为 `ERROR` 或 `WARN` |
| `GET /api/ops/edge/telemetry/logs/{id}` | 日志详情,含完整堆栈;高频错误的 `sampleLogId` 直接用于这里 |
| `GET /api/ops/edge/telemetry/runs/{runId}?recentLogs=` | 进程运行详情与最近日志 |
| `GET /api/ops/edge/telemetry/runs?status=` | `status` 可写多个,逗号分隔;失败筛选传 `FAILED,TIMEOUT,START_FAILED,INTERRUPTED`,运行中传 `STARTING,RUNNING` |
| `GET /api/ops/edge/telemetry/metrics/latest?edgeId=&windowMinutes=` | 设备详情页的指标当前值 |
| `GET /api/ops/edge/telemetry/metrics/series?edgeId=&metricName=&from=&to=&bucketSeconds=` | 趋势图 |

设备详情的 `metrics` 来自心跳,主要字段:

| 字段 | 含义 |
| --- | --- |
| `sessionId`、`sessionLessonId`、`sessionStartedAt` | 当前录制;`reportedStatus` 为录制状态 `IDLE`、`READY`、`RECORDING`、`PAUSED`、`ENDED` |
| `lessonId`、`lessonTitle` | 当前选中的课程 |
| `camerasTotal`、`camerasOnline`、`camerasOffline`、`camerasNoSignal` | 机位总数、在线数、离线机位列表、在线但黑屏的机位列表 |
| `mediamtx`、`captureRecording` | 推流服务状态、是否在录 |
| `diskFreeBytes`、`diskTotalBytes`、`diskFreePercent`、`recordableMinutes` | 磁盘与可录分钟数 |
| `cvState`、`cvSession`、`cvRestartCount`、`cvWsConnected` | 算法进程状态、会话、重启次数、算法推流连接 |
| `cpuPercent`、`heapUsedBytes`、`heapMaxBytes`、`uptimeSeconds` | 场边程序资源与运行时长 |
| `telemetryPending`、`telemetryDropped` | 遥测队列积压与丢弃数 |

`lastError` 在录制中机位离线、磁盘剩余低于 5%、算法进程停止重启时有值,正常时为空,可直接作为设备的告警文字。

注意事项:

1. 时间参数为带时区偏移的格式,例如 `2026-12-02T08:00:00+08:00`;放在查询串里时 `+` 编码为 `%2B`。
2. 趋势图中名字以 `.total` 或 `.count` 结尾的指标是累计值,取每个点的 `last`,不要取 `avg`。
3. 设备离线时,它最后上报为运行中的进程不会再更新,页面应结合设备的在线状态显示“状态未知”。

### 2.4 模型用量来源(B)

`/api/ops/token-usage/*` 返回的来源中新增 `MEMORY_SUMMARY`,表示对话记忆的摘要压缩。这部分用量记账但不计入账号周配额。前端如果把来源名写成了固定映射,补一个显示名“记忆摘要”。

### 2.5 对话(B)

教师与学生对话没有新接口。对话中可能出现两个新的工具调用事件,显示文字分别为“正在查看该学生的学情档案…”和“正在查看你的学习档案…”。前端若按事件里的显示文字通用展示,无需修改。

## 3. 场边端

### 3.1 存储状态与清理(A,已在 develop)

| 接口 | 用途 |
| --- | --- |
| `GET /local/storage?retentionDays=` | 存储状态;带 `retentionDays` 时为按该天数的预览,`policy.preview` 为 true |
| `POST /local/storage/cleanup?retentionDays=` | 立即清理 |
| `PUT /local/storage/sessions/{sessionId}/keep?keep=true` | 设置或取消某段录制的“保留”,保留的录制不会被清理 |

存储状态的主要字段:`totalBytes`、`freeBytes`、`minutesLeft`(按码率与机位数估算的可录分钟数)、`rawBytes`、`sessions`、`eligibleSessions`、`eligibleBytes`、`policy`,以及每段录制的 `items`。每段录制包含 `sessionId`、`lessonId`、起止时间、`rawBytes`、各机位文件(含平均码率 `avgMbps`)、`handoff`、`published`、`keep`、`rawDeleted`、`eligible` 与不可清理的原因 `reason`。清理结果返回删除的录制数、文件数、字节数与清理后的剩余空间。

### 3.2 人脸注册的视频导入(A,已在 develop)

| 接口 | 用途 |
| --- | --- |
| `GET /local/enroll/videos` | 导入目录里可用的视频,每项 `{video, sizeBytes, modifiedAt}` |
| `POST /local/enroll/import` | multipart 上传并立即开始注册:`file`、`session`,可选 `seconds`、`sampleHz`、`expectedPersons`;单个文件最大 4GB |
| `POST /local/enroll/start` 新增可选字段 `video` | 用导入目录里已有的视频注册,取值为 `/local/enroll/videos` 返回的 `video` |

两种方式都返回注册运行状态,与原来一样通过 `GET /local/enroll/status` 轮询。已有注册任务在运行时返回 `40916`。

### 3.3 开课时磁盘不足(A,已在 develop)

开始录制时,可用空间低于配置的阈值会返回 `50700`(HTTP 507),消息中包含剩余空间。前端显示后端返回的提示,并引导到存储页面清理。阈值默认为 0,即只告警不拒绝,现场按需开启。

### 3.4 选课与课次(B)

1. 选课列表中的周期课显示今天的课次:`nextOccurrence.date` 等于今天时显示“今天 第 N 次课”,否则显示下次上课日期,今天有课的排在前面。
2. 选择今天没有课的周期课时弹出确认,说明开始录制后会记为临时课次。
3. `GET /local/state` 的 `session` 新增 `occurrenceId` 与 `occurrenceDate`,顶部状态区显示课次;同一课次可能有多段录制。

详见 `periodic-lessons-frontend.md` 第 4 节。

### 3.5 出手关键帧(C,大屏与操作台)

WebSocket(`/ws/display`、`/ws/console`)新增事件 `actionKeyframes`,每个动作一条,包含两张关键帧的图片地址、投篮人的关键点、关节角与检查点标注。图片地址为 `GET /local/live/keyframes/{bucket}/{file}`,可长缓存,404 时退回示意图。事件不带关键帧或列表为空时也退回示意图。

字段、标注规则与已知限制见 `release-keyframes.md` 第 4 至第 7 节。这项功能依赖算法侧的关键帧改动,该改动尚未合入算法仓库,前端可以先按文档开发。

### 3.6 待上传状态(D)

`GET /local/outbox` 返回 `{enabled, pending, delivered, dead, dropped, consecutiveFailures, nextAttemptAt, lastError}`。录制登记、动作片段与即时反馈先存在场边,再上传云端。

建议在操作台显示“待上传 N 条”:`pending` 大于 0 且 `consecutiveFailures` 大于 0 时显示“云端暂不可达,数据已保存在本机,恢复后自动上传”与 `lastError`;`dead` 大于 0 时提示有数据被云端拒收,需要运维排查。

### 3.7 课后处理(D)

| 接口 | 用途 |
| --- | --- |
| `GET /local/batch?limit=` | 总览:`enabled`、`commandConfigured`、`autoOnStop`、`running`、`pending` 与各录制的状态 |
| `GET /local/session/{sessionId}/batch` | 单段录制的处理与出云状态 |
| `POST /local/session/{sessionId}/process?force=` | 处理或重跑 |
| `POST /local/batch/process-pending?limit=&force=` | 批量补跑,返回 `{queued, skipped}`,跳过项带原因 |
| `POST /local/session/{sessionId}/publish` | 不重跑算法,重新上传已有结果 |

单段录制的状态字段:`state`(`NONE`、`QUEUED`、`RUNNING`、`SUCCEEDED`、`FAILED`、`INTERRUPTED`)、`trigger`、`attempts`、各时间点、`exitCode`、`message`、`rawAvailable`、`handoff`、`published`、`publishAttempts`、`publishedAt`、`processable` 与 `note`。按钮是否可点以 `processable` 为准,不可点时显示 `note`。

1. 上课录制期间,处理与补跑返回 `40910`,提示“下课后再操作”;带 `force=true` 可以强制运行,但会与直播推理争用显卡,界面上不建议提供。
2. 批处理关闭时返回 `50331`。批处理默认关闭,`enabled` 为 false 时隐藏整个页面即可。
3. 没有交接文件时重新上传返回 `40915`。

这一页可以等算法提供批处理入口、批处理正式开启后再做。

### 3.8 本地视频模拟

用本地视频代替摄像头推流,用于测试与演示。原理、视频准备与联调注意事项见 `capture-simulation.md`。

| 接口 | 用途 |
| --- | --- |
| `GET /local/capture/videos` | 视频目录里的视频与自动归成的分组 `{name, files, complete}` |
| `GET /local/capture/source` | 当前来源,`mode` 为 `DEVICE` 或 `FILE`;`available` 为 false 时隐藏整个面板 |
| `PUT /local/capture/source` | 切换,请求 `{group}` 或 `{files: {cam_01: "v3/1-1.mkv"}}`,可选 `startSeconds`、`transcode`、`loop` |
| `DELETE /local/capture/source` | 切回摄像头 |

建议的界面:

1. 操作台增加“视频来源”面板:显示当前来源;“使用本地视频”打开选择框,列出分组(不完整的分组标出缺少的机位),也可以逐个机位选择文件,并填写起始秒数;“切回摄像头”按钮。
2. 正在录制或暂停时两个按钮置灰,接口此时返回 `40910`。
3. `GET /local/state` 的 `capture.simulation` 存在时,操作台与大屏顶部显示醒目提示“当前播放本地视频,不是摄像头画面”,并列出各路视频。使用摄像头时这个字段不出现,不是 null。
4. 运维台的设备详情中,`metrics.captureSource` 为 `FILE` 时显示“模拟”标记。

## 4. 学生端

本批改动没有必须修改的地方。`periodic-lessons-frontend.md` 第 5 节列出的按课程分组报告、首页“下次上课”卡片,依赖后端后续补充接口,暂不实施。对话中的新工具事件见 2.5。

## 5. 新出现的错误码

| 错误码 | HTTP | 场景 | 前端处理 |
| --- | --- | --- | --- |
| 40000 | 400 | 周期课缺少必填的排课字段、起止日期不合法、补课日期早于今天、节假日数据非法 | 显示后端返回的消息 |
| 40400 | 404 | 课次不存在,或不属于这门课程 | 刷新课次列表 |
| 40910 | 409 | 补课日期当天已有该课程的课次;取消已有录制或已过去的课次;恢复未被取消或已过去的课次;已开课的课程切换上课方式;修改已结课的课程;上课期间触发课后处理 | 显示后端返回的消息,其中补课冲突可提示“这一天已经有这门课” |
| 40915 | 409 | 重新上传时没有交接文件 | 提示先完成课后处理 |
| 40916 | 409 | 已有人脸注册任务在运行 | 提示稍后再试 |
| 50331 | 503 | 课后批处理未开启或未配置 | 隐藏或禁用课后处理功能 |
| 50334 | 503 | 本地视频模拟在配置中关闭 | 隐藏视频来源面板 |
| 50350 | 503 | 切换视频来源时本地流媒体服务未就绪 | 提示稍后重试 |
| 50700 | 507 | 开课时磁盘空间不足 | 显示提示并引导到存储页面 |

## 6. 建议的上线顺序

1. 教师端课程详情的“结束课程”按钮改造(B)。只依赖课程响应中的 `scheduleType`,后端未上线时该字段不存在,按单次课处理。
2. 场边端存储页面与视频导入(A),后端已在 develop。
3. 周期课程的教师端页面与管理员的学期、节假日页面(B)。
4. 运维台遥测(E)与场边端待上传状态(D)。
5. 场边端选课与课次显示(B)。
6. 出手关键帧(C),等算法侧合入。
7. 课后处理页面(D),等批处理正式开启。
