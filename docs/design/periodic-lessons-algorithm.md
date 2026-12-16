# 周期课程与课次:算法侧设计方案

本文针对算法仓库 `basketball_inclass_system`(直播入口 2.2.0),说明课程改为周期性之后算法侧需要怎样区分课程、课次、录制三种作用域,以及如何从根上避免把录制 id 当作课程 id。整体模型与云端规则见 `periodic-lessons-backend.md`。

方案分两个阶段。第一阶段不改算法代码,只改边缘端传给算法的参数,已随后端增量包交付。第二阶段是算法侧的改造,本文给出完整设计,供算法组排期实施。

## 1. 算法仓库现状

以下事实均来自当前代码:

1. `scripts/run_live_ws.py` 提供 `sync`、`calibrate`、`enroll`、`run`、`setup` 五个子命令,共用一个 `--session` 参数。直播产物目录为 `data/outputs/live/<session>/`,其中有 `events.jsonl`、`sync.json`、注册预览 `enroll_preview/` 和 `enrollment.json`。
2. 标定目录默认是 `data/calibration/live_<session>`,可以用 `--calib-dir` 覆盖;同步文件默认是 `data/outputs/live/<session>/sync.json`,可以用 `--sync-json` 覆盖。`run` 找不到同步文件时会以全零偏移写一份默认文件。
3. `run` 的 `--gallery-session` 指定人脸库,缺省时等于 `--session`。人脸库由 `EnrollmentGallery` 管理,存放在 `data/enrollment/<gallery-session>/`。`LiveEngine` 从人脸库的元数据里读出 `stu_XX → global_id` 的对应关系。
4. 直播事件以 `session_id` 字段回显 `--session` 的值。
5. 顺序注册(`sequential_enroll`)每次都从 `stu_00` 开始编号。注册时会把人脸特征登记到全局身份库(`global_registry`,`data/identity/`),得到跨课次稳定的 `stu_global_XX`。代码注释写明:人脸库里的服装与体态特征只代表"当天的穿着",跨课次的对应靠人脸特征。
6. 离线流水线入口是 `pipelines/run_session.py --session-id`。仓库中没有边缘端批处理模板所写的 `scripts/run_session.py --session --raw --cloud`,也没有任何代码写出交接文件 `cloud/ingest.json`。
7. `scripts/link_global_identity.py --session` 按人脸库会话把本地编号关联到全局身份。
8. 仓库中没有"课程"的概念。

## 2. 问题

1. 同一个 `--session` 参数承担了三种含义:边缘端在注册、标定、直播时传课程 id,在批处理时传录制 id。参数名相同、格式都是 UUID,算法侧无从分辨,交接文件里出现过把录制 id 写进 `lessonId` 的情况。
2. 课程改为周期性后,课程 id 一学期不变。若直播仍以课程 id 作为 `--session`,每周的 `events.jsonl` 都会追加进同一个目录,无法区分是哪一周。
3. 人脸库按课程存放,重新注册会从 `stu_00` 重新编号。边缘端按课程保存的 `stu_XX → 学号` 绑定随之失效,而算法侧没有任何信号告知编号已经变化。
4. 人脸库里的服装与体态特征来自注册当天。周期课每周复用同一个人脸库时,这部分特征会逐周失准,身份识别实际只能依赖人脸。

## 3. 作用域约定

| 作用域 | 标识 | 算法侧产物 | 生命周期 |
| --- | --- | --- | --- |
| 课程 | 课程 id,裸 UUID(也接受 `les_` 前缀) | 人脸库、标定、同步偏移、注册结果 | 一学期 |
| 课次 | `occ_<uuid>` | 直播事件 `events.jsonl` | 一天 |
| 录制 | `rec_<uuid>` | 课后批处理产物、交接文件 | 一段采集 |

课次 id 由课程 id 与上课日期推导,算法侧如需自行计算或核对,按以下方法:

