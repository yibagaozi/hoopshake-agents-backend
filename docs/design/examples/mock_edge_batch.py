#!/usr/bin/env python3
"""课后批处理入口的替身,用于在算法入口就绪之前联调边缘端的批处理与出云链路。

它只做三件事:读边缘端写出的输入清单(batch/input.json),检查清单里的录像分段是否存在,
然后按约定写出交接文件 cloud/ingest.json 与一个逐帧数据占位文件。不做任何推理。

用法(边缘端配置):
  hoopshake.edge.batch.command: [python, docs/design/examples/mock_edge_batch.py, --manifest, "{manifest}"]

可选参数:
  --student-no 2021001   片段归属的学号(云端按学号解析;默认 2021001,云端不存在时该片段会被拒绝)
  --clips 2              生成的片段数
  --fail                 模拟算法失败(退出码 3,不写交接文件)

字段约定见 docs/design/post-class-batch.md。真实入口须产出同样结构的 ingest.json。
"""

from __future__ import annotations

import argparse
import json
import sys
from datetime import datetime, timezone
from pathlib import Path


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--manifest", required=True)
    ap.add_argument("--student-no", default="2021001")
    ap.add_argument("--clips", type=int, default=2)
    ap.add_argument("--fail", action="store_true")
    args = ap.parse_args()

    manifest = json.loads(Path(args.manifest).read_text(encoding="utf-8"))
    if manifest.get("schema") != 1:
        print(f"[batch] 不认识的清单版本: {manifest.get('schema')}", file=sys.stderr)
        return 2

    print(f"[batch] 录制 {manifest['recordingId']} 课程 {manifest.get('lessonId')} "
          f"课次 {manifest.get('occurrenceId')}", flush=True)
    missing = 0
    for cam in manifest.get("cameras", []):
        for seg in cam["segments"]:
            ok = Path(seg["file"]).is_file()
            missing += 0 if ok else 1
            print(f"[batch] {cam['camId']} {seg['fileName']} {'存在' if ok else '缺失'}", flush=True)
    if args.fail:
        print("[batch] 模拟失败", file=sys.stderr)
        return 3
    if missing:
        print(f"[batch] {missing} 个录像分段缺失,无法处理", file=sys.stderr)
        return 4

    session_dir = Path(manifest["sessionDir"])
    export = session_dir / "export"
    export.mkdir(parents=True, exist_ok=True)
    (export / "motion.jsonl").write_text(
        "".join(json.dumps({"timestamp_ms": i * 33.3}) + "\n" for i in range(args.clips * 60)),
        encoding="utf-8")

    clips = []
    for i in range(args.clips):
        start = 4000.0 + i * 8000.0
        clips.append({
            "studentNo": args.student_no,
            "clipIndex": i,
            "actionType": "free_throw",
            "startMs": start,
            "endMs": start + 2200.0,
            "releaseMs": start + 1300.0,
            "anchorCamera": "cam_03",
            "phases": [{"name": "load", "start_ms": start, "end_ms": start + 900.0},
                       {"name": "release", "start_ms": start + 900.0, "end_ms": start + 1500.0}],
            "shotMade": i % 2 == 0,
            "score": {"release_angles": {"right_elbow": 165.0 + i, "right_knee": 150.0},
                      "angles_source": "triangulated_3d"},
            "motionRange": {"start": i * 60, "end": i * 60 + 59},
        })
    handoff = {
        "session": {
            "lessonId": manifest.get("lessonId"),
            "status": "SCORED",
            "coordinateSystem": {"space": "court_world", "unit": "meter"},
            "generatedAt": datetime.now(timezone.utc).isoformat(),
            "motionExportRelPath": "export/motion.jsonl",
        },
        "clips": clips,
        "galleries": [],
    }
    out = Path(manifest["output"]["handoff"])
    out.parent.mkdir(parents=True, exist_ok=True)
    tmp = out.with_suffix(".json.part")
    tmp.write_text(json.dumps(handoff, ensure_ascii=False, indent=2), encoding="utf-8")
    tmp.replace(out)   # 写完再改名,边缘端不会读到写了一半的文件
    print(f"[batch] 已写交接文件 {out},片段 {len(clips)} 个", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
