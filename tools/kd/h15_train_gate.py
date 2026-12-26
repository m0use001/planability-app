# -*- coding: utf-8 -*-
"""H15② E6a 真训练门（本机小训练线，CPU 即可，秒级）。

在 E6a 离线枚举（14→2 构件）基础上，把「每构件一个可学习门」升级为**梯度训练**：
  - 门网络：类别 one-hot(7) → Linear(32) → ReLU → Linear(14)，再 sigmoid 得每构件门值
    （14*32+32 + 32*14+14 = 672 个可学习参数，属「几百」级别）。
  - 平滑奖励：每个场景的覆盖度用 1 - exp(-α·Σ_c g_sc·pass_k[c,s]) 近似并集覆盖，
    减去 β·mean_s Σ_c g_sc（β=0.02，与 E6a fitness 的保留率惩罚一致），
    反向传播训练门（底座冻结；数据为 E2 的 15 场景 pass_k 表）。
  - 训练后按阈值（0.3/0.5/0.7/0.9）取硬选构件子集（任一类别门值 > 阈值即保留），
    用 E6a 的精确 fitness = 覆盖场景数 − 0.02·构件数 选最优子集。
判据：真训练门选出的子集 fitness ≥ E6a 离线最优（e6a-gate.json）且构件数 ≤ 离线最优。
用法：
  tmp/kdenv/Scripts/python.exe -u tools/kd/h15_train_gate.py --smoke
  tmp/kdenv/Scripts/python.exe -u tools/kd/h15_train_gate.py
结果：tmp/planixlab/eval_results/h15-train-gate.json（覆盖写）
"""
import argparse
import io
import json
import sys
import time
from pathlib import Path

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")

import torch  # noqa: E402
import torch.nn as nn  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
KD = ROOT / "tools" / "kd"
RES = ROOT / "tmp" / "planixlab" / "eval_results"
CASES = json.loads((KD / "cases-planability.json").read_text(encoding="utf-8"))["cases"]
IDS = [c["id"] for c in CASES]
CATS = sorted({c["category"] for c in CASES})
CAT_ID = {c: i for i, c in enumerate(CATS)}
OUT = RES / "h15-train-gate.json"


def load_table():
    table = {}
    for p in sorted(RES.glob("e2-*.json")):
        d = json.loads(p.read_text(encoding="utf-8"))
        for c in d["cases"]:
            table[(d["name"], c["id"])] = bool(c["pass_k"])
    return table


class GateNet(nn.Module):
    """类别条件门网络：输出每构件门值 logits。参数量 = 672。"""

    def __init__(self, n_cat, n_comp, hidden=32):
        super().__init__()
        self.fc1 = nn.Linear(n_cat, hidden)
        self.fc2 = nn.Linear(hidden, n_comp)

    def forward(self, cat_idx):
        x = torch.nn.functional.one_hot(cat_idx, len(CATS)).float()
        return self.fc2(torch.relu(self.fc1(x)))


def true_fitness(P, keep):
    keep = [i for i, x in enumerate(keep) if x]
    if not keep:
        return 0.0, 0, []
    covered = int((P[:, keep].sum(1) > 0).sum())
    return covered - 0.02 * len(keep), covered, keep


