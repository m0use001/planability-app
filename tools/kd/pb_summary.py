# -*- coding: utf-8 -*-
"""PlanabilityBenchmark 汇总：把各壳的 pb-*.json 汇成训练前后 Δ 表。

用法:
  python pb_summary.py                 # 读 tmp/planixlab/eval_results/pb-*.json
  python pb_summary.py --out tmp/kd/pb_summary.md
"""
import argparse
import io
import json
import sys
from pathlib import Path

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")

RESULTS = Path(r"D:\◆\Planability\tmp\planixlab\eval_results")
SHELLS = ["spark", "lfm3", "granite", "rwkv7", "qwen3-06b"]
PRETTY = {"spark": "Spark-X2.6-1.7B", "lfm3": "LFM3-1.7B",
          "granite": "Granite-4.0-h-micro", "rwkv7": "RWKV-7-2.9B",
          "qwen3-06b": "Qwen3-0.6B（对照）"}


def load(name):
    p = RESULTS / f"{name}.json"
    if not p.exists():
        return None
    try:
        return json.loads(p.read_text(encoding="utf-8"))
    except Exception:      # noqa: BLE001
        return None


def val(d, path, default="—"):
    cur = d
    for k in path.split("."):
        if not isinstance(cur, dict):
            return default
        cur = cur.get(k)
        if cur is None:
            return default
    return cur


def fmt_delta(b, t):
    if isinstance(b, (int, float)) and isinstance(t, (int, float)):
        d = t - b
        return f"{t:.3f} ({d:+.3f})"
    return f"{t}" if t != "—" else "—"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="")
    args = ap.parse_args()

    rows = []
    for sh in SHELLS:
        b = load(f"pb-{sh}-base")
        t = load(f"pb-{sh}-dist")
        if not b and not t:
            continue
        rows.append((sh, b, t))

    if not rows:
        print("没有 pb-*.json 结果")
        return

    lines = ["# PlanabilityBenchmark 汇总（训练前 → 训练后）", "",
             "| 壳 | IFEval strict | MMLU 5-shot | MMLU 0-shot | PPL | tok/s | "
             "场景 pass⁵ | 场景 mean |",
             "|---|---|---|---|---|---|---|---|"]
    for sh, b, t in rows:
        if b and t:
            cells = [
                fmt_delta(val(b, "ifeval.prompt_strict_acc"),
                          val(t, "ifeval.prompt_strict_acc")),
                fmt_delta(val(b, "mmlu.acc"), val(t, "mmlu.acc")),
                fmt_delta(val(b, "mmlu_0shot.acc"), val(t, "mmlu_0shot.acc")),
                fmt_delta(val(b, "ppl.ppl"), val(t, "ppl.ppl")),
                fmt_delta(val(b, "latency.decode_tps_p50"),
                          val(t, "latency.decode_tps_p50")),
                fmt_delta(val(b, "planability.summary.pass_k_rate"),
                          val(t, "planability.summary.pass_k_rate")),
                fmt_delta(val(b, "planability.summary.mean_pass_rate"),
                          val(t, "planability.summary.mean_pass_rate")),
            ]
        else:
            d = t or b
            tag = "训练后" if t else "底座"
            cells = [str(val(d, "ifeval.prompt_strict_acc")),
                     str(val(d, "mmlu.acc")), str(val(d, "mmlu_0shot.acc")),
                     str(val(d, "ppl.ppl")), str(val(d, "latency.decode_tps_p50")),
                     str(val(d, "planability.summary.pass_k_rate")),
                     str(val(d, "planability.summary.mean_pass_rate"))] + []
            cells = [f"{c}（{tag}，另一侧未完成）" for c in cells]
        lines.append(f"| {PRETTY.get(sh, sh)} | " + " | ".join(cells) + " |")

    # 场景分类明细（只看训练后）
    lines += ["", "## 场景分类 pass^k（训练后）", "", "| 壳 | 分类 | pass^k |", "|---|---|---|"]
    for sh, b, t in rows:
        d = t or b
        cats = val(d, "planability.summary.by_category", {}) or {}
        for cat, v in sorted(cats.items()):
            lines.append(f"| {PRETTY.get(sh, sh)} | {cat} | "
                         f"{v.get('pass_k_rate')} ({v.get('pass_k')}/{v.get('n')}) |")

    text = "\n".join(lines) + "\n"
    print(text)
    if args.out:
        Path(args.out).write_text(text, encoding="utf-8")
        print(f"[written] {args.out}")


if __name__ == "__main__":
    main()
