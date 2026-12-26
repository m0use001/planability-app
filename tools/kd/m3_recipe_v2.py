# -*- coding: utf-8 -*-
"""组装「Bolt 老师版」配方 v2（12-15）。

对照设计（只换老师，不换题、不换数量口径）：
  v1 = base 3094 + det 89（tool/priv/replay）+ **网关 step-5 生成的 fmt 49**
  v2 = base 3094 + det 89（同一批）        + **本地 Bolt E4B 生成的 fmt**
  → 两个 adapter 的差别只在于 fmt 层那批回答是谁写的（题面完全相同）。

用法:
  python tools/kd/m3_recipe_v2.py --v1 tmp/kd/m3_recipe_v1.jsonl \
      --bolt tmp/kd/bolt_fmt_ab.jsonl --out tmp/kd/m3_recipe_v2_boltfmt.jsonl
"""
import argparse
import json
import sys
from collections import Counter
from pathlib import Path

ROOT = Path(r"D:\◆\Planability")


def load(path):
    rows = []
    p = Path(path)
    if not p.is_absolute():
        p = ROOT / p
    if not p.exists():
        return rows
    for line in p.read_text(encoding="utf-8").splitlines():
        if line.strip():
            rows.append(json.loads(line))
    return rows


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--v1", default="tmp/kd/m3_recipe_v1.jsonl")
    ap.add_argument("--bolt", default="tmp/kd/bolt_fmt_ab.jsonl")
    ap.add_argument("--fmt-file", default="",
                    help="格式层文件（不给则用 --bolt）")
    ap.add_argument("--fmt-layer", default="bolt-fmt",
                    help="格式层在文件里的 layer 名（bolt-fmt / gw-fmt）")
    ap.add_argument("--out", default="tmp/kd/m3_recipe_v2_boltfmt.jsonl")
    ap.add_argument("--min-bolt", type=int, default=20,
                    help="格式层有效样本下限（低于则判失败，避免拿残缺数据训练）")
    args = ap.parse_args()

    v1 = load(args.v1)
    fmt_file = args.fmt_file or args.bolt
    fmt_rows = load(fmt_file)
    det = [r for r in v1 if r.get("layer") != "fmt"]
    bolt_fmt = [r for r in fmt_rows if r.get("layer") == args.fmt_layer]
    print(f"[v2] v1={len(v1)} det={len(det)} fmt({args.fmt_layer})={len(bolt_fmt)}")
    print("[v2] det layers:", dict(Counter(r.get("layer") for r in det)))
    if len(bolt_fmt) < args.min_bolt:
        raise SystemExit(f"[v2] 格式层样本不足（{len(bolt_fmt)} < {args.min_bolt}），"
                         "拒绝组装（避免用残缺数据训练）")
    out = det + bolt_fmt
    p = ROOT / args.out if not Path(args.out).is_absolute() else Path(args.out)
    p.parent.mkdir(parents=True, exist_ok=True)
    with p.open("w", encoding="utf-8") as fh:
        for r in out:
            fh.write(json.dumps(r, ensure_ascii=False) + "\n")
    print(f"[v2] wrote {len(out)} rows -> {p}")
    print("[v2] layers:", dict(Counter(r.get("layer") for r in out)))


if __name__ == "__main__":
    main()
