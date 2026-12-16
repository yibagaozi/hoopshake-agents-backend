# Agent 对话记忆:实现与上线

设计思路见 `memory.md`。本文列出代码位置、配置项、建表脚本、测试与上线步骤。

## 1. 代码位置

### 1.1 短期记忆

| 文件 | 说明 |
| --- | --- |
| `harness/memory/ConversationMemoryService` | 提问前组装上下文:读摘要与游标之后的消息,达到阈值时提交压缩;`Context.applyTo` 把摘要并入系统提示词 |
| `harness/memory/MemoryCompactionWorker` | 压缩:取游标之后、窗口之外的消息与旧摘要,调用 FAST 档生成新摘要,推进游标,按 `MEMORY_SUMMARY` 记账 |
| `domain/entity/ConversationSummary`、`repository/ConversationSummaryRepository` | 摘要表,每会话一行 |
| `domain/enums/ChatSurface` | 链路类型 STUDENT、TEACHER、OPS,只用于审计 |
| `config/AsyncConfig` | 新增 `memoryCompactionExecutor`:核心 1、最大 2、队列 100,满了丢弃 |
| `repository/ChatMessageRepository` | 新增按时间游标取消息、按会话取全部消息两个查询 |

接入点:`ChatServiceImpl`、`TeacherChatServiceImpl`、`OpsChatServiceImpl` 原有的 `loadHistory` 方法删除,改为调用 `ConversationMemoryService.load`,系统提示词经 `Context.applyTo` 附上摘要。三处改动形式相同,其余流程(限流、配额、舱壁、SSE、记账)不变。

### 1.2 长期记忆

| 文件 | 说明 |
| --- | --- |
| `harness/memory/StudentMemoryService` | 写入(同检查点弱点去重)、撤销、按衰减召回、生成提示词片段、弱点归纳与推翻 |
| `harness/memory/MemoryDecay` | 召回打分,纯函数 |
| `harness/memory/MemoryDtos` | 召回结果、工具出参、写入入参 |
| `domain/entity/StudentMemory`、`repository/StudentMemoryRepository` | 学情记忆表 |
| `domain/enums/MemoryKind`、`MemorySource`、`MemoryStatus` | 类别及其半衰期、来源及其权重、状态 |
| `harness/tool/impl/GetStudentMemoryTool` | 学生工具 `get_my_learning_profile`,身份只取 `ctx.studentId()` |
| `harness/tool/impl/GetStudentMemoryForTeacherTool` | 教师工具 `get_student_learning_profile`,参数 `studentId` 由 `TeacherScopeGuardHook` 校验归属 |
| `repository/InstantFeedbackRepository` | 新增按(学生, 检查点)取最近反馈、统计窗口内问题反馈条数与录制数三个查询 |

接入点:

1. `ChatServiceImpl` 在系统提示词末尾附上 `StudentMemoryService.promptBlock(studentId)`;召回出错时本轮不注入,对话照常进行。
2. `IngestServiceImpl.ingestFeedback` 按(学生, 检查点)去重收集本批的正反馈与问题反馈,在事务提交后分别调用 `supersedeIfResolved` 与 `noteRecurringIssue`。这两个方法声明为 `REQUIRES_NEW`:提交后回调阶段原事务已经结束,若沿用默认传播行为,写入不会提交。

### 1.3 配额口径

| 文件 | 改动 |
| --- | --- |
| `harness/usage/UsageSource` | 新增 `MEMORY_SUMMARY` 与 `countsTowardQuota` |
| `repository/TokenUsageRecordRepository` | `sumTotalSince`(配额判定)与 `sumDetailSince`(本人用量)排除 `MEMORY_SUMMARY`;全局与按来源的统计不排除 |

## 2. 配置

`hoopshake.agent.memory`,默认值如下:

