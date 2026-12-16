# 课后视频批处理:边缘端与算法的约定

本文说明下课之后边缘端如何调用算法处理录像、算法需要读什么、写什么,以及结果如何进入云端。边缘端一侧已经实现;算法一侧适配边缘端录像布局并产出交接文件的入口尚未提供,因此批处理默认关闭。

## 1. 流程

1. 下课(`POST /local/session/stop`)后,边缘端把这段录制排入批处理队列。队列只有一个工作线程,多段录制依次处理。
2. 运行前,边缘端在录制目录下写出输入清单 `batch/input.json`,然后按配置的命令行启动算法进程,把清单路径传给它。
3. 算法读清单,处理录像,把结果写成交接文件 `cloud/ingest.json`,以退出码 0 结束。
4. 边缘端确认退出码为 0 且交接文件存在后出云:上传逐帧数据,登记录制,写入动作片段,登记人脸库。结果记在 `cloud/published.json`。
5. 出云没有全部成功时,边缘端定时重试,直到成功或超过次数与时间上限。

批处理与出云是两个独立步骤。批处理成功一次之后,出云可以反复重试,不需要重新跑算法。

## 2. 输入清单

路径:`{录制目录}/batch/input.json`。每次运行前重新生成。命令行里用 `{manifest}` 占位符引用它。

| 字段 | 含义 |
| --- | --- |
| `schema` | 清单版本,当前为 1。算法遇到不认识的版本应以非零退出码结束 |
| `recordingId` | 录制 id,即云端 `training_session.id` |
| `lessonId` | 课程 id |
| `occurrenceId`、`occurrenceDate` | 课次 id 与课次日期。未启用周期课程时为空 |
| `keys.lesson`、`keys.occurrence`、`keys.recording` | 带前缀的归属键,形如 `les_…`、`occ_…`、`rec_…`,供算法给产物命名 |
| `startedAt`、`endedAt` | 录制的起止时间 |
| `sessionDir` | 录制目录的绝对路径 |
| `cameras[].camId` | 机位 id |
| `cameras[].segments[]` | 该机位的录像分段,按开始时间排序。每段有 `file`(绝对路径)、`fileName`、`startedAt`、`endedAt`、`exists`、`bytes` |
| `live.gallerySession` | 课程级人脸库的会话名,等于课程 id |
| `live.outputsDir`、`live.lessonDir`、`live.syncJson`、`live.occurrenceDir` | 直播产物目录、课程目录、多机位同步文件、课次目录 |
| `live.calibDir` | 该课程的球场标定目录 |
| `output.cloudDir`、`output.handoff` | 交接文件所在目录与交接文件的绝对路径 |

说明:

1. 一个机位可能有多个分段。录制中途暂停、采集进程重启都会产生新的分段,算法需要按顺序处理全部分段,不能假设每个机位只有一个文件。
2. `exists` 为 false 表示 meta.json 里登记了这个分段,但文件已经不在(通常是被存储清理删除)。缺分段时如何处理由算法决定,无法处理时以非零退出码结束。
3. 清单只列出录制目录下一层的 `.mkv` 与 `.mp4` 文件。
4. 命令行里原有的占位符 `{sessionId}`、`{dataDir}`、`{rawDir}`、`{cloudDir}`、`{lessonId}`、`{occurrenceId}`、`{occurrenceKey}`、`{recordingKey}` 仍然可用,但新入口只需要 `{manifest}`。

## 3. 交接文件

路径:清单里的 `output.handoff`,默认 `{录制目录}/cloud/ingest.json`。结构对应边缘端的 `SessionHandoff`,包含三部分。

`session`,对应云端录制登记:

| 字段 | 含义 |
| --- | --- |
| `lessonId` | 课程 id,取自清单 |
| `status` | 云端录制状态名,处理完成填 `SCORED` |
| `coordinateSystem` | 坐标系说明,原样存入云端 |
| `cameraConfigRef` | 相机配置的引用,可空 |
| `generatedAt` | 结果生成时间,ISO-8601 字符串 |
| `motionExportRelPath` | 逐帧数据文件相对录制目录的路径,例如 `export/motion.jsonl`。边缘端上传后把对象存储地址回填到录制与各片段上 |

