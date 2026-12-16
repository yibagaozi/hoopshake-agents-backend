# 出手关键帧

本文说明直播课上“蓄力”和“出手”两张关键帧从算法到大屏的链路:算法给什么、场边如何转存与标注、大屏收到什么、图片怎么取,以及配置与已知限制。

## 1. 链路

1. 算法在一个动作结束(finalize)时,把该动作的两张关键帧写成图片,并在同一条 `action_finalized` 事件里附上 `keyframes` 列表。
2. 场边的 `ActionKeyframesListener` 与负责提示和落库的 `LiveActionListener` 并列订阅这个事件,互不影响。它把图片转存到场边自己的目录,按检查点配置给每张图生成标注,然后向大屏和操作台推送一条 `actionKeyframes` 事件。
3. 前端按事件里的地址从场边取图,把标注画在图上。

关键帧只用于展示,不产生提示,也不写入云端。提示仍由规则引擎按相位代表帧判断。两边取的帧不同,数值可能相差几度,以提示为准。

## 2. 算法需要提供的内容

在 `action_finalized` 事件中增加:

| 字段 | 说明 |
| --- | --- |
| `action_id` | 动作 id,可选。没有时场边用“当堂编号-出手时刻”生成 |
| `keyframes[].kind` | `load` 或 `release`;传球与突破为 `load` 或 `action` |
| `keyframes[].label` | 大屏上的标题,如“蓄力”“出手”,可选 |
| `keyframes[].path` | 图片路径,相对算法直播输出目录;与 `image_b64` 二选一 |
| `keyframes[].image_b64` | 内联的 base64 JPEG 或 PNG,算法与场边不在同一台机器时用 |
| `keyframes[].t_ms` | 该帧时刻,算法时钟,毫秒 |
| `keyframes[].camera` | 取自哪一路机位 |
| `keyframes[].width`、`height` | 图片尺寸 |
| `keyframes[].keypoints` | 投篮人的 COCO-17 关键点,每点 `[x, y, score]`,x、y 按图片宽高归一化;不是 17 个点时整组丢弃 |
| `keyframes[].angles` | 该帧关节角,键与 `angle_keys` 相同;缺省时场边取事件 `angles[]` 中离该帧 60 毫秒以内最近的一行 |
| `keyframes[].shooting_hand` | `right` 或 `left`,决定标注取哪一侧的肘、腕、膝;缺省按右手 |

旧版算法不带 `keyframes` 字段时,场边不推送 `actionKeyframes`,前端沿用原来的示意图。字段存在但为空列表时照常推送,`keyframes` 为空,前端据此退回示意图。

这部分算法改动随增量包 C 以单独补丁交付(`C/algo/algo-keyframes.patch`),截至本文编写时尚未合入算法仓库 main。

## 3. 转存

| 情况 | 存放位置 | 桶名 |
| --- | --- | --- |
| 正在录制或暂停 | `{data-root}/sessions/{录制 id}/keyframes/` | 录制 id |
| 没有录制,只开了推理 | `{data-root}/keyframes/live/` | `live` |

1. 录制中的关键帧随录制目录保存,录制被清理时一起删除。
2. `live` 桶按 `retention-days` 清理,每天最多检查一次。
3. 文件名由场边生成,不会复用,同一地址的内容不会变化。
4. 超过 `max-image-bytes` 的图片不转存;`allow-inline` 关闭时忽略 `image_b64`。
5. 事件回显的会话不属于当前课次时,只上屏,不归属学生身份,也不存进当前录制目录。

## 4. 推送给前端的事件

WebSocket 地址为 `/ws/display`(大屏)或 `/ws/console`(操作台)。每条消息是一个信封 `{type, seq, ts, payload}`,本事件的 `type` 为 `actionKeyframes`。每个动作一条,不会合并或丢弃。

`payload` 字段:

| 字段 | 说明 |
| --- | --- |
| `actionId` | 动作 id |
| `sessionId` | 录制 id;未在录制时为空 |
| `studentId`、`studentNo`、`displayName` | 绑定到的学生;未绑定时前两项为空,`displayName` 为当堂编号 |
| `studentLocalId`、`globalId` | 算法的当堂编号与跨课次 id |
| `actionType`、`actionLabel` | 动作类型与中文名 |
| `made` | 是否命中;非投篮动作为空 |
| `releaseMs` | 出手时刻 |
| `keyframes` | 关键帧列表,按时刻排序,见下表 |
| `occurredAt` | 事件时间 |

`keyframes[]` 每项:

| 字段 | 说明 |
| --- | --- |
| `kind`、`label` | 类型与标题 |
| `url` | 图片地址,形如 `/local/live/keyframes/{bucket}/{file}`,同源相对路径 |
| `tMs`、`camera`、`width`、`height` | 时刻、机位、尺寸 |
| `keypoints` | COCO-17 关键点,`[x, y, score]`,x、y 为 0 到 1 的相对坐标(可能略超出);没认出投篮人时为空 |
| `angles` | 关节角,缺测的键不出现 |
| `highlights` | 检查点标注列表,见下表 |

`highlights[]` 每项:

| 字段 | 说明 |
| --- | --- |
| `checkpointId`、`label` | 检查点 id 与中文名 |
| `metric`、`value`、`unit` | 指标名、实测值(保留一位小数)、单位 |
| `min`、`max` | 达标范围,一侧可能为空 |
| `status` | `OK` 达标,`LOW` 低于下限,`HIGH` 高于上限,`UNKNOWN` 该帧缺测 |
| `jointIndex` | 标注所在关节的 COCO-17 下标:肘 7、8,腕 9、10,膝 13、14 |
| `safety` | 是否为安全类检查点 |

关键帧与检查点的对应关系:蓄力帧标注 load、takeoff、gather 相位的检查点,出手帧只标 release 相位,传球与突破的动作帧标 action 相位。set、follow_through、finish 相位的检查点不标,它们发生在两张关键帧之外。出手高度、躯干前倾这类在关键帧上量不出的指标也不标。

## 5. 图片接口

`GET /local/live/keyframes/{bucket}/{file}`

1. 直接用作图片地址,返回 JPEG 或 PNG。
2. 响应带一天的强缓存(`immutable`),文件名不复用,无需加时间戳。
3. 桶名只接受 `live` 或录制 id,文件名做了白名单校验;不存在时返回 404,前端应退回示意图。

## 6. 配置

`hoopshake.edge.keyframes`:

| 配置项 | 默认 | 含义 |
| --- | --- | --- |
| `enabled` | true | 总开关,环境变量 `EDGE_KEYFRAMES_ENABLED`。关闭后不转存、不推送 |
| `source-root` | 空 | 算法图片路径的根目录;留空取 `hoopshake.edge.live.algo-outputs-dir` |
| `retention-days` | 7 | `live` 桶保留天数,0 不清理 |
| `max-image-bytes` | 2097152 | 单张图片上限 |
| `allow-inline` | true | 是否接受事件内联的 base64 图片 |

## 7. 已知限制

1. 腕角目前没有实际意义。算法使用 17 点骨架,没有手部关键点,腕角沿小臂方向虚构指尖计算,数值恒为 180 度左右,因此压腕相关的标注总是显示达标。需要算法改用带手部关键点的模型输出后才有效。
2. 标注只覆盖肘、腕、膝三类角度指标。
3. 关键帧的数值与提示的数值可能相差几度,原因见第 1 节。