| 配置项 | 默认 | 含义 |
| --- | --- | --- |
| `enabled` | true | 总开关;关闭后退回最近 10 条消息,不压缩、不注入学情记忆。环境变量 `AGENT_MEMORY_ENABLED` |
| `window-messages` | 10 | 压缩后保留原文的最近消息条数 |
| `compact-threshold` | 8 | 游标之后的消息超出窗口这么多条时触发压缩 |
| `summary-max-chars` | 1200 | 摘要长度上限 |
| `compaction-input-max-chars` | 12000 | 单次压缩送入模型的原文上限 |
| `long-term.enabled` | true | 学情记忆开关。环境变量 `AGENT_LONG_TERM_MEMORY_ENABLED` |
| `long-term.recall-limit` | 5 | 注入提示词的最多条数 |
| `long-term.min-score` | 0.1 | 召回得分下限 |
| `long-term.weakness-window-days` | 30 | 归纳弱点的回看天数 |
| `long-term.weakness-min-feedback` | 3 | 归纳弱点所需的最少问题反馈条数 |
| `long-term.weakness-min-sessions` | 2 | 问题反馈至少分布的录制数 |
| `long-term.resolve-samples` | 5 | 判定纠正时查看的最近反馈条数 |
| `long-term.resolve-positive-ratio` | 0.8 | 判定纠正所需的达标比例 |

## 3. 建表脚本

本仓库没有迁移框架,表由脚本手工创建。本次与记忆相关的脚本:

1. `cloud/src/main/resources/db/memory.sql`:新建 `student_memory` 与 `conversation_summary`,不改动既有表。
2. `cloud/src/main/resources/db/token_usage_record.sql`:用量流水表。develop 已有对应实体但没有建表脚本,一并补上;表已存在时只补缺失的列与索引。

脚本都是幂等的,可以重复执行。表若已被手工建过且缺列,脚本会补齐业务列;缺基类的 `id`、`created_at`、`updated_at` 或主键时,由末尾的修复块补上。这与 `edge_ops_tables.sql` 是同一套写法,那次 `column epr1_0.id does not exist` 的线上故障正是手工建表漏了基类列。

`SchemaDdlConsistencyTest` 把每个脚本与对应实体的 Hibernate 映射绑在一起:负责建表的脚本必须覆盖实体的每一列,只补列的脚本提到的列必须真实存在于映射中。今后给实体加字段却忘了改脚本,这个测试会失败。

## 4. 测试

| 测试 | 项数 | 覆盖 |
| --- | --- | --- |
| `MemoryDecayTest` | 7 | 半衰期、来源权重、重新确认重置衰减、时间倒挂、缺省值与越界 |
| `ConversationMemoryServiceTest` | 15 | 窗口、阈值触发、两次压缩的游标推进与摘要合并、空壳消息、记账口径、模型失败与返回空、模型关闭、长积压截断、记忆关闭时的退回、队列满后释放占位、输入截断、摘要截断 |
| `StudentMemoryServiceTest` | 11 | 写入与去重、内容校验、衰减召回与阈值、条数与开关、提示词片段、跨录制归纳与重复确认、单次课或条数不足不归纳、纠正后取代并留证据、样本不足或最近一次未达标或比例不足不取代、撤销幂等 |
| `IngestServiceImplTest` | 新增 1 | 同批同一(学生, 检查点)每类只判定一次,记忆服务异常不影响采集结果 |
| `SchemaDdlConsistencyTest` | 2 | 五个脚本与实体映射一致 |

另在本地 PostgreSQL 16 上用 Hibernate 建表跑过一次完整流程:经采集接口写入两次录制的问题反馈后生成弱点记忆,再写入五条达标反馈后该记忆被取代;`MEMORY_SUMMARY` 用量不进入配额合计;摘要表与新增消息查询在真实数据库上工作正常。该测试依赖真实数据库,未放入增量包。

## 5. 上线与回退

1. 执行 `memory.sql`;如果 `token_usage_record` 是手工建的,也执行一次 `token_usage_record.sql` 做校验与补齐。
2. 部署云端。默认开启,无需改配置。
3. 观察日志中的"会话摘要已更新""归纳学情弱点""学情弱点已纠正",以及运维看板上 `MEMORY_SUMMARY` 来源的用量。
4. 回退:把 `AGENT_MEMORY_ENABLED` 设为 false 即退回改造前的行为;只想停用学情记忆时设 `AGENT_LONG_TERM_MEMORY_ENABLED` 为 false。两张新表保留不影响任何功能。
