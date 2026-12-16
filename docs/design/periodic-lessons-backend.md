# 周期课程与课次:后端设计与实现说明

本文说明两件相互关联的改动:一是把课程从"一次性"改为"学期内每周固定时间重复、避开法定假日";二是理清课程、课次、录制三者的标识与关联,解决算法侧把录制会话 id 当作课程 id 的问题。后端改动以增量包交付,数据库改动见 `cloud/src/main/resources/db/schedule.sql`,前端与算法的改动另见 `periodic-lessons-frontend.md` 与 `periodic-lessons-algorithm.md`。

## 1. 现状与问题

改造前,一门课程只有一个上课时间 `lesson.scheduled_at`。边缘端每次"开始上课"都会生成一个新的随机 UUID 作为录制会话 id(云端表 `training_session` 的主键),课程本身也有一个 UUID。两个 UUID 在以下几处被混用:

1. 边缘端拉起直播推理时,把课程 id 作为算法的 `--session` 与 `--gallery-session` 传入(`run_live_ws.py run --session {课程id}`);人脸注册和球场标定也以课程 id 作为 `--session`。
2. 课后批处理的命令行模板以录制会话 id 作为 `--session`(`run_session.py --session {sessionId}`)。
3. 于是算法侧同一个参数名 `--session` 有时是课程 id,有时是录制 id。算法的产物目录、事件里回显的 `session_id`、交接文件里的 `lessonId` 都依赖这个参数,出现过把录制 id 写进 `lessonId` 的情况。
4. 边缘端出云时优先采用算法交接文件里的 `lessonId`,云端 `PUT /api/ingest/sessions/{id}` 既不校验该课程是否存在,也不校验它是否与路径里的录制 id 相同。错误的关联因此会被原样写进数据库。

课程改为周期性之后,问题会更明显:

1. 直播产物按 `--session` 分目录。课程 id 一学期不变,每周的事件文件会追加进同一个目录,无法区分是哪一周的课。
2. 人脸注册按课程存放,算法每次注册都从 `stu_00` 重新编号。若中途重新注册,边缘端按课程保存的 `stu_XX → 学号` 绑定不会随之更新,下一次上课会把 A 的动作记到 B 名下。
3. 教师端"课堂实况"取的是整门课最近一段未出报告的录制,周期课会把上周遗留的录制当成今天的课堂。

## 2. 概念模型

改造后明确三层关系:课程 1 对多 课次,课次 1 对多 录制。

1. 课程(lesson):学期内不变的定义,包括名单、训练动作、检查点,以及边缘端的人脸库、标定、同步偏移。周期课在课程上记录上课星期、开始时间与起止日期。
2. 课次(lesson_occurrence):某门课在某一天的一次上课。由规则展开生成,也可以由教师补课或边缘端在未排课日期开录时补建。课次是"第几次课"、"国庆节停课"这类概念的载体。
3. 录制(training_session):边缘端一次开始到结束的采集。一节课中途重启采集会产生多段录制,它们属于同一个课次。

单次课仍然保留,行为与改造前一致,只是同样会有一个课次与之对应,使三层关系在两种课程上统一。

## 3. 标识方案

### 3.1 课次 id 由课程 id 与日期推导

课次 id 不使用随机值,而是按 UUIDv5 由课程 id 与上课日期推导:

```
命名空间  e70974bb-6bd4-419e-9d08-290291bdaf40
名称      occurrence:<课程 id 小写>:<YYYY-MM-DD>
课次 id   UUIDv5(命名空间, 名称)
```

例如课程 `11111111-1111-1111-1111-111111111111` 在 2026-10-14 的课次 id 为 `f22c1a5d-e1c5-5cc0-ae7c-715bc796fa89`。Java(`contracts` 模块的 `OccurrenceIds`)、PostgreSQL(`uuid_generate_v5`)、Python(`uuid.uuid5`)三处计算结果一致,已用测试向量核对。

这样做有三点好处。第一,同一门课同一天最多一个课次,重复上报天然幂等。第二,边缘端断网时也能算出与云端一致的课次 id,不需要先向云端申请。第三,云端可以按课程 id 与日期重新推导并比对上报值,任何把别的 id 填进课次字段的错误都会被识别出来。

上课日期按学校所在时区计算。云端配置 `hoopshake.schedule.zone` 与边缘端配置 `hoopshake.edge.live.zone` 必须一致,默认都是 `Asia/Shanghai`,也都可以用环境变量 `HOOPSHAKE_SCHEDULE_ZONE` 统一设置。

