# -*- coding: utf-8 -*-
"""CM-22 扫描引导抽层 · 选层器（2026-12-18）。

**要回答的问题**：均匀抽层（`--keep N`）是盲的——它不知道哪些层「几乎不做功」。
`layer_scan` 已经给出每层「输入 vs 输出」的 cos：
- cos ≈ 1 → 该层近似**恒等变换**（几乎不改信息）→ **砍掉损失最小**
- cos 低 → 该层在做功（关键层）→ 不该动

本脚本读 `eval_results/scan_<name>.json`，按第一轮的执行位聚合每个物理层的
cos_mean，**剔除最恒等的 K 层**，输出可直接喂给
`build_variants.py --kept-indices` 的索引列表。

约束：full_attention 层最多剔 2 个（否则混合骨架退化成纯 conv → 失去对照意义）。

用法:
  python scan_prune_pick.py --variant convloop --drop 4
  python scan_prune_pick.py --scan eval_results/scan_convloop.json --drop 4
"""
from __future__ import annotations

import argparse
import json
import os
import sys
from pathlib import Path

LAB = Path(__file__).resolve().parent
ROOT = LAB.parent.parent.parent
RES = ROOT / "tmp" / "planixlab" / "eval_results"


def pick(scan_path, drop, max_drop_attn=2):
    d = json.loads(Path(scan_path).read_text(encoding="utf-8"))
    rows = d.get("rows") or []
    # 每个物理层取**第一次**出现（第一轮）的 cos_mean
    first = {}
    for r in rows:
        ph = r.get("phys")
        if ph is None or ph in first:
            continue
        first[ph] = {"cos": float(r.get("cos_mean", 0.0)),
                     "type": r.get("type", "?")}
    if not first:
        raise SystemExit(f"{scan_path} 里没有可用 rows（执行位=0？）")
    all_phys = sorted(first)
    # 候选：按 cos 降序（最恒等优先）
    cand = sorted(all_phys, key=lambda ph: -first[ph]["cos"])
    dropped = []
    for ph in cand:
        if len(dropped) >= drop:
            break
        if "attention" in str(first[ph]["type"]) and \
                sum(1 for x in dropped
                    if "attention" in str(first[x]["type"])) >= max_drop_attn:
            continue
        dropped.append(ph)
    kept = [ph for ph in all_phys if ph not in dropped]
    return kept, dropped, first


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--variant", default="", help="变体名（读 scan_<variant>.json）")
    ap.add_argument("--scan", default="", help="直接给 scan json 路径")
    ap.add_argument("--drop", type=int, default=4, help="剔几层")
    ap.add_argument("--max-drop-attn", type=int, default=2)
    ap.add_argument("--out", default="", help="写出 kept_indices CSV 文件")
    args = ap.parse_args()

    scan = args.scan or str(RES / f"scan_{args.variant}.json")
    if not Path(scan).exists():
        raise SystemExit(f"找不到 {scan}（先跑 layer_scan.py --variant {args.variant}）")
    kept, dropped, first = pick(scan, args.drop, args.max_drop_attn)
    print(f"[pick] scan={scan}")
    for ph in sorted(first):
        mark = "DROP" if ph in dropped else "keep"
        print(f"   phys {ph:2d} {str(first[ph]['type']):16s} "
              f"cos={first[ph]['cos']:.4f}  {mark}")
    csv = ",".join(str(x) for x in kept)
    print(f"[pick] drop={dropped} kept_indices={csv}")
    print(f"[pick] 用法：build_variants.py --variant <v> --loops 2 "
          f"--kept-indices {csv}")
    if args.out:
        Path(args.out).write_text(csv, encoding="utf-8")
        print(f"[pick] 写出 {args.out}")


if __name__ == "__main__":
    main()
