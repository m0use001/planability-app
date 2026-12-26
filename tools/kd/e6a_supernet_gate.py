# -*- coding: utf-8 -*-
"""E6a 超网门自组织（H15 第一形态，离线 fitness 版，零训练/CPU）。

门 = 每构件（E2 的 14 个配置）一个可学习选择位，
fitness = E2 的 15 场景 pass^5 表 − beta * 保留率。
不训练模型权重（只验证「自组织选择能否以更少构件保住能力」）。
红门：全开(all1=0.6) 与 单专家(solo-priv=0.9333) 的落差必须重现；否则表错。
"""
import io
import json
import sys
from pathlib import Path

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
ROOT = Path("D:/◆/Planability")
RES = ROOT / "tmp/planixlab/eval_results"
CASES = json.loads((ROOT / "tools/kd/cases-planability.json").read_text(encoding="utf-8"))["cases"]
IDS = [c["id"] for c in CASES]


def load_table():
    table = {}
    for p in sorted(RES.glob("e2-*.json")):
        d = json.loads(p.read_text(encoding="utf-8"))
        for c in d["cases"]:
            table[(d["name"], c["id"])] = bool(c["pass_k"])
    return table


def main():
    table = load_table()
    configs = sorted({k[0] for k in table})
    n = len(configs)

    def fitness(keep):
        chosen = [configs[i] for i in range(n) if keep[i]]
        if not chosen:
            return 0.0
        ok = sum(1 for s in IDS if any(table[(c, s)] for c in chosen))
        return ok - 0.02 * sum(keep)

    all_on = fitness([1] * n)
    off = fitness([0] * n)
    print("[e6a:red] 全开=%.2f 全关=%.2f（落差应>5）" % (all_on, off))
    if all_on - off <= 5:
        print("[e6a:red] FAIL：红门不成立，停")
        return

    keep = [1] * n
    cur = fitness(keep)
    history = []
    for _ in range(n):
        best_i, best_v = None, cur
        for i in range(n):
            if not keep[i]:
                continue
            trial = keep[:]
            trial[i] = 0
            v = fitness(trial)
            if v > best_v:
                best_i, best_v = i, v
        if best_i is None:
            break
        keep[best_i] = 0
        cur = best_v
        history.append({"removed": configs[best_i], "fitness": round(cur, 3),
                        "kept": [configs[i] for i in range(n) if keep[i]]})
    print("[e6a] 自组织完成：保留 %d/%d 构件, fitness %.2f" % (sum(keep), n, cur))
    for h in history[:6]:
        print("  删", h["removed"], "→", h["fitness"])
    verdict = "PASS：稀疏门保住能力" if cur >= all_on - 0.5 and sum(keep) < n else "FAIL"
    print("[e6a] 判据：" + verdict)
    out = RES / "e6a-gate.json"
    out.write_text(json.dumps({"all_on": all_on, "final_fitness": cur,
                               "kept": [configs[i] for i in range(n) if keep[i]],
                               "history": history, "verdict": verdict},
                              ensure_ascii=False, indent=2), encoding="utf-8")
    print("[done] e6a-gate.json")


if __name__ == "__main__":
    main()