def train_gate(P, n_comp, steps, seed, alpha=6.0, lr=0.1):
    torch.manual_seed(seed)
    net = GateNet(len(CATS), n_comp)
    opt = torch.optim.Adam(net.parameters(), lr=lr)
    cat_idx = torch.tensor([CAT_ID[c["category"]] for c in CASES])
    first_loss = last_loss = None
    grad_norm = 0.0
    for step in range(steps):
        g = torch.sigmoid(net(cat_idx))          # [S, C]
        load = (g * P).sum(1)                    # 每场景被激活构件覆盖次数
        covered = 1.0 - torch.exp(-alpha * load)  # 平滑并集覆盖
        reward = covered.sum() - 0.02 * g.mean(0).sum()
        loss = -reward
        opt.zero_grad()
        loss.backward()
        if step == 0:
            grad_norm = float(sum(p.grad.norm() ** 2
                                  for p in net.parameters() if p.grad is not None) ** 0.5)
        opt.step()
        if first_loss is None:
            first_loss = float(loss.detach())
        last_loss = float(loss.detach())
    net.eval()
    with torch.no_grad():
        gates = torch.sigmoid(net(cat_idx))
    return net, gates, {
        "seed": seed, "loss_first": round(first_loss, 4),
        "loss_last": round(last_loss, 4),
        "grad_norm_step0": round(grad_norm, 4),
        "grad_ok": grad_norm > 0,
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--smoke", action="store_true")
    ap.add_argument("--steps", type=int, default=0)
    ap.add_argument("--seeds", type=int, default=0)
    ap.add_argument("--alpha", type=float, default=6.0)
    ap.add_argument("--lr", type=float, default=0.1)
    args = ap.parse_args()
    t0 = time.time()
    steps = args.steps or (10 if args.smoke else 600)
    n_seeds = args.seeds or (1 if args.smoke else 3)

    table = load_table()
    configs = sorted({k[0] for k in table})
    if not configs:
        raise SystemExit("找不到 e2-*.json 结果表")
    P = torch.tensor([[1.0 if table.get((cfg, s), False) else 0.0
                       for cfg in configs] for s in IDS])
    e6a_path = RES / "e6a-gate.json"
    e6a = json.loads(e6a_path.read_text(encoding="utf-8")) if e6a_path.exists() else {}
    base_fit = float(e6a.get("final_fitness", 0.0))
    base_kept = e6a.get("kept", [])
    print(f"[h15] 构件 {len(configs)}，场景 {len(IDS)}；E6a 离线基线 fitness="
          f"{base_fit} kept={len(base_kept)} {base_kept}", flush=True)

    best = None
    runs = []
    for seed in range(n_seeds):
        net, gates, meta = train_gate(P, len(configs), steps, seed,
                                      alpha=args.alpha, lr=args.lr)
        mx = gates.max(0).values
        cand = None
        for th in (0.3, 0.5, 0.7, 0.9):
            keep = (mx > th).tolist()
            fit, cov, kept_idx = true_fitness(P, keep)
            item = {"threshold": th, "fitness": round(fit, 3),
                    "covered": cov, "n_kept": len(kept_idx),
                    "kept": [configs[i] for i in kept_idx],
                    "kept_idx": kept_idx}
            if cand is None or (item["fitness"], -item["n_kept"]) > \
                    (cand["fitness"], -cand["n_kept"]):
                cand = item
        meta.update({"max_gates": {configs[i]: round(float(mx[i]), 3)
                                   for i in range(len(configs))},
                     "best": {k: v for k, v in cand.items() if k != "kept_idx"}})
        runs.append(meta)
        print(f"[h15] seed={seed} loss {meta['loss_first']}→{meta['loss_last']} "
              f"grad={meta['grad_norm_step0']} 选出 {cand['n_kept']} 构件 "
              f"fitness={cand['fitness']} cov={cand['covered']} {cand['kept']}", flush=True)
        if best is None or (cand["fitness"], -cand["n_kept"]) > \
                (best["fitness"], -best["n_kept"]):
            best = dict(cand)
            best["seed"] = seed

    params = sum(p.numel() for p in GateNet(len(CATS), len(configs)).parameters())
    ok = (best["fitness"] >= base_fit and best["n_kept"] <= len(base_kept))
    grad_ok = any(r["grad_ok"] for r in runs)
    if not grad_ok:
        raise SystemExit("梯度通路异常：grad_norm=0")
    if ok:
        verdict = "PASS"
    elif args.smoke:
        verdict = "PARTIAL"
    else:
        verdict = "FAIL"
    reason = (f"真训练门选 {best['n_kept']} 构件 {best['kept']}，fitness={best['fitness']}"
              f"（E6a 离线 {base_fit}，{len(base_kept)} 构件），梯度通路正常"
              + ("" if ok else
                 ("；冒烟 10 步未收敛，仅验证梯度通路" if args.smoke else "；未达判据")))
    print(f"[h15] 判据：{verdict} — {reason}", flush=True)
    ev = {
        "smoke": args.smoke, "steps": steps, "seeds": n_seeds,
        "alpha": args.alpha, "lr": args.lr, "gate_params": params,
        "e6a_baseline": {"fitness": base_fit, "n_kept": len(base_kept),
                         "kept": base_kept},
        "best": {k: v for k, v in best.items() if k != "kept_idx"},
        "runs": runs, "grad_path_ok": grad_ok,
        "reason": reason, "seconds": round(time.time() - t0, 2),
    }
    res = {"name": "h15-train-gate", "verdict": verdict, "evidence": ev, "reason": reason}
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] {OUT} ({ev['seconds']}s)", flush=True)


if __name__ == "__main__":
    main()