`clips[]`,每个动作片段一项:

| 字段 | 含义 |
| --- | --- |
| `studentNo` 或 `studentId` | 片段属于谁。给学号时由云端解析,二者至少给一个 |
| `clipIndex` | 该学生在本次录制内的片段序号,从 0 开始。同一录制、同一学生内不能重复 |
| `actionType` | 动作类型 |
| `startMs`、`endMs`、`releaseMs` | 片段起止与出手时刻,相对录制开始的毫秒数 |
| `anchorCamera`、`zoneId` | 主机位与所在区域,可空 |
| `phases` | 动作阶段列表 |
| `shotMade` | 是否命中,可空 |
| `score` | 评分数据。需包含 `release_angles`(关节名到角度)与 `angles_source`,云端据此生成录制汇总 |
| `motionRange` | 该片段在逐帧数据文件中的范围 |

`galleries[]`,人脸与体态特征库,没有时给空数组。每项包含 `studentId`、`version`、`storageRelPath`(特征文件相对录制目录的路径)以及模型与维度信息。没有给出特征文件的条目按失败计,见第 6 节。

写文件的要求:先写到临时文件,写完再改名为 `ingest.json`。边缘端在进程退出后才读这个文件,但失败的运行如果留下了交接文件,该文件不会被采用。

## 4. 成功与失败的判定

| 情况 | 批处理状态 | 后续 |
| --- | --- | --- |
| 退出码 0 且交接文件存在 | SUCCEEDED | 出云 |
| 退出码 0 但没有交接文件 | FAILED | 不出云 |
| 退出码非 0 | FAILED | 不出云。本次留下的交接文件改名为 `ingest.json.failed` 留作排查 |
| 超时(默认 30 分钟)或进程无法启动 | FAILED | 不出云 |
| 排队或运行期间边缘端程序重启 | INTERRUPTED | 需要重新触发 |

对已有交接文件的录制重跑时,边缘端先把上一次的交接文件挪开。重跑成功则采用新文件;重跑失败则把上一次的文件放回原位,之前的结果仍然可以出云。

每段录制的状态记在 `{录制目录}/batch.json`:状态、触发方式(下课自动、手动、批量补跑)、已尝试次数、排队与起止时间、退出码、失败原因。

## 5. 接口

均为边缘端本地接口。

| 接口 | 作用 |
| --- | --- |
| `GET /local/batch?limit=` | 总览:开关、是否有任务在运行、待处理数量、各录制的状态,最近下课的在前 |
| `GET /local/session/{id}/batch` | 一段录制的批处理与出云状态 |
| `POST /local/session/{id}/process?force=` | 手动对一段录制跑批处理,可用于重跑 |
| `POST /local/batch/process-pending?limit=&force=` | 批量补跑:已下课、录像还在、还没有交接文件的录制,按下课时间从早到晚排队 |
| `POST /local/session/{id}/publish` | 不跑算法,把已有的交接文件重新出云 |

限制:

1. 上课录制期间,手动触发与批量补跑会被拒绝,原因是批处理与直播推理共用 GPU。带 `force=true` 可以强制运行。下课自动触发不受此限制。
2. 批量补跑跳过已经失败达到 `max-attempts`(默认 3)次的录制,这些录制需要单独手动触发。
3. 录像文件被清理之后无法再跑批处理,状态里的 `rawAvailable` 为 false。

## 6. 出云

出云依次执行四步,每一步的结果都记在 `cloud/published.json`:

1. 上传逐帧数据文件到对象存储。
2. 登记录制(`PUT /api/ingest/sessions/{id}`),写入状态、坐标系与逐帧数据地址。
3. 写入动作片段(`POST /api/ingest/action-clips`)。
4. 上传并登记人脸库(`POST /api/ingest/gallery/register`)。