```python
import uuid

OCCURRENCE_NS = uuid.UUID("e70974bb-6bd4-419e-9d08-290291bdaf40")

def occurrence_id(lesson_id: str, day: str) -> uuid.UUID:
    """day 为学校所在时区的日期,格式 YYYY-MM-DD"""
    return uuid.uuid5(OCCURRENCE_NS, f"occurrence:{lesson_id.lower()}:{day}")

assert str(occurrence_id("11111111-1111-1111-1111-111111111111", "2026-10-14")) \
    == "f22c1a5d-e1c5-5cc0-ae7c-715bc796fa89"
```

带前缀的键只用于命令行、目录名与事件载荷;与云端交互的 JSON 字段一律使用原生 UUID。

## 4. 第一阶段:只改边缘端参数(已交付)

### 4.1 参数映射

| 子命令 | 边缘端传入 | 产物位置 |
| --- | --- | --- |
| `enroll` | `--session <课程id>` | `data/enrollment/<课程id>/`,`data/outputs/live/<课程id>/enrollment.json`,不变 |
| `calibrate` | `--session <课程id>` | `data/calibration/live_<课程id>/`,不变 |
| `run` | `--session occ_<uuid> --gallery-session <课程id> --calib-dir <课程标定目录> --sync-json data/outputs/live/<课程id>/sync.json` | 事件写入 `data/outputs/live/occ_<uuid>/events.jsonl`,每周一个目录 |

注册与标定的参数不变,已有的人脸库与标定产物无需迁移。只有 `run` 的 `--session` 换成了课次键,同时显式指定人脸库、标定目录与同步文件,保证它们仍然取课程级的那一份。

### 4.2 边缘端的配套处理

1. 事件归属核对。边缘端收到事件后,用回显的 `session_id` 与当前课次比对。不一致的事件只上大屏,不归属身份、不落库,并记一次告警。这能拦住上一节课没有停掉的推理进程推来的事件。
2. 身份绑定按课程查,不再依赖回显的会话名。
3. 注册成功后,边缘端清除该课程按 `stu_XX` 保存的绑定,提示教师重新绑定学号;按 `global_id` 保存的绑定保留。
4. 课后出云时,课程与课次以边缘端开录时写的 `meta.json` 为准,交接文件里的 `lessonId` 只作参考,等于录制 id 时直接丢弃。

### 4.3 第一阶段的已知局限

1. 人脸库仍是课程级,服装与体态特征逐周失准。识别效果明显下降时,建议在当周上课前重新注册,代价是需要重新绑定学号。
2. 算法侧仍只有一个 `--session` 参数,它在 `run` 里是课次,在 `enroll`、`calibrate` 里是课程。参数名与含义不一致的问题由边缘端的配置约束住,算法代码本身并不知道,这一点要靠第二阶段解决。
3. 批处理入口与交接文件仍然缺失,见 5.5。

## 5. 第二阶段:算法改造设计

### 5.1 用显式参数替代 --session

为 `run_live_ws.py` 的各子命令增加三个参数,替代语义含糊的 `--session`:

| 参数 | 格式 | 适用子命令 |
| --- | --- | --- |
| `--lesson` | 课程 id,裸 UUID 或 `les_<uuid>` | 全部 |
| `--occurrence` | `occ_<uuid>` | `run` |
| `--recording` | `rec_<uuid>` | `run`(可选,只写入事件与日志) |

解析时严格校验前缀。期望课次却收到 `rec_` 开头的值,直接退出并给出明确的错误信息,例如"期望课次 id(occ_...),实际收到录制 id 'rec_...'"。这与边缘端、云端使用的校验规则相同(Java 实现见 `contracts` 模块的 `TypedKeys`)。

`--session` 保留一个版本作为兼容别名:在 `enroll`、`calibrate`、`sync` 中等同 `--lesson`,在 `run` 中等同 `--occurrence`,使用时打印弃用警告。`run` 同时给出 `--lesson` 时,`--gallery-session` 缺省取 `--lesson`,不再取 `--session`。