### 3.2 进程边界使用带类型前缀的键

边缘端与算法之间通过命令行参数、目录名和事件载荷传递标识,这些地方只能看到字符串,无法从格式上区分三种 UUID。因此在进程边界统一使用带前缀的键:课程 `les_`,课次 `occ_`,录制 `rec_`(`contracts` 模块的 `TypedKeys`)。为兼容现有的人脸库与标定目录,课程键在命令行上仍使用裸 UUID,课次与录制一律带前缀。

前缀只用于进程边界。云端数据库和云边之间的 JSON 接口继续使用原生 UUID,那里字段名本身已经区分了类型(`lessonId`、`occurrenceId`、`sessionId`)。

### 3.3 算法侧各类产物的作用域

| 产物 | 作用域 | 命令行参数 |
| --- | --- | --- |
| 人脸库(gallery) | 课程 | `--gallery-session {lesson}` |
| 球场标定 | 课程 | `--calib-dir {calibDir}` |
| 机位同步偏移 | 课程 | `--sync-json data/outputs/live/{lesson}/sync.json` |
| 直播事件 events.jsonl | 课次 | `--session {occurrence}` |
| 课后批处理产物 | 录制 | 批处理模板的 `{sessionId}` 或 `{recordingKey}` |

第一阶段不改算法代码,只调整边缘端传给算法的参数。算法的 `run` 默认按 `--session` 推导标定目录和同步文件位置,`--session` 改成课次键之后,这两个文件必须显式指回课程级目录,否则每周都会被当作未标定、未同步。

## 4. 数据模型

新增三张表,扩展两张表。完整定义与注释见 `schedule.sql`。

1. `academic_term` 学期:名称(唯一)、开始日期、结束日期。
2. `holiday_calendar` 节假日:日期(唯一)、类型 `HOLIDAY`(放假)或 `WORKDAY`(调休上班)、名称、`follows_weekday`、来源。`follows_weekday` 只对调休上班日有效,表示学校规定当天按周几的课表上课;为空表示学校未安排,不额外加课,也不取消原有的课。
3. `lesson_occurrence` 课次:主键为推导出的课次 id,课程 id 与日期唯一;开始与结束时间;第几次课 `seq_no`(已取消的为空);状态 `SCHEDULED`、`ONGOING`、`FINISHED`、`CANCELLED`;来源 `SINGLE`(单次课)、`RULE`(周期规则)、`MAKEUP`(教师补课)、`AD_HOC`(未排课日期收到录制时补建);取消原因 `HOLIDAY` 或 `TEACHER` 及说明。
4. `lesson` 增加 `schedule_type`(`ONCE` 或 `WEEKLY`,默认 `ONCE`)、`term_id`、`weekday`(1 为周一,7 为周日)、`start_time`、`start_date`、`end_date`。
5. `training_session` 增加 `occurrence_id`。

周期课的 `scheduled_at` 冗余保存第一次未取消课次的开始时间。现有前端和列表接口按 `scheduled_at` 排序,有了这个值,不改前端也能大致正确地工作。

## 5. 排课规则

### 5.1 展开

周期课按"上课星期 + 起止日期"逐日展开,并结合节假日表:

1. 放假日不上课。该日期如果原本应有课,生成一个状态为已取消、原因为节假日的课次,说明字段写节日名。保留这个课次是为了让师生在日历上看到"国庆节停课",而不是这一周凭空消失。
2. 调休上班日按 `follows_weekday` 指定的星期上课。例如学校规定 10 月 10 日(周六)按周三课表上课,则每周三的课在 10 月 10 日也会生成课次,原本周六的课当天不上。
3. 未指定课表的调休上班日不额外加课,也不取消原有的课。

### 5.2 重新同步

以下操作都会触发重新同步:创建或修改周期课的排课字段、修改学期起止日期、导入或更正节假日。同步遵循下列规则,保证任何一次同步都可以安全地重复执行:

1. 只处理今天及以后的日期。过去的课次是历史,不补不删。新建一门学期中途开始的周期课时,也不会补出今天之前的课次。
2. 已有录制的课次一律不删不取消。实际发生优先于计划。
3. 教师手动取消的课次不会被自动恢复;教师添加的补课和边缘端补建的临时课次不会被自动删除。
4. 规则生成的课次:应上课而不存在的补建;因放假取消、而节假日数据撤销后又应上课的自动恢复;规则改变后不再应上课且没有录制的删除;时间变化的同步更新开始与结束时间。
5. 教师恢复一个因放假取消的课次时,该课次改记为补课。否则下一次同步会因为当天仍是放假日而再次取消它,教师的决定就被覆盖了。

