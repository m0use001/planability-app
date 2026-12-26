"""把老师数据里的截断行摘出来重新生成（12-12：思考关掉后，截断问题应消失）。

判据：旧行无 finish_reason 字段，用 tokens >= CAP 作代理（思考开时 1536/4096
两档都是顶帽；no-think 直答一般 <700）。新行有 finish_reason，只认 "length"。

动作（--apply 才落盘）：
  1. teacher.jsonl 里命中的行移入 teacher_truncated_archive.jsonl
  2. judge.jsonl 里同 id 的条目一并移除（judge 按 id 跳过，不移除就永远不重判）
  3. 双机 worker 下一轮会把这些种子当未完成、用 no-think 重新生成

用法: python regen_truncated.py [--cap 1536] [--apply]
"""
import argparse
import json
from pathlib import Path

KD = Path(__file__).resolve().parent
TEACHER = KD / "teacher.jsonl"
JUDGE = KD / "judge.jsonl"
ARCHIVE = KD / "teacher_truncated_archive.jsonl"


def is_trunc(row, cap):
    fr = row.get("finish_reason")
    if fr:
        return fr == "length"
    return (row.get("tokens") or 0) >= cap


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--cap", type=int, default=1536)
    ap.add_argument("--apply", action="store_true")
    args = ap.parse_args()

    keep, drop = [], []
    for line in TEACHER.open("r", encoding="utf-8"):
        line = line.strip()
        if not line:
            continue
        try:
            row = json.loads(line)
        except ValueError:
            continue
        (drop if is_trunc(row, args.cap) else keep).append(line)
    ids = {json.loads(l)["id"] for l in drop}
    jkeep, jdrop = [], 0
    if JUDGE.exists():
        for line in JUDGE.open("r", encoding="utf-8"):
            line = line.strip()
            if not line:
                continue
            try:
                jid = json.loads(line)["id"]
            except (ValueError, KeyError):
                continue
            if jid in ids:
                jdrop += 1
            else:
                jkeep.append(line)
    print(f"teacher keep={len(keep)} drop={len(drop)} | judge rejudge={jdrop}")
    if not args.apply:
        print("(dry-run, 加 --apply 落盘)")
        return
    # 归档 + 重写（先写临时文件再换名，防半截）
    with ARCHIVE.open("a", encoding="utf-8") as f:
        for l in drop:
            f.write(l + "\n")
    tmp = TEACHER.with_suffix(".tmp")
    tmp.write_text("\n".join(keep) + ("\n" if keep else ""), encoding="utf-8")
    tmp.replace(TEACHER)
    if JUDGE.exists():
        jt = JUDGE.with_suffix(".tmp")
        jt.write_text("\n".join(jkeep) + ("\n" if jkeep else ""), encoding="utf-8")
        jt.replace(JUDGE)
    print("applied")


if __name__ == "__main__":
    main()
