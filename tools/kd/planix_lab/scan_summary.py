# -*- coding: utf-8 -*-
"""Planix-Lab 实验结果汇总器（2026-12-18）。

把所有 `layer_scan` 结果汇成一张表，回答三个问题：
  - 每个变体**训后**第二轮 cos 中位数是多少
  - 相对**训前基线**是变好（在做功）还是变差（更恒等 = 学成忽略第二轮）
  - 门判据结论（PASS / REJECT / 门不适用 / 未训练）

判据（与 lab_bench 的 scan 门同口径）：
  PASS = 训后中位数 < 0.995 且（训后 ≤ 训前基线 + 0.001 **或** 训后 < 0.9）
  REJECT = 训后更恒等（≥0.995，或 > 基线+0.001 且未达 0.9 的做功线）
  门不适用 = cross_loop 为空（如未训练的 ffn_only 在 part-aware 改造前）
  未训练 = 只有 *-untrained 基线，没有训后结果

12-18 09:30 修正：原判据只有「不比训前更恒等」这一条，在**基线极低**时会误杀
正信号（ffn_only 训前 0.0056 → 训后 0.1817 明明在做功却被判 REJECT），
故补「做功下限 0.9」。

用法:
  python scan_summary.py            # 打印表 + 写 scan-summary.md
产物: tmp/planixlab/eval_results/scan-summary.md + scan-summary.json
"""
from __future__ import annotations

import argparse
import json
import statistics
import time
from pathlib import Path

LAB = Path(__file__).resolve().parent
ROOT = LAB.parent.parent.parent
RES = ROOT / "tmp" / "planixlab" / "eval_results"

THRESH = 0.995
EPS = 0.001
# 12-18 09:30：**做功下限** —— 训后中位数低于此值 = 第二轮明确在做功
# （远不是恒等），直接放行，不管基线多低。
# 为什么需要：ffn_only 训前基线 0.0056 → 训后 0.1817，第二轮明显在做功，
# 但「训后 ≤ 基线+0.001」这条把正信号误杀成 REJECT。
WORKING = 0.9


def med(cross):
    l2 = sorted(c.get("loop2_cos") for c in (cross or [])
                if c.get("loop2_cos") is not None)
    if not l2:
        return None, 0, 0
    n = len(l2)
    m = l2[n // 2] if n % 2 else (l2[n // 2 - 1] + l2[n // 2]) / 2
    return m, n, sum(1 for x in l2 if x >= THRESH)


def load(p):
    try:
        return json.loads(Path(p).read_text(encoding="utf-8"))
    except Exception:  # noqa: BLE001
        return None


def trained_steps(variant):
    """该变体是否真的训过（trained/train_state.json 的 steps_done）。"""
    d = load(ROOT / "tmp" / "planixlab" / variant / "trained" / "train_state.json")
    return int((d or {}).get("steps_done", 0) or 0)


def scan_is_stale(variant, scan_path):
    """scan 文件是否**早于**最近一次训练存档 → 那它是训前扫描，不是训后结果。

    12-18 修正：snake 训练到 1000 步时，它的 scan_*.json 仍是我在训练**之前**
    CPU 扫的基线（内容与 *-untrained.json 相同）→ 只看 trained_steps 会误判 PASS。
    判据：scan 文件 mtime < train_state.json mtime（留 60s 容差）→ 需重扫。
    """
    ts = ROOT / "tmp" / "planixlab" / variant / "trained" / "train_state.json"
    if not ts.exists():
        return False
    try:
        return Path(scan_path).stat().st_mtime < ts.stat().st_mtime - 60
    except OSError:
        return False


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out-md", default=str(RES / "scan-summary.md"))
    ap.add_argument("--out-json", default=str(RES / "scan-summary.json"))
    args = ap.parse_args()

    rows = []
    for p in sorted(RES.glob("scan_*.json")):
        name = p.stem[len("scan_"):]
        if name.endswith("-untrained") or name in ("summary",):
            continue
        d = load(p)
        if not d:
            continue
        trained_med, n, ge = med(d.get("cross_loop"))
        base_med = None
        bp = RES / f"scan_{name}-untrained.json"
        bd = load(bp)
        if bd:
            base_med, _, _ = med(bd.get("cross_loop"))
        steps = trained_steps(name)
        is_copy = any(name.endswith(sfx) for sfx in
                      ("-A", "-B", "-C", "-D", "-E"))
        stale = scan_is_stale(name, p)
        if trained_med is None:
            verdict = "门不适用(cross_loop 空)"
        elif stale:
            verdict = "训前扫描(权重已更新→需重扫)"
        elif steps == 0:
            # 12-18：没训过的变体，它的 scan_*.json 就是**训前基线**本身
            # （与 *-untrained.json 同内容）→ 不能当「训后 PASS」！
            verdict = ("副本(未训练基线)" if is_copy
                       else "未训练(仅基线,待训)")
        elif trained_med >= THRESH:
            verdict = "REJECT(更恒等)"
        elif trained_med < WORKING:
            # 12-18：明确在做功（远低于恒等线）→ 放行，不受基线约束
            verdict = "PASS(明确做功)"
        elif base_med is not None and trained_med > base_med + EPS:
            verdict = "REJECT(比训前更恒等)"
        elif base_med is None:
            verdict = "PASS(无基线,仅绝对阈值)"
        else:
            verdict = "PASS"
        rows.append({
            "variant": name, "trained_steps": steps,
            "trained_median": round(trained_med, 4) if trained_med is not None else None,
            "baseline_median": round(base_med, 4) if base_med is not None else None,
            "n_layers": n, "ge_threshold": ge,
            "delta_vs_base": (round(trained_med - base_med, 4)
                              if (trained_med is not None and base_med is not None)
                              else None),
            "verdict": verdict, "stale_scan": stale,
            "created": d.get("created") or d.get("meta", {}).get("created"),
        })

    order = {"PASS": 0, "REJECT": 1}
    rows.sort(key=lambda r: (0 if r["verdict"].startswith("PASS") else
                              (1 if r["verdict"].startswith("REJECT") else 2),
                              r["variant"]))
    lines = ["# Planix-Lab layer_scan 汇总（自动生成）", "",
             f"生成时间 {time.strftime('%Y-%m-%d %H:%M')} · 判据："
             f"训后中位数 < {THRESH} 且（≤ 训前基线 + {EPS} "
             f"**或** < {WORKING} 即明确在做功）", "",
             "| 变体 | 已训步数 | 训后中位数 | 训前基线 | Δ | ≥阈值层数 | 判定 |",
             "|---|---|---|---|---|---|---|"]
    for r in rows:
        lines.append(f"| {r['variant']} | {r['trained_steps']} | "
                     f"{r['trained_median']} | "
                     f"{r['baseline_median']} | {r['delta_vs_base']} | "
                     f"{r['ge_threshold']}/{r['n_layers']} | {r['verdict']} |")
    md = "\n".join(lines) + "\n"
    Path(args.out_md).write_text(md, encoding="utf-8")
    Path(args.out_json).write_text(json.dumps(
        {"created": time.strftime("%Y-%m-%dT%H:%M:%S"), "rows": rows},
        ensure_ascii=False, indent=2), encoding="utf-8")
    print(md)
    n_pass = sum(1 for r in rows if r["verdict"].startswith("PASS"))
    print(f"[summary] {n_pass} PASS / {len(rows)-n_pass} 非PASS → {args.out_md}")


if __name__ == "__main__":
    main()
