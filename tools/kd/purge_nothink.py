"""摘除「该开思考却无思考链」的 ins/ref 行（12-12 质量门手术）。

背景：keep_teacher 曾双开多代僵尸进程，其中旧 no-think 版（--row-to 2400
--no-think）把 ins 尾段与 ref 全量都按关思考产出（12-12 分块拍板：ins/ref
必须开思考——no-think 组 strong 64% vs 93%，ins 块更是 33%）。
判据：id 前缀 ∈ {ins, ref} 且 reasoning 字段为空/纯空白。
lc/app 块关思考是策略本身，不在此列。

动作（--apply 才落盘；跑前必须停掉 keep_teacher/keep_judge/merge_loop）：
  1. canonical + 三个分片文件命中的行移入 teacher_nothink_archive.jsonl
  2. judge.jsonl 同 id 条目一并移除（否则 judge 按 id 跳过永不重判）
  3. teacher_failed.jsonl 同 id 残留移除（否则毒丸表挡住重造）
  4. 顺带剔除各 jsonl 里的坏行（半截行/非 dict，僵尸混写风险兜底）

用法: python purge_nothink.py [--apply]
"""
import argparse
import json
from pathlib import Path

KD = Path(__file__).resolve().parent
ARCHIVE = KD / "teacher_nothink_archive.jsonl"
FILES = ["teacher.jsonl", "teacher-a.jsonl", "teacher-b.jsonl", "teacher-c.jsonl"]
NEED_THINK = ("ins", "ref")


def is_bad(row):
    return (row["id"].split("-")[0] in NEED_THINK
            and not (row.get("reasoning") or "").strip())


def sweep(path, drop_ids, archive_lines, apply_):
    """重写 path：命中行归档、坏行丢弃。返回 (keep数, drop数, 坏行数)。"""
    if not path.exists():
        return 0, 0, 0
    keep, drop, bad = [], [], 0
    for line in path.open("r", encoding="utf-8"):
        line = line.strip()
        if not line:
            continue
        try:
            row = json.loads(line)
            if not isinstance(row, dict) or "id" not in row:
                raise ValueError
        except ValueError:
            bad += 1
            continue
        if is_bad(row):
            drop_ids.add(row["id"])
            drop.append(line)
        else:
            keep.append(line)
    if apply_ and (drop or bad):
        tmp = path.with_suffix(".tmp")
        tmp.write_text("\n".join(keep) + ("\n" if keep else ""),
                       encoding="utf-8")
        tmp.replace(path)
        archive_lines.extend(drop)
    return len(keep), len(drop), bad


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--apply", action="store_true")
    args = ap.parse_args()

    drop_ids = set()
    archive_lines = []
    for name in FILES:
        k, d, b = sweep(KD / name, drop_ids, archive_lines, args.apply)
        if d or b:
            print(f"{name}: keep={k} drop={d} 坏行={b}")
    if not drop_ids:
        print("无污染行，收工")
        return
    print(f"待重造 id 数={len(drop_ids)}")
    if args.apply:
        with ARCHIVE.open("a", encoding="utf-8") as arch:
            for l in archive_lines:
                arch.write(l + "\n")
        print(f"已归档 {len(archive_lines)} 行 -> {ARCHIVE.name}")
    else:
        print("(dry-run：归档/重写不落盘)")

    for name in ("judge.jsonl", "teacher_failed.jsonl"):
        p = KD / name
        if not p.exists():
            continue
        keep, d, b = [], 0, 0
        for line in p.open("r", encoding="utf-8"):
            line = line.strip()
            if not line:
                continue
            try:
                row = json.loads(line)
                rid = row["id"]
                if not isinstance(row, dict):
                    raise ValueError
            except (ValueError, KeyError, TypeError):
                b += 1
                continue
            if rid in drop_ids:
                d += 1
            else:
                keep.append(line)
        print(f"{name}: 摘除={d} 坏行={b}")
        if args.apply and (d or b):
            tmp = p.with_suffix(".tmp")
            tmp.write_text("\n".join(keep) + ("\n" if keep else ""),
                           encoding="utf-8")
            tmp.replace(p)


if __name__ == "__main__":
    main()