### 5.3 编号与结课

未取消的课次按日期顺序编号为第几次课,任何增删取消恢复之后都会重新编号。周期课在整个学期内处于"进行中",单次课仍然只有未开课时可以修改。教师把周期课置为已结课时,今天及以后还没有录制的课次全部取消,说明为"课程已结课"。

## 6. 录制与课次的关联

### 6.1 边缘端

1. 开录时,边缘端用课程 id 与学校时区的今天推导课次 id,写入 `RecordingSession`、局域网接口的 `SessionResponse`(新增 `occurrenceId`、`occurrenceDate`)和录制目录下的 `meta.json`。`meta.json` 另有 `keys` 字段,记录传给算法的三个带前缀的键。
2. `meta.json` 是"这段录制属于哪门课、哪个课次"的唯一可信来源。课后出云时,`SessionCloudPublisher` 以它为准;交接文件里的 `lessonId` 只在 `meta.json` 缺失时采用,与 `meta.json` 不一致时记告警,等于录制 id 时直接丢弃。
3. 开录与下课时,边缘端异步向云端登记录制(状态 `CREATED` 与 `RECORDED`,带课程、课次、日期与开始时间)。断网只记日志,课后出云时会再报一次,云端按状态只进不退合并。开录即登记之后,教师端"课堂实况"在上课期间就能看到这段录制;改造前录制要到课后出云才进库。
4. 拉起直播推理时传入三种作用域(见 3.3)。同一节课中途重开一段录制,推理参数不变,进程不会重启;日期或课程变化时才重启。
5. 直播事件中的身份绑定按课程查,算法回显的 `session_id` 只用于核对事件是否属于当前课次。回显 `occ_` 键而与当前课次不符(多为上节课的推理进程没有停掉),或旧命令行回显的课程 id 与当前课程不符时,事件只上大屏,不归属身份、不落库,并对每个外来会话记一次告警。
6. 课程重新注册成功后,边缘端清除该课程按 `stu_XX` 保存的绑定,提示教师重新绑定学号;按 `global_id` 保存的跨课次绑定不受影响。

### 6.2 云端采集接口

`PUT /api/ingest/sessions/{sessionId}` 的请求体新增可选字段 `occurrenceId` 与 `occurrenceDate`。首次上报时,云端依次检查:

1. 课程 id 与路径里的录制 id 相同,拒绝。
2. 课次 id 与录制 id 相同,拒绝。
3. 课程不存在;若该 id 恰好是一段录制的 id,错误信息明确指出"是一段录制的 id,不是课程 id"。
4. 按课程 id 与日期重新推导课次 id,与上报值不一致则拒绝,错误信息提示检查是否把录制 id 或课程 id 当作课次 id 上报。日期优先取上报的 `occurrenceDate`,其次按 `recordedAt` 换算到学校时区。
5. 有课程而未上报课次的(旧版边缘端),由云端按同样规则推导。

校验通过后,录制挂到对应课次。当天没有排课的,补建一个临时课次(`AD_HOC`)。录制状态推动课次状态:开始录制即进行中,同一课次下所有录制都结束才算已结束;已取消的课次收到录制,说明这节课实际上了,按实际发生恢复。第一段录制开始时,未开课的课程自动进入进行中。

后续上报以首次上报的课程归属为准,带了别的课程 id 只记告警不采纳。改造前创建的录制没有课次,在之后任意一次上报时尽力补挂,补挂失败不影响状态推进。

## 7. 接口变化

### 7.1 教师端(新增)

| 方法与路径 | 说明 |
| --- | --- |
| `GET /api/teacher/terms` | 可选学期 |
| `GET /api/teacher/lessons/{lessonId}/occurrences` | 全部课次,按日期升序,含已取消 |
| `POST /api/teacher/lessons/{lessonId}/occurrences` | 添加补课,请求体 `date`、`startTime`(可选)、`note` |
| `POST /api/teacher/lessons/{lessonId}/occurrences/{occurrenceId}/cancel` | 取消某次课,请求体 `note` 可选;已有录制或已过去的课次不能取消 |
| `POST /api/teacher/lessons/{lessonId}/occurrences/{occurrenceId}/restore` | 恢复已取消的课次 |

课次接口与课程接口使用同一道归属校验。已结课的课程,课次只读。

### 7.2 教师端(变化)

