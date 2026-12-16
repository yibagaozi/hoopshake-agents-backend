# 运维助手与场边遥测:现状核查与补全

本文记录对运维模块的核查结果、本次补全的内容、提供给前端的接口,以及运维助手可用的工具。

## 1. 核查结论

| 项目 | 核查前的状态 | 问题 |
| --- | --- | --- |
| 运维助手取遥测 | 助手有 8 个工具:总览、业务量、Agent 表现、系统健康、设备列表、单设备、错误码、运行配置 | 没有任何工具能读遥测表。日志、指标、进程运行记录都已入库,但助手看不到,场边排障只能依据设备心跳 |
| 设备列表与在线判断 | 云端有心跳接口和设备表 | 场边程序从未发送心跳。设备表一直为空,设备列表、首屏的设备汇总、助手的设备排障都没有数据 |
| 遥测上报 | 整批校验 | 任一条目缺字段或超长(例如 Java 异常信息超过 4096 字符),整批返回 400。场边把 400 当作网络失败,整批放回队列反复重发,此后遥测全部卡住 |
| 同批重复 | 未处理 | 同一批里出现相同的事件 id 时撞唯一约束,整批回滚,同样会被反复重发 |
| 遥测摘要 | 有 | 运行中的进程只统计窗口内启动的,几天前启动、一直在跑的 CV 进程不计入;失败只统计 FAILED,不含 TIMEOUT、START_FAILED、INTERRUPTED;窗口没有上限 |
| 前端接口 | 日志、指标、进程运行的分页列表与摘要 | 指标只有逐行分页,画不了趋势,也拿不到各指标的当前值;没有错误归并;没有单条日志全文与单次运行详情;首屏总览不含遥测 |
| 进程运行记录 | 有 | 人脸采集与球场标定复用批处理的运行器,三类任务都记成 batch,进程名都是 python.exe,运维无法区分 |
| 时间参数 | 未声明格式 | 查询接口的 from、to 未指定 ISO 格式,依赖默认转换 |

## 2. 本次补全

### 2.1 遥测入库

1. 条目逐条检查。缺少无法补齐的字段(事件 id、发生时间、指标名、有限的指标值、运行 id、开始时间)的条目跳过,其余入库。超长文本截断到列宽。级别规范化:WARNING 记为 WARN,CRITICAL、FATAL 记为 ERROR。批次本身缺 edgeId 或 reportedAt 仍返回 400。
2. 回执新增 rejectedItems 与 rejectReasons(前 5 条原因),原有字段含义不变。
3. 同一批里重复的事件 id 只入库一次;同一次运行的开始与结束在同一批时保留后一条。
4. 收到遥测即刷新该设备的最后在线时间,设备不存在时按 edgeId 登记。这一步在独立事务里执行,失败不影响遥测入库。只更新在线时间,不改心跳写入的名称、状态与指标。

### 2.2 场边心跳

场边新增定时心跳,默认每 30 秒一次,设备 id 取 hoopshake.edge.edge-id,与遥测一致。心跳内容:

| 字段 | 内容 |
| --- | --- |
| reportedStatus | 录制状态:IDLE、READY、RECORDING、PAUSED、ENDED |
| name、courtId、appVersion | 来自配置;版本留空时取 jar 包清单里的版本 |
| metrics | 当前录制与课程、各机位在线与黑屏情况、MediaMTX 状态、磁盘剩余与可录分钟数、CV 进程状态与重启次数、算法推流连接、CPU、JVM 内存、运行时长、遥测队列积压与丢弃数 |
| lastError | 录制中机位离线、磁盘剩余低于 5%、CV 进程已停止重启时写入;正常时为空,云端据此清除上一次的错误 |

心跳失败只在第一次记 WARN,恢复时记一次 INFO。

### 2.3 进程运行记录

一次性进程按命令行子命令区分类型:enroll 记为 enroll,calibrate 记为 calibration,其余为 batch。进程名取脚本文件名,例如 run_live_ws.py。

### 2.4 摘要口径

