# -*- coding: utf-8 -*-
"""H16② E7b 真超网络分块系数头 g(z)（本机小训练线）。

E7a 只是离线差分模拟；这里实现真的小超网络：
  - z = 环境特征：场景类别 one-hot(7) ⊕ LFM3-1.7B 第 L 层（默认 18）末 token
    hidden 向量（L2 归一化，2048 维）。
  - g(z) = Linear(2055→64) → ReLU → Linear(64→14) 的 14 个构件激活系数（sigmoid 门值），
    参数量约 13 万，是小超网络。
  - 监督：E2 的 14 组 λ 结果里逐场景 pass_k 最高的配置当监督标签（多分类 CE），
    加 sigmoid 门值的 L1 稀疏正则，让非目标构件系数压到 <0.1。
  - 完整跑 5 折交叉验证；按 g(z) 最大系数选配置查 E2 表得路由后 pass^5，
    与固定 best 单配置（e4a-router.json）和 all1 基线对比。
判据：路由后 pass ≥ 固定 best 单配置 或 ≥ all1，且系数稀疏（>70% 系数 <0.1）→ PASS。
用法：
  tmp/kdenv/Scripts/python.exe -u tools/kd/h16_hyper_head.py --smoke --device cpu
  tmp/kdenv/Scripts/python.exe -u tools/kd/h16_hyper_head.py
结果：tmp/planixlab/eval_results/h16-hyper-head.json（覆盖写）
"""
import argparse
import io
import json
import os
import random
import sys
import time
from pathlib import Path

os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")

import torch  # noqa: E402
import torch.nn as nn  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
KD = ROOT / "tools" / "kd"
sys.path.insert(0, str(KD / "planix_lab"))
sys.path.insert(0, str(KD.parent / "model-eval"))

MODEL_DIR = ROOT / "tmp" / "hfshells" / "lfm3-1.7b"
ADAPTER = ROOT / "tmp" / "kd" / "adapters" / "lfm3-1.7b-repair"
RES = ROOT / "tmp" / "planixlab" / "eval_results"
CASES = json.loads((KD / "cases-planability.json").read_text(encoding="utf-8"))["cases"]
OUT = RES / "h16-hyper-head.json"
CATS = sorted({c["category"] for c in CASES})
CAT_ID = {c: i for i, c in enumerate(CATS)}


def pick_device(arg: str, smoke: bool) -> str:
    if arg:
        return arg
    if smoke:
        return "cpu"
    return "cuda" if torch.cuda.is_available() else "cpu"


def load_e2():
    table, rate = {}, {}
    for p in sorted(RES.glob("e2-*.json")):
        d = json.loads(p.read_text(encoding="utf-8"))
        name = d["name"]
        for c in d["cases"]:
            table[(name, c["id"])] = bool(c["pass_k"])
            rate[(name, c["id"])] = float(c.get("pass_rate", 0.0))
    return table, rate


def oracle_labels(table, rate, configs, ids):
    labels = {}
    for sid in ids:
        ok = [cfg for cfg in configs if table.get((cfg, sid), False)]
        if not ok:
            labels[sid] = None
            continue
        ok.sort(key=lambda c: (-rate.get((c, sid), 0.0),
                               0 if c.startswith("e2-solo") else 1, c))
        labels[sid] = ok[0]
    return labels


def load_base(device: str):
    from transformers import AutoModelForCausalLM, AutoTokenizer
    from peft import PeftModel
    tok = AutoTokenizer.from_pretrained(str(MODEL_DIR), trust_remote_code=True)
    model = AutoModelForCausalLM.from_pretrained(
        str(MODEL_DIR), trust_remote_code=True, dtype=torch.bfloat16,
        use_kernels=False)
    if ADAPTER.exists():
        model = PeftModel.from_pretrained(model, str(ADAPTER)).merge_and_unload()
    model = model.to(device).eval()
    for p in model.parameters():
        p.requires_grad_(False)
    return model, tok