1. 创建与修改课程的请求体新增 `scheduleType`、`termId`、`weekday`、`startTime`、`startDate`、`endDate`。`scheduleType` 缺省为 `ONCE`,行为与改造前一致。`WEEKLY` 时需要上课星期与开始时间;学期与起止日期至少给一组,只给学期时起止日期取学期起止日,单独给出的起止日期必须落在学期内。周期课的 `scheduledAt` 由系统维护,请求里的值被忽略。
2. 课程响应在末尾追加上述排课字段与 `nextOccurrence`(今天及以后第一个待上或进行中的课次;今天的课已经上完时为下一周的)。
3. 课程列表按时间段筛选时,单次课看 `scheduledAt` 是否落在段内,周期课看起止日期与时间段是否有交集。
4. 课堂实况响应追加 `occurrence`(今天的课次)。周期课的实况只统计今天这个课次下的录制。
5. 单次课仍然只有未开课时可以修改;周期课在结课前都可以修改,包括上课星期和时间,修改只影响今天及以后且没有录制的课次。已开课的课程不能在单次与周期之间切换。

### 7.3 管理员(新增)

| 方法与路径 | 说明 |
| --- | --- |
| `GET/POST /api/admin/terms`,`PUT/DELETE /api/admin/terms/{termId}` | 学期维护。修改起止日期时,起止日期与学期一致的周期课随之调整;仍被课程引用的学期不能删除 |
| `GET /api/admin/holidays?year=` | 某年节假日 |
| `POST /api/admin/holidays/import` | 批量导入。请求体 `items`(`day`、`kind`、`name`、`followsWeekday`)、`source`、`replaceYear`。给出 `replaceYear` 时,该年中本次未提供的日期会被删除,用于整年更正。只有实际变化的日期触发重新同步,返回变化天数与重新同步的课程数 |
| `DELETE /api/admin/holidays/{day}` | 删除某天 |

### 7.4 边缘端

1. 局域网接口 `SessionResponse` 追加 `occurrenceId`、`occurrenceDate`。
2. 直播推理命令行支持占位符 `{lesson}`、`{occurrence}`、`{recording}`、`{calibDir}`;旧占位符 `{session}` 等同 `{lesson}`,只用它时启动会告警。操作台手动启动 `POST /local/cv/start?session={课程id}` 时,课次取今天,与上课自动拉起的参数一致。
3. 批处理命令行新增占位符 `{lessonId}`、`{occurrenceId}`、`{occurrenceKey}`、`{recordingKey}`,从 `meta.json` 读出。

## 8. 一并修复的既有问题

端到端验证时发现,改造前的 `PUT /api/ingest/sessions/{id}` 在真实数据库上首次上报必然失败。原因是 `training_session` 的主键声明为自动生成,代码用反射预先设好边缘端给的 id 再调用 `save`,Spring Data 据此判定为已存在实体而走 merge,Hibernate 7 查不到这一行时直接抛出乐观锁异常。单元测试用的是模拟仓储,所以没有暴露。

现在改为先用原生 SQL 插入骨架行(`TrainingSessionRepository.insertShell`,`ON CONFLICT DO NOTHING`),再加载受管实体补齐其余字段。同一录制的两条首报并发到达时只插入一次,另一方按"已存在"处理。这个问题影响所有录制的入库,与本次需求无关也必须修复;如果线上此前一直没有录制数据进库,原因就在这里。

## 9. 建表脚本与上线步骤

1. 执行 `cloud/src/main/resources/db/schedule.sql`。脚本幂等,可重复执行,分五步:建表与补列、修补基类列、写入 2026 年法定节假日、回填历史数据、自检。
2. 回填需要 `uuid-ossp` 扩展。PostgreSQL 13 起它是可信扩展,对数据库有 CREATE 权限的用户即可创建;没有权限时该步跳过并给出警告,其余各步不受影响。不回填时系统仍可运行:历史录制会在下一次状态上报时自动挂到课次上,单次课在下次修改上课时间或收到新录制时生成课次。
3. 回填会为每门已排期的单次课在其上课日期建一个课次;历史录制落在其他日期的,在那些日期上建临时课次;再给历史录制填上课次 id 并编号。回填前会用已知测试向量核对 `uuid_generate_v5` 与应用的算法一致,不一致即中止。日期按 `Asia/Shanghai` 换算,学校不在东八区时修改脚本中的 `v_zone`。
4. 自检会列出 `lesson_id` 指向不存在课程的录制,并标出其中 `lesson_id` 实际是另一段录制 id 的记录。这些正是本次要解决的 id 串用留下的历史数据,需要人工核对。
5. 部署云端,确认 `hoopshake.schedule.zone` 与各边缘端的 `hoopshake.edge.live.zone` 一致。
6. 更新边缘端配置中的直播推理命令行。增量包里的默认 `application.yaml` 已经改好;现场如果使用自定义的本地配置文件覆盖了 `hoopshake.edge.cv.command`,需要手动改为:

