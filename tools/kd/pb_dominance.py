# -*- coding: utf-8 -*-
"""「全面超越底座」判定门：把配方结果与底座（pb-lfm3-base）逐轴对比。

轴（方向）：
  ifeval.acc        ↑  （33 题 → 1 题 = 0.0303，容差取 1 题）
  mmlu.acc          ↑  （100 题 → 容差 1 题 = 0.01）
  mmlu_0shot.acc    ↑  （同上）
  ppl.ppl           ↓  （容差 0.10，即底座的 1%）
  planability.pass_k_rate  ↑  （15 场景 → 容差 1 场景 = 0.0667）

判定：**所有轴都不退（在容差内）+ 至少一轴严格更好** → DOMINATES。
用法:
  python tools/kd/pb_dominance.py --base pb-lfm3-base \
      --cand pb-lfm3-repair pb-lfm3-v3 pb-lfm3-v5
"""
import argparse
import json
from pathlib import Path

ROOT = Path(r"D:\◆\Planability")
RES = ROOT / "tmp" / "planixlab" / "eval_results"

AXES = [
    ("IFEval", ("ifeval", "acc"), "up", 0.0303),
    ("MMLU5", ("mmlu", "acc"), "up", 0.01),
    ("MMLU0", ("mmlu_0shot", "acc"), "up", 0.01),
    ("PPL", ("ppl", "ppl"), "down", 0.10),
    ("pass^5", ("planability", "summary", "pass_k_rate"), "up", 0.0667),
]


def get(d, path):
    cur = d
    for k in path:
        if not isinstance(cur, dict) or k not in cur:
            return None
        cur = cur[k]
    return cur


def load(name):
    p = RES / (name if name.endswith(".json") else name + ".json")
    if not p.exists():
        return None
    try:
        return json.loads(p.read_text(encoding="utf-8"))
    except ValueError:
        return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="pb-lfm3-base")
    ap.add_argument("--cand", nargs="+", default=[])
    ap.add_argument("--results", default=str(RES))
    args = ap.parse_args()
    res = Path(args.results)
    base = load(args.base)
    if base is None:
        raise SystemExit(f"底座结果不存在: {args.base}.json")
    base_v = {a[0]: get(base, a[1]) for a in AXES}
    print(f"底座 {args.base}: " + "  ".join(
        f"{k}={v}" for k, v in base_v.items() if v is not None))

    for c in args.cand:
        d = load(c)
        if d is None:
            print(f"[missing] {c}")
            continue
        verdict = []
        better = 0
        for name, path, direction, tol in AXES:
            bv, cv = base_v.get(name), get(d, path)
            if bv is None or cv is None:
                verdict.append(f"{name}: n/a")
                continue
            if direction == "up":
                if cv < bv - tol:
                    verdict.append(f"{name}: {cv:.4f} < {bv:.4f} ✗退步")
                elif cv > bv + 0.0001:
                    verdict.append(f"{name}: {cv:.4f} > {bv:.4f} ✓更好")
                    better += 1
                else:
                    verdict.append(f"{name}: {cv:.4f} ≈ {bv:.4f}")
            else:
                if cv > bv + tol:
                    verdict.append(f"{name}: {cv:.3f} > {bv:.3f} ✗退步")
                elif cv < bv - 0.0001:
                    verdict.append(f"{name}: {cv:.3f} < {bv:.3f} ✓更好")
                    better += 1
                else:
                    verdict.append(f"{name}: {cv:.3f} ≈ {bv:.3f}")
        regressed = any("✗退步" in v for v in verdict)
        dom = (not regressed) and better > 0
        print(f"\n{c}: {'DOMINATES' if dom else 'NO'}  (better={better})")
        for v in verdict:
            print("   ", v)


if __name__ == "__main__":
    main()