建议把解析与校验写成一个小模块(例如 `src/streaming/scope.py`),提供 `LiveScope(lesson_id, occurrence_key, recording_key)` 与目录推导方法,各子命令只依赖它,不再各自拼路径。

### 5.2 目录布局

```
data/lessons/<课程id>/
    gallery/            人脸库(现 data/enrollment/<课程id>/)
    calibration/        标定(现 data/calibration/live_<课程id>/)
    sync.json           同步偏移(现 data/outputs/live/<课程id>/sync.json)
    enrollment.json     注册结果(现 data/outputs/live/<课程id>/enrollment.json)
    enroll_preview/
data/outputs/live/<occ_键>/
    events.jsonl
    run_meta.json       本次推理的课程、课次、录制、启动时间、算法版本、标定与同步文件路径
```

迁移规则:新代码先查新路径,找不到时回退到旧路径并打印一次提示,不主动搬移旧文件。边缘端的标定状态检查与注册结果读取在第二阶段上线时同步改为新路径(对应配置项 `hoopshake.edge.calibration.output-root`、`dir-prefix` 与 `hoopshake.edge.live.algo-outputs-dir`)。

同步偏移是否应按课次存放,取决于 RTSP 流重启后机位间的延迟是否稳定。现状是按课程存放、跨周复用,与改造前一致。若实测发现每次开流的延迟都不同,改为课次级目录,并在 `run` 启动时以课程级文件作为初值。

### 5.3 事件载荷

`events.jsonl` 与推送给边缘端的事件增加字段,并带上版本号:

```json
{
  "schema_version": 2,
  "session_id": "occ_f22c1a5d-e1c5-5cc0-ae7c-715bc796fa89",
  "lesson_id": "11111111-1111-1111-1111-111111111111",
  "occurrence_id": "occ_f22c1a5d-e1c5-5cc0-ae7c-715bc796fa89",
  "recording_id": "rec_...",
  "student_id": "stu_03",
  "global_id": "stu_global_17",
  "...": "其余字段不变"
}
```

`session_id` 在一个版本内继续等于课次键,供旧版边缘端使用。边缘端在收到 `schema_version >= 2` 的事件后,改用 `occurrence_id` 与 `lesson_id` 核对归属。`global_id` 应尽可能给出:它是唯一跨课次稳定的身份键。

### 5.4 注册:稳定编号与外观刷新

当前每次注册都从 `stu_00` 重新编号,这是边缘端不得不清除绑定的原因。建议改为:

1. 追加注册。增加 `enroll --append`:读取课程人脸库中已有的学生,新识别的人从现有最大编号之后继续编号;与已有学生人脸相似度超过阈值的,更新其特征而不新增编号。迟到的学生补注册时,其他学生的编号与绑定都不受影响。
2. 注册代数。`enrollment.json` 增加 `generation` 字段,每次非追加的全量注册加一。边缘端只在代数变化时清除绑定,追加注册不清除,替代第一阶段"注册成功即清除"的做法。
3. 外观刷新。人脸特征是跨周稳定的,服装与体态特征只在当天有效。建议拆成两层:人脸特征存于课程人脸库并登记到全局身份库;服装与体态特征存于课次目录,`run` 启动后的前几分钟,从人脸已确认的轨迹中在线采集当天的外观特征。这样每周不必重新注册,身份识别也不会因为换了衣服而下降。

### 5.5 批处理入口与交接文件

边缘端下课后执行批处理,命令行模板可用的占位符有:录制 id `{sessionId}`、录制键 `{recordingKey}`、课程 id `{lessonId}`、课次 id `{occurrenceId}`、课次键 `{occurrenceKey}`、录制目录 `{dataDir}`、原始视频目录 `{rawDir}`、交接目录 `{cloudDir}`。建议算法侧提供如下入口,包装现有的 `pipelines/run_session.py`:

```
python scripts/run_session.py \
    --recording {recordingKey} --lesson {lessonId} --occurrence {occurrenceKey} \
    --raw {rawDir} --cloud {cloudDir}
```

流水线内部的 `session_id` 即录制。交接文件 `cloud/ingest.json` 的结构须与边缘端 `SessionHandoff` 一致:

```json
{
  "session": {
    "status": "SCORED",
    "coordinateSystem": {"space": "court_world", "unit": "m"},
    "cameraConfigRef": "...",
    "generatedAt": "2026-10-14T09:30:00Z",
    "motionExportRelPath": "export/motion.jsonl"
  },
  "clips": [
    {"studentNo": "2021001", "clipIndex": 0, "actionType": "free_throw",
     "startMs": 4000.0, "endMs": 6000.0, "releaseMs": 5300.0,
     "phases": [], "shotMade": true,
     "score": {"release_angles": {"right_elbow": 165.0}, "angles_source": "triangulated_3d"},
     "motionRange": {"start": 120, "end": 180}}
  ],
  "galleries": []
}
```

约束:

1. `session.lessonId` 建议省略。课程与课次以边缘端写入的 `meta.json` 为准,交接文件即使写了也只作参考,与 `meta.json` 不一致时会被忽略并告警。
2. 任何字段都不得出现录制 id 充当课程 id 的情况。边缘端会丢弃等于录制 id 的 `lessonId`,云端也会拒绝这类上报。
3. 学生身份给学号 `studentNo` 或云端学生 id `studentId` 之一,不要给 `stu_XX`。`stu_XX` 只在注册它的人脸库内有意义。
4. 批处理需要课程级产物(人脸库、标定)时,按 `--lesson` 定位,不要按录制或课次去找。

### 5.6 全局身份

`link_global_identity.py --session` 改为 `--lesson`,语义不变:把课程人脸库的本地编号关联到全局身份库。全局身份是跨课程的,同一个学生选了两门课,两门课的人脸库会关联到同一个 `stu_global_XX`。

## 6. 兼容矩阵

| 边缘端 | 算法 | 行为 |
| --- | --- | --- |
| 改造前 | 改造前 | 课程 id 作为直播会话,每周事件混在同一目录 |
| 第一阶段 | 改造前 | 已交付的状态:事件按课次分目录,人脸库、标定、同步取课程级,边缘端核对事件归属 |
| 第一阶段 | 第二阶段 | 算法收到 `--session occ_...`,按兼容别名视为课次;`--gallery-session` 视为课程;正常工作并打印弃用警告 |
| 第二阶段 | 第二阶段 | 边缘端改传 `--lesson`、`--occurrence`、`--recording`,按 `schema_version` 核对事件,按 `generation` 处理绑定 |

## 7. 实施步骤与验收

1. 新增作用域解析模块与单元测试,包含 3 节的课次 id 测试向量,以及"期望课次却收到录制键"的拒绝用例。
2. `run_live_ws.py` 各子命令接入新参数,`--session` 改为兼容别名。
3. 目录迁移与回退读取。
4. 事件载荷增加字段与版本号。
5. 追加注册与注册代数。
6. 批处理入口与交接文件写出。
7. 外观在线刷新,可单独排期。

验收:

1. 同一门周期课连续三周开课,`data/outputs/live/` 下出现三个课次目录,人脸库、标定、同步文件各只有一份。
2. 用录制键调用 `run --occurrence` 时进程拒绝启动,错误信息写明期望与实际的类型。
3. 迟到学生追加注册后,其他学生的编号不变,边缘端无需重新绑定。
4. 批处理产出的交接文件中没有 `lessonId`,学生身份全部为学号或云端学生 id,边缘端出云后云端能把录制挂到正确的课次。