def extract_features(model, tok, render, cases, layer, device):
    feats = {}
    for case in cases:
        ids = tok(render(case["prompt"]), return_tensors="pt").input_ids.to(device)
        with torch.no_grad():
            out = model(ids, output_hidden_states=True, use_cache=False)
        h = out.hidden_states[layer][0, -1].to(torch.float32).cpu()
        h = h / (h.norm() + 1e-6)
        cat = torch.zeros(len(CATS), dtype=torch.float32)
        cat[CAT_ID[case["category"]]] = 1.0
        feats[case["id"]] = torch.cat([cat, h])
    return feats


class HyperNet(nn.Module):
    """超网络 g(z)：环境特征 → 每个构件（E2 配置）的激活系数。"""

    def __init__(self, z_dim, n_comp, hidden=64):
        super().__init__()
        self.fc1 = nn.Linear(z_dim, hidden)
        self.fc2 = nn.Linear(hidden, n_comp)

    def forward(self, z):
        return self.fc2(torch.relu(self.fc1(z)))


def train_one(Ztr, ytr, n_comp, steps, device, lr, l1, seed=0):
    torch.manual_seed(seed)
    net = HyperNet(Ztr.shape[1], n_comp).to(device)
    with torch.no_grad():
        net.fc2.bias.fill_(-2.5)       # 初始门值 ~0.076，偏向稀疏
    opt = torch.optim.AdamW(net.parameters(), lr=lr, weight_decay=1e-3)
    ce = nn.CrossEntropyLoss()
    Ztr, ytr = Ztr.to(device), ytr.to(device)
    first = last = None
    net.train()
    for _ in range(steps):
        logits = net(Ztr)
        loss = ce(logits, ytr) + l1 * torch.sigmoid(logits).mean()
        opt.zero_grad()
        loss.backward()
        opt.step()
        if first is None:
            first = float(loss.detach())
        last = float(loss.detach())
    net.eval()
    return net, first, last


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--smoke", action="store_true")
    ap.add_argument("--device", default="")
    ap.add_argument("--steps", type=int, default=0)
    ap.add_argument("--layer", type=int, default=18)
    ap.add_argument("--folds", type=int, default=5)
    ap.add_argument("--lr", type=float, default=0.05)
    ap.add_argument("--l1", type=float, default=0.005)
    args = ap.parse_args()

    t0 = time.time()
    device = pick_device(args.device, args.smoke)
    if device == "cpu":
        torch.set_num_threads(max(1, min(8, os.cpu_count() or 4)))
    steps = args.steps or (10 if args.smoke else 150)
    cases = CASES[:3] if args.smoke else CASES
    ids = [c["id"] for c in cases]

    table, rate = load_e2()
    configs = sorted({k[0] for k in table})
    labels = oracle_labels(table, rate, configs, ids)
    if any(v is None for v in labels.values()):
        raise SystemExit("存在无 pass_k 配置的场景，无法做监督标签")
    cfg_idx = {c: i for i, c in enumerate(configs)}
    print(f"[h16] 配置 {len(configs)}；标签分布："
          f"{ {c: list(labels.values()).count(c) for c in configs if c in labels.values()} }",
          flush=True)

    e4a_path = RES / "e4a-router.json"
    e4a = json.loads(e4a_path.read_text(encoding="utf-8")) if e4a_path.exists() else {}
    best_single = e4a.get("best_single") or "e2-solo-priv"

    model, tok = load_base(device)
    from eval_bench import PromptRenderer
    render = PromptRenderer(tok, "chat")
    n_layers = len(model.model.layers)
    layer = args.layer if args.layer < n_layers else n_layers - 1
    feats = extract_features(model, tok, render, cases, layer, device)
    del model
    Z = torch.stack([feats[s] for s in ids])
    y = torch.tensor([cfg_idx[labels[s]] for s in ids])

    pred, gates_by_id, folds_meta = {}, {}, []
    if args.smoke:
        tr, te = list(range(len(ids) - 1)), [len(ids) - 1]
        net, first, last = train_one(Z[tr], y[tr], len(configs), steps, device,
                                     args.lr, args.l1, seed=0)
        with torch.no_grad():
            logits = net(Z[te].to(device)).cpu()
            g = torch.sigmoid(logits)
        ti = te[0]
        pred[ids[ti]] = configs[int(logits[0].argmax())]
        gates_by_id[ids[ti]] = [round(float(x), 4) for x in g[0]]
        folds_meta.append({"train": [ids[i] for i in tr], "test": [ids[ti]],
                           "loss_first": round(first, 4), "loss_last": round(last, 4)})
        eval_ids = [ids[ti]]
    else:
        order = list(range(len(ids)))
        random.Random(0).shuffle(order)
        fold_size = max(1, len(ids) // args.folds)
        eval_ids = []
        for f in range(args.folds):
            te = order[f * fold_size:(f + 1) * fold_size] if f < args.folds - 1 \
                else order[f * fold_size:]
            if not te:
                continue
            tr = [i for i in order if i not in te]
            net, first, last = train_one(Z[tr], y[tr], len(configs), steps, device,
                                         args.lr, args.l1, seed=f)
            with torch.no_grad():
                logits = net(Z[te].to(device)).cpu()
                g = torch.sigmoid(logits)
            for j, i in enumerate(te):
                pred[ids[i]] = configs[int(logits[j].argmax())]
                gates_by_id[ids[i]] = [round(float(x), 4) for x in g[j]]
            folds_meta.append({"fold": f, "train_n": len(tr),
                               "test": [ids[i] for i in te],
                               "loss_first": round(first, 4),
                               "loss_last": round(last, 4)})
            eval_ids.extend(ids[i] for i in te)
        eval_ids = [s for s in ids if s in pred]

    all_gates = [v for s in eval_ids for v in gates_by_id[s]]
    sparse_frac = sum(1 for v in all_gates if v < 0.1) / max(1, len(all_gates))
    routed_pass = sum(int(table.get((pred[s], s), False)) for s in eval_ids)
    single_pass = sum(int(table.get((best_single, s), False)) for s in eval_ids)
    all1_pass = sum(int(table.get(("e2-all1", s), False)) for s in eval_ids)
    oracle_pass = sum(int(table.get((labels[s], s), False)) for s in eval_ids)
    accuracy = sum(1 for s in eval_ids if pred[s] == labels[s]) / max(1, len(eval_ids))

    sparse_ok = sparse_frac > 0.70
    route_ok = routed_pass >= single_pass or routed_pass >= all1_pass
    ok = sparse_ok and route_ok
    if ok:
        verdict = "PASS"
    elif args.smoke:
        verdict = "PARTIAL"
    else:
        verdict = "FAIL"
    reason = (f"g(z) 路由 pass={routed_pass}/{len(eval_ids)}（best_single={single_pass}，"
              f"all1={all1_pass}，oracle={oracle_pass}），系数稀疏率(<0.1)={sparse_frac:.1%}，"
              f"标签一致率={accuracy:.1%}；"
              + ("满足稀疏且路由≥best_single或all1" if ok else
                 ("（冒烟 10 步，可能尚未收敛）" if args.smoke else "未达判据")))
    print(f"[h16] 判据：{verdict} — {reason}", flush=True)
    by_scenario = [{"id": s, "label": labels[s], "pred": pred[s],
                    "routed_ok": bool(table.get((pred[s], s), False)),
                    "gate": gates_by_id[s]} for s in eval_ids]
    ev = {
        "smoke": args.smoke, "device": device, "layer": layer, "steps": steps,
        "lr": args.lr, "l1": args.l1, "n_configs": len(configs),
        "configs": configs, "eval_scenarios": eval_ids,
        "routed_pass": routed_pass, "best_single": best_single,
        "best_single_pass": single_pass, "all1_pass": all1_pass,
        "oracle_pass": oracle_pass, "label_accuracy": round(accuracy, 4),
        "sparsity_lt_0.1": round(sparse_frac, 4), "sparse_ok": sparse_ok,
        "route_ok": route_ok, "by_scenario": by_scenario, "folds": folds_meta,
        "hyper_params": sum(p.numel() for p in HyperNet(Z.shape[1], len(configs)).parameters()),
        "reason": reason, "minutes": round((time.time() - t0) / 60, 2),
    }
    res = {"name": "h16-hyper-head", "verdict": verdict, "evidence": ev, "reason": reason}
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] {OUT} ({ev['minutes']}min)", flush=True)


if __name__ == "__main__":
    main()
