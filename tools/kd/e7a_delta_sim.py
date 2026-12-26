# -*- coding: utf-8 -*-
"""E7a 增量超网络差分模拟（零训练，用 E2 的 14 组 λ 结果当离线环境-决策表）。

三类策略：
  full   = 每次环境(z)变化都重扫全部配置（Hypernetwork 全量重算的代理）
  delta  = 超网络底座缓存：z 小变(同场景类别)先复用缓存决策；决策失效才局部重算
           （只扫该场景的可用候选=Δz 涉及的那块）；z 大变(换类别)才重扫底座
  frozen = 一次选定永不更新（冻结的退化基线）
成本口径 = 配置评估次数（重算量代理）。判据：delta pass⁵ ≥ full−1 场景 且重算量降 ≥50%。
两种序列：blocked(类别聚集=Δz 稀疏) / scattered(类别交错=Δz 稠密)——
后者是失败判据红门：Δz 不稀疏时差分应无收益。
"""
import io
import json
import sys
from pathlib import Path

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
ROOT = Path(r"D:\◆\Planability")
RES = ROOT / "tmp" / "planixlab" / "eval_results"
CASES = json.loads((ROOT / "tools" / "kd" / "cases-planability.json").read_text(encoding="utf-8"))["cases"]


def load_table():
    table, simple = {}, {}
    for p in sorted(RES.glob("e2-*.json")):
        d = json.loads(p.read_text(encoding="utf-8"))
        name = d["name"]
        simple[name] = 0 if name.startswith("e2-solo") else 1
        for c in d["cases"]:
            table[(name, c["id"])] = (bool(c["pass_k"]), float(c["pass_rate"]))
    return table, simple


def main():
    table, simple = load_table()
    configs = sorted(simple)
    cats = {c["id"]: c["category"] for c in CASES}
    ids = [c["id"] for c in CASES]
    # oracle：每场景选 pass_k 且 rate 最高、并列取更简单的（solo 优先）
    oracle = {}
    for sid in ids:
        ok = [cfg for cfg in configs if table[(cfg, sid)][0]]
        oracle[sid] = sorted(ok, key=lambda c: (-table[(c, sid)][1], simple[c]))[0] if ok else None

    def seq_blocked():
        seen, out = set(), []
        for c in CASES:
            if c["category"] not in seen:
                seen.add(c["category"])
        order = sorted(ids, key=lambda s: list(dict.fromkeys(cats[s] for s in ids)).index(cats[s]))
        return order
    def seq_scattered():
        groups = {}
        for s in ids:
            groups.setdefault(cats[s], []).append(s)
        out = []
        for i in range(max(len(v) for v in groups.values())):
            for k in sorted(groups):
                if i < len(groups[k]):
                    out.append(groups[k][i])
        return out

    def simulate(order):
        # full
        full_pass = sum(1 for s in order if table[(oracle[s], s)][0])
        full_cost = len(order) * len(configs)
        # frozen：用首个场景的最优配置一路到底
        frozen_cfg = oracle[order[0]]
        frozen_pass = sum(1 for s in order if table[(frozen_cfg, s)][0])
        frozen_cost = len(configs)
        # delta
        cache_cfg, cache_cat, delta_cost, delta_pass = None, None, 0, 0
        trace = []
        for s in order:
            cat = cats[s]
            if cat != cache_cat:
                delta_cost += len(configs)          # z 大变：重扫底座
                cache_cfg = oracle[s]
                cache_cat = cat
            elif not table[(cache_cfg, s)][0]:
                # z 小变但缓存决策失效：只扫该场景的可用候选（Δz 局部）
                cands = [c for c in configs if table[(c, s)][0]]
                delta_cost += len(cands)
                cache_cfg = sorted(cands, key=lambda c: (-table[(c, s)][1], simple[c]))[0]
            else:
                delta_cost += 0                   # 缓存命中，零重算
            ok = bool(cache_cfg) and table[(cache_cfg, s)][0]
            delta_pass += int(ok)
            trace.append({"scenario": s, "cat": cat, "used": cache_cfg,
                          "recompute": cat != cache_cat or not table.get((cache_cfg, s), (False,))[0],
                          "ok": ok})
        return {"full": {"pass": full_pass, "cost": full_cost},
                "frozen": {"pass": frozen_pass, "cost": frozen_cost, "cfg": frozen_cfg},
                "delta": {"pass": delta_pass, "cost": delta_cost}, "trace": trace}

    res = {"name": "e7a-delta-sim", "n_configs": len(configs),
           "oracle_by_scenario": oracle, "runs": {}}
    for label, order in (("blocked(Δz稀疏)", seq_blocked()), ("scattered(Δz稠密)", seq_scattered())):
        r = simulate(order)
        r["order"] = order
        save = r["delta"]["cost"] <= 0.5 * r["full"]["cost"]
        keep = r["delta"]["pass"] >= r["full"]["pass"] - 1
        r["verdict"] = "PASS：差分有收益" if (save and keep) else "FAIL：差分无收益"
        res["runs"][label] = r
        print(f"[e7a] {label}: full={r['full']['pass']}/15 cost={r['full']['cost']} | "
              f"delta={r['delta']['pass']}/15 cost={r['delta']['cost']} "
              f"(省 {1-r['delta']['cost']/r['full']['cost']:.0%}) | "
              f"frozen={r['frozen']['pass']}/15 cost={r['frozen']['cost']} → {r['verdict']}", flush=True)
    out = RES / "e7a-delta-sim.json"
    out.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] {out}")


if __name__ == "__main__":
    main()