```yaml
command:
  - <python 路径>
  - scripts/run_live_ws.py
  - run
  - --session
  - "{occurrence}"
  - --gallery-session
  - "{lesson}"
  - --calib-dir
  - "{calibDir}"
  - --sync-json
  - "data/outputs/live/{lesson}/sync.json"
```

7. 管理员在后台创建本学期。2026 年节假日已由脚本写入,来源为国务院办公厅《关于 2026 年部分节假日安排的通知》(国办发明电〔2025〕7号),上线前请对照通知原文复核一遍。2027 年的安排通常在 2026 年 11 月前后公布,届时通过 `POST /api/admin/holidays/import` 导入,已展开的课次会自动重新同步。调休上班日是否按某天课表上课由学校决定,学校有安排时由管理员补填 `followsWeekday`。

回滚:新增的列都可为空或有默认值,旧版本代码忽略它们即可运行。新表可以保留。

## 10. 测试与验证

1. 单元测试:课次 id 推导与带前缀键(6 项)、日历展开(9 项,使用 2026 年国庆真实安排)、课次同步规则(16 项,覆盖生成、节假日撤销恢复、调休加课、教师取消不被覆盖、恢复放假课改记补课、规则变化保留已录课次、起始日期后移、录制恢复已取消课次、多段录制的完成判定、外来课次 id 拒绝、按学校时区推算日期、临时课次、结课)、课程服务(新增 7 项)、采集接口(新增 8 项,覆盖各类 id 串用与并发首报;另有 1 项属于长短期记忆)、边缘端(作用域与占位符、事件归属核对、`meta.json` 优先、批处理占位符、重新注册清绑定、开录登记云端与断网不影响录制)。
2. 建表脚本一致性测试 `SchemaDdlConsistencyTest` 已登记 `schedule.sql`:新表须覆盖实体每一列,扩展列须真实存在于映射。
3. 在 PostgreSQL 16 上验证了脚本:模拟旧库的首次执行与重复执行、新表事先被手工建歪、无权创建扩展的角色、由 Hibernate 建出的表(时间戳列无数据库默认值)。回填出的课次 id 与 Python 计算结果逐一核对一致。
4. 在 PostgreSQL 16 上用 Hibernate 建表跑了一次完整流程:建学期、导入节假日、建周期课、节假日撤销后恢复、补课、错误课次 id 被拒且不落库、正确上报后课次与课程进入进行中、中途重开第二段录制、两段都结束后课次完成、`lessonId` 填成录制 id 被拒、进行中修改上课时间、时间段筛选、结课。这个临时测试依赖真实数据库,未放入增量包。
5. 云端全量测试除 `CloudApplicationTests.contextLoads` 外全部通过,该用例在没有数据库的环境里本来就失败;连上本地 PostgreSQL 后它也通过,说明新增的组件能正常装配。
6. 本包叠在"edge 开发需求增量包"之上(基线 `develop` 的 `baae805`)。该包在边缘端新增了录像存储清理、出云结果文件 `published.json` 与算法结构化日志,`LiveActionListener`、`SessionCloudPublisher`、`SessionServiceImpl`、`CvProcessManager`、`EdgeProperties`、`SessionBatchOrchestrator` 与本次改动有交叠,已逐一合并,两边的行为都保留。`SessionResponse` 增加了不含课次字段的兼容构造,供 develop 新增的存储模块等尚未感知课次的调用方使用。

## 11. 已知限制

1. 学生端的报告列表仍按录制展示,尚未按课次分组。如需"第 N 次课"的分组,后端要在学生侧会话列表补充课次 id 与序号,本包未包含。
2. 课后批处理的默认命令 `scripts/run_session.py --session {sessionId} --raw ... --cloud ...` 在当前算法仓库中并不存在(现有入口是 `pipelines/run_session.py --session-id`),也没有交接文件 `cloud/ingest.json` 的写出方。这是改造前就存在的缺口,算法侧需要按 `periodic-lessons-algorithm.md` 的约定补齐。
3. 跨午夜的课按开录当天计,课次不会在午夜切换。
4. 节假日数据依赖人工导入,系统不会自动从网上获取。
