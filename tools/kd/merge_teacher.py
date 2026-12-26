"""单写者合并：把分片输出（teacher-a/b.jsonl）增量并入 canonical teacher.jsonl。

12-12 双机分片（5060 + 核显）的设计要点：分片 worker 只写各自的文件，
canonical 只由本脚本写——避免两进程并发 append 撕裂行。幂等：按 id 去重，
重复跑安全。
"""
import json
from pathlib import Path

KD = Path(__file__).resolve().parent
CANON = KD / "teacher.jsonl"
SRC = [KD / "teacher-a.jsonl", KD / "teacher-b.jsonl", KD / "teacher-c.jsonl",
       KD / "teacher-ref.jsonl"]


def load_ids(p):
    ids = set()
    if p.exists():
        with p.open("r", encoding="utf-8") as f:
            for line in f:
                try:
                    ids.add(json.loads(line)["id"])
                except (ValueError, KeyError):
                    continue
    return ids


def main():
    canon_ids = load_ids(CANON)
    add = []
    for p in SRC:
        if not p.exists():
            continue
        with p.open("r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                try:
                    rid = json.loads(line)["id"]
                except (ValueError, KeyError):
                    continue
                if rid in canon_ids:
                    continue
                canon_ids.add(rid)
                add.append(line)
    if add:
        with CANON.open("a", encoding="utf-8") as f:
            for line in add:
                f.write(line + "\n")
    print(f"merged={len(add)} canon={len(canon_ids)}")


if __name__ == "__main__":
    main()
