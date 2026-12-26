# -*- coding: utf-8 -*-
"""1a oracle 合并：读 b1-solo-{v1,v5,gw,bolt}.json，算逐场景 oracle 上界。
oracle 定义：某场景只要存在 ≥1 个 adapter 的 pass^5 为真，oracle 即通过
（= 完美任务路由器的天花板）。判据：oracle 比最佳单 adapter 高 ≥1 场景 → 路由有戏。
"""
import io
import json
import sys
from pathlib import Path

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
RES = Path(__file__).resolve().parent.parent.parent / "tmp" / "planixlab" / "eval_results"
ADAPTERS = ["v1", "v5", "gw", "bolt"]

data = {}
for a in ADAPTERS:
    p = RES / f"b1-solo-{a}.json"
    if not p.exists():
        raise SystemExit(f"缺 {p}，1a 扫描未跑完")
    data[a] = {c["id"]: c for c in json.loads(p.read_text(encoding="utf-8"))["cases"]}

ids = [c["id"] for c in json.loads((RES / "b1-solo-v1.json").read_text(encoding="utf-8"))["cases"]]
rows, oracle_pass = [], 0
for cid in ids:
    winners = [a for a in ADAPTERS if data[a][cid]["pass_k"]]
    oracle_pass += 1 if winners else 0
    rows.append((cid, winners))

print("scenario            | winners(pass^5)")
print("--------------------|----------------")
for cid, w in rows:
    print(f"{cid:<20}| {','.join(w) if w else '—(全灭)'}")

singles = {}
for a in ADAPTERS:
    singles[a] = sum(1 for cid in ids if data[a][cid]["pass_k"]) / len(ids)
best_single = max(singles.values())
print("\n单 adapter pass^5:", {a: round(v, 4) for a, v in singles.items()})
print(f"oracle 上界 pass^5: {oracle_pass / len(ids):.4f}  "
      f"({oracle_pass}/{len(ids)})  vs 最佳单 adapter {best_single:.4f}")
best_a = max(singles, key=singles.get)
print(f"oracle − best_single = {oracle_pass / len(ids) - singles[best_a]:+.4f} "
      f"（判据：≥1 场景即 0.067 → "
      f"{'PASS：异构/拆分有收益' if oracle_pass - round(singles[best_a] * len(ids)) >= 1 else 'FAIL：路由无收益，H2/H7 否掉'}）")

# mean_pass_rate 版 oracle（更软的上界：逐次最优）
means = {}
for a in ADAPTERS:
    means[a] = json.loads((RES / f"b1-solo-{a}.json").read_text(encoding="utf-8"))["summary"]["mean_pass_rate"]
print("单 adapter mean:", {a: round(v, 4) for a, v in means.items()})