1. runningRuns:当前处于 STARTING 或 RUNNING 的运行数,不受时间窗口限制。
2. failedRuns:窗口内以 FAILED、TIMEOUT、START_FAILED、INTERRUPTED 结束的运行数。
3. 窗口最长 720 小时。
4. 新增 activeRuns、topErrors、byEdge、lastTelemetryAt,见第 3 节。

设备离线后,它最后上报为 RUNNING 的运行记录不会再更新,真实状态未知。前端展示运行中的进程时应结合设备在线状态。

## 3. 前端接口

均需 ADMIN 角色。时间参数为带时区偏移的 ISO-8601 格式,例如 2026-12-02T08:00:00+08:00;放在查询串里时加号要编码为 %2B。

### 3.1 首屏与设备

| 接口 | 说明 |
| --- | --- |
| GET /api/ops/overview | 原有字段之外新增 telemetry:近 24 小时有上报的设备数、错误与告警条数、失败运行数、当前运行数、最近上报时间。查询失败时为 null,其余部分照常返回 |
| GET /api/ops/edge/devices?health= | 设备列表。现在心跳与遥测都会刷新在线时间 |
| GET /api/ops/edge/devices/{deviceId} | 单设备。metrics 为最近一次心跳的内容,见 2.2 |

### 3.2 遥测

| 接口 | 参数 | 用途 |
| --- | --- | --- |
| GET /api/ops/edge/telemetry/brief | windowHours,默认 24 | 首屏遥测卡片 |
| GET /api/ops/edge/telemetry/summary | edgeId、windowHours | 遥测页概览:计数、按设备统计、高频错误、运行中与最近的进程 |
| GET /api/ops/edge/telemetry/errors/top | edgeId、level(ERROR 或 WARN)、windowHours、limit(默认 20,最大 100) | 错误归并列表 |
| GET /api/ops/edge/telemetry/logs | 原有 | 日志分页检索 |
| GET /api/ops/edge/telemetry/logs/{id} | | 单条日志全文,含完整堆栈 |
| GET /api/ops/edge/telemetry/runs | status 现在可以写多个,逗号分隔,例如 FAILED,TIMEOUT | 进程运行分页列表 |
| GET /api/ops/edge/telemetry/runs/{runId} | recentLogs,默认 20 | 单次运行详情 |
| GET /api/ops/edge/telemetry/metrics | 原有 | 指标逐行分页 |
| GET /api/ops/edge/telemetry/metrics/latest | edgeId、windowMinutes(默认 60) | 各指标的最新值,用于设备详情页的状态卡片 |
| GET /api/ops/edge/telemetry/metrics/series | edgeId、metricName(必填)、dimKey、dimValue、from、to、bucketSeconds | 趋势图数据 |

响应结构:

1. summary 中的 byEdge,每项为 edgeId、totalLogs、errorLogs、warnLogs、lastLogAt、totalMetrics、lastMetricAt、totalRuns、failedRuns,按最近活动时间倒序。
2. 错误归并每组为 edgeId、processType、errorClass、signature、count、firstAt、lastAt、sampleLogId、sampleMessage。归并键是设备、进程类型、异常类,以及错误内容的前 160 个字符,其中数字替换为 N,因此"frame 101 decode failed"与"frame 102 decode failed"归为一组。点击某组时用 sampleLogId 取全文,或用 signature 中的关键词检索日志。
3. metrics/latest 每项为 edgeId、metricName、dims、value、unit、occurredAt。dims 不同的同名指标分别列出,例如 cv.ws.event.count 按事件类型各有一项。
4. metrics/series 返回 metricName、unit、from、to、bucketSeconds,以及按设备分组的 series,每个点为 t(桶的起始时间)、avg、min、max、last、count。不传 bucketSeconds 时按跨度的约 1/120 取 10 秒到 1 天之间的常用值;跨度最长 31 天;每条序列最多 1500 个点,超出时自动放大桶宽。桶按学校时区的整点与零点对齐。名字以 .total 或 .count 结尾的是累计值,画图时取 last。
5. runs/{runId} 返回 run、errorLogs、warnLogs、totalLogs、recentLogs。