`published.json` 的 `ok` 只有在各步全部成功时为 true,`attempts` 记录已尝试的次数。

批处理片段与直播片段的关系:上课期间,直播推理识别到的动作已经作为片段写入云端,序号同样从 0 开始。课后批处理的结果更完整,出云时请求里带 `replaceExisting=true`,云端先删除该录制已有的片段与汇总,再写入批处理的片段并重新生成汇总。如果批处理的片段全部无法归属到学生,云端不删除任何数据。这一行为由 `hoopshake.edge.publish.replace-live-clips` 控制,默认开启。

自动重试:有交接文件但 `ok` 不为 true 的录制,每隔 `retry-interval`(默认 5 分钟)重新出云一次,最多 `retry-max-attempts`(默认 12)次,下课超过 `retry-max-age`(默认 7 天)后不再重试。云端各接口是幂等的,重复出云不会产生重复数据。

存储清理与出云的关系:`EDGE_STORAGE_REQUIRE_PUBLISHED=true` 时,只有 `published.json` 的 `ok` 为 true 的录制才会被按天数清理。批处理关闭期间没有任何录制会出云,此时应保持该项为 false。

## 7. 配置

`hoopshake.edge.batch`:

| 配置项 | 默认 | 含义 |
| --- | --- | --- |
| `enabled` | false | 批处理开关,环境变量 `EDGE_BATCH_ENABLED` |
| `auto-on-stop` | true | 下课后自动排队 |
| `command` | 见下 | 算法入口的命令行 |
| `work-dir` | 算法仓库目录 | 进程的工作目录 |
| `timeout` | 30m | 单次运行的时间上限 |
| `max-attempts` | 3 | 批量补跑时,失败达到这个次数的录制不再自动重跑 |
| `block-while-recording` | true | 上课录制期间拒绝手动触发与批量补跑 |

`hoopshake.edge.publish` 新增 `replace-live-clips`、`retry-interval`、`retry-max-attempts`、`retry-max-age`,含义见第 6 节。把 `retry-interval` 设为 0 可以停用自动重试。

默认命令行为 `python.exe scripts/run_edge_session.py --manifest "{manifest}"`。这个脚本目前不在算法仓库里。

## 8. 算法一侧尚需提供的内容

算法仓库现有的离线入口是 `pipelines/run_session.py --session-id`,它从 `data/sessions/{id}/raw/{机位}.mp4` 读取录像,每个机位一个文件,并且不写交接文件。与边缘端的约定相比有三处差别,需要一个适配入口来弥补:

1. 读输入清单,按清单里的分段列表取录像,支持一个机位多个分段,支持 `.mkv`。
2. 复用上课时的课程级人脸库与标定(清单的 `live` 部分),把课内的匿名身份对应到学号。
3. 按第 3 节的结构写出 `cloud/ingest.json` 与逐帧数据文件,并遵守第 4 节的退出码约定。

入口提供之后,把 `EDGE_BATCH_ENABLED` 设为 true 即可启用,边缘端不需要再改代码。入口的路径或参数与默认命令行不同时,只需修改 `hoopshake.edge.batch.command`。

## 9. 在算法入口就绪之前联调

`docs/design/examples/mock_edge_batch.py` 是一个替身入口。它读清单、检查录像分段是否存在,然后写出结构正确的交接文件与一个占位的逐帧数据文件,不做任何推理。用它可以验证边缘端的批处理、状态记录、出云与重试。

配置示例:

```yaml
hoopshake:
  edge:
    batch:
      enabled: true
      command: [python, docs/design/examples/mock_edge_batch.py, --manifest, "{manifest}"]
      work-dir: /path/to/hoopshake-agents-backend
```

可选参数:`--student-no` 指定片段归属的学号(云端不存在该学号时片段会被拒绝),`--clips` 指定生成的片段数,`--fail` 模拟算法失败。

替身入口生成的片段是固定的假数据。启用它并连接真实云端时,会用假数据替换该录制在直播期间写入的片段,只应在测试环境使用。