### 3.3 常用指标

| 指标 | 含义 |
| --- | --- |
| disk.free.ratio | 数据盘剩余百分比 |
| process.cpu.ratio | 场边程序 CPU 占用百分比 |
| jvm.heap.used.bytes、jvm.heap.max.bytes | JVM 内存 |
| cv.process.running | CV 进程是否在运行,1 或 0 |
| cv.process.restart.count | CV 进程重启次数,累计 |
| cv.ws.connected | 算法推流连接是否建立 |
| cv.ws.last.event.age.ms | 距最近一条算法事件的毫秒数 |
| cv.ws.event.count | 各类算法事件条数,累计,按 dims.type 区分 |
| telemetry.queue.pending、telemetry.queue.dropped | 场边遥测队列积压与丢弃数 |

## 4. 运维助手

新增 5 个只读工具,系统提示词补充了取数规则、排障步骤与遥测解读的注意事项。

| 工具 | 用途 |
| --- | --- |
| get_edge_telemetry_summary | 场边排障入口:各设备的错误数、高频错误、运行中与最近的进程。窗口内无遥测时给出可能原因 |
| search_edge_logs | 按设备、级别、进程类型、关键词、录制 id、运行 id 检索日志,最多 30 条;可附带前 5 条的截断堆栈 |
| get_edge_metrics | 不给指标名时返回各指标最新值;给指标名时返回窗口内的最小、最大、平均、最新值与最多 24 个点的走势 |
| get_edge_process_runs | 按状态(ACTIVE、FAILED 等)或进程类型列出运行记录;给 runId 时返回该次运行详情与最近 10 条日志 |
| get_token_usage | 模型用量总览:总量、来源拆分、高用量账号 |

工具框架不会截断结果,而单条日志的堆栈最长 16000 字符。遥测工具只返回诊断需要的字段:日志内容截断到 400 字符,异常信息 300 字符,堆栈 1500 字符,命令行 300 字符,截断处注明原长度。

get_system_overview 的结果现在包含遥测简报,get_edge_device 的在线时间也会随遥测刷新。

## 5. 配置

场边 hoopshake.edge.heartbeat,未写入 application.yaml 时使用以下默认值:

| 配置项 | 默认 | 含义 |
| --- | --- | --- |
| enabled | true | 心跳开关 |
| interval | 30s | 心跳间隔,应明显小于云端 hoopshake.ops.edge.online-within(默认 90 秒) |
| initial-delay | 5s | 启动后首次心跳的延迟 |
| name | 空 | 运维台显示名 |
| court-id | 空 | 场地标识 |
| app-version | 空 | 留空时取 jar 包清单里的版本 |

云端 hoopshake.ops.zone 决定趋势图按哪个时区对齐,默认取 HOOPSHAKE_SCHEDULE_ZONE,未设置时为 Asia/Shanghai。

## 6. 数据库与兼容性

1. 没有新增表,也没有修改表结构。新查询都先按时间范围过滤,走已有的(设备, 时间)、(指标名, 时间)、(级别, 时间)索引。
2. 原有接口的参数与返回字段不变,只新增字段。遥测回执、首屏总览、遥测摘要都保留了原有构造方式。
3. 云端与场边可以分别升级。只升级云端时,设备会随遥测出现在列表里,但没有心跳内容;只升级场边时,心跳照常写入。

## 7. 回退

| 目的 | 做法 |
| --- | --- |
| 停用场边心跳 | hoopshake.edge.heartbeat.enabled=false |
| 其余改动 | 均为新增接口、新增工具或行为修正,没有开关;回退需撤销补丁 |

## 8. 尚未覆盖

1. 遥测保留期清理不在本次范围,见增量包 D 中的 EdgeTelemetryRetentionJob。没有打 D 时,三张遥测表只写不删。
2. 场边课后批处理与待发队列的状态只能通过遥测指标与日志间接看到,云端没有专门的接口。
3. 告警通知(例如设备离线、磁盘不足时主动推送)没有实现,目前只能在运维台或询问助手时发现。
