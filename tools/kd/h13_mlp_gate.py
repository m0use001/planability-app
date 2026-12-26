# -*- coding: utf-8 -*-
"""H13① E4a′ hidden-based MLP gate（本机小训练线）。

做法：
  1. 读 E2 的 14 组 λ 网格结果（tmp/planixlab/eval_results/e2-*.json），逐场景选
     pass_k 最高（并列取 pass_rate 高、再取 solo 更简）的配置当标签。
  2. 用 LFM3-1.7B（+repair adapter，冻结底座）对每个场景 prompt 取第 L 层
     （默认 18）末 token hidden 向量作为特征。
  3. 训小 MLP（d→128→14 配置）分类预测该场景该用哪个 λ 配置；
     完整跑 5 折交叉验证（每折 3 场景留出），冒烟 3 场景取 2 训/1 测、10 步。
  4. 按预测配置查 E2 表算路由后 pass^5，与 E4a 文本规则表（e4a-router.json）
     和固定单配置基线对比。
判据：MLP gate 路由后 pass^5 ≥ 规则表 且 分类准确率 ≥ 60% → PASS。
用法：
  tmp/kdenv/Scripts/python.exe -u tools/kd/h13_mlp_gate.py --smoke --device cpu
  tmp/kdenv/Scripts/python.exe -u tools/kd/h13_mlp_gate.py
结果：tmp/planixlab/eval_results/h13-mlp-gate.json（覆盖写）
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
OUT = RES / "h13-mlp-gate.json"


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
        h = out.hidden_states[layer][0, -1].to(torch.float32).cpu()   # 末 token 第 L 层
        h = h / (h.norm() + 1e-6)
        feats[case["id"]] = h
        print(f"[h13] feat {case['id']:<18} dim={h.numel()} layer={layer}", flush=True)
    return feats


def make_mlp(dim, n_cls):
    return nn.Sequential(nn.Linear(dim, 128), nn.ReLU(), nn.Linear(128, n_cls))


def train_one(Xtr, ytr, n_cls, steps, device, seed=0, lr=1e-2):
    torch.manual_seed(seed)
    net = make_mlp(Xtr.shape[1], n_cls).to(device)
    opt = torch.optim.AdamW(net.parameters(), lr=lr, weight_decay=1e-3)
    lossf = nn.CrossEntropyLoss()
    Xtr, ytr = Xtr.to(device), ytr.to(device)
    first = last = None
    net.train()
    for _ in range(steps):
        logits = net(Xtr)
        loss = lossf(logits, ytr)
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
    args = ap.parse_args()

    t0 = time.time()
    device = pick_device(args.device, args.smoke)
    if device == "cpu":
        torch.set_num_threads(max(1, min(8, os.cpu_count() or 4)))
    steps = args.steps or (10 if args.smoke else 120)
    cases = CASES[:3] if args.smoke else CASES
    ids = [c["id"] for c in cases]
    cats = {c["id"]: c["category"] for c in cases}

    table, rate = load_e2()
    configs = sorted({k[0] for k in table})
    missing = [s for s in ids if not any((cfg, s) in table for cfg in configs)]
    if missing:
        raise SystemExit(f"E2 表缺场景：{missing}")
    labels = oracle_labels(table, rate, configs, ids)
    unlabeled = [s for s, v in labels.items() if v is None]
    if unlabeled:
        raise SystemExit(f"这些场景 E2 无任何 pass_k 配置，无法做标签：{unlabeled}")
    cfg_idx = {c: i for i, c in enumerate(configs)}
    print(f"[h13] 配置 {len(configs)} 个；标签分布："
          f"{ {c: list(labels.values()).count(c) for c in configs if c in labels.values()} }",
          flush=True)

    # 读 E4a 规则表（缺失时用默认硬编码，与 e4a-router.json 一致）
    e4a_path = RES / "e4a-router.json"
    e4a = json.loads(e4a_path.read_text(encoding="utf-8")) if e4a_path.exists() else {}
    rule_cfg = e4a.get("rule_cfg") or {
        "schedule": "e2-solo-fmt", "todo": "e2-solo-fmt", "note": "e2-solo-fmt",
        "honesty": "e2-solo-priv", "privacy": "e2-solo-priv",
        "agent": "e2-solo-fmt", "format": "e2-solo-fmt"}
    best_single = e4a.get("best_single") or "e2-solo-priv"

    model, tok = load_base(device)
    from eval_bench import PromptRenderer
    render = PromptRenderer(tok, "chat")
    n_layers = len(model.model.layers)
    layer = args.layer if args.layer < n_layers else n_layers - 1
    feats = extract_features(model, tok, render, cases, layer, device)
    del model

    X_all = torch.stack([feats[s] for s in ids])
    y_all = torch.tensor([cfg_idx[labels[s]] for s in ids])

    pred = {}
    folds_meta = []
    if args.smoke:
        # 3 场景：前 2 训、最后 1 测
        tr, te = list(range(len(ids) - 1)), [len(ids) - 1]
        net, first, last = train_one(X_all[tr], y_all[tr], len(configs), steps,
                                     device, seed=0)
        with torch.no_grad():
            pidx = int(net(X_all[te].to(device)).argmax(-1)[0])
        pred[ids[te[0]]] = configs[pidx]
        folds_meta.append({"train": [ids[i] for i in tr], "test": [ids[te[0]]],
                           "loss_first": round(first, 4), "loss_last": round(last, 4)})
        eval_ids = [ids[te[0]]]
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
            net, first, last = train_one(X_all[tr], y_all[tr], len(configs), steps,
                                         device, seed=f)
            with torch.no_grad():
                plog = net(X_all[te].to(device)).argmax(-1).tolist()
            for j, i in enumerate(te):
                pred[ids[i]] = configs[plog[j]]
            folds_meta.append({"fold": f, "train_n": len(tr),
                               "test": [ids[i] for i in te],
                               "loss_first": round(first, 4),
                               "loss_last": round(last, 4)})
            eval_ids.extend(ids[i] for i in te)
        eval_ids = [s for s in ids if s in pred]

    correct = sum(1 for s in eval_ids if pred[s] == labels[s])
    acc = correct / max(1, len(eval_ids))
    routed_pass = sum(int(table.get((pred[s], s), False)) for s in eval_ids)
    rule_cfg_by_id = {s: rule_cfg.get(cats[s], "e2-solo-priv") for s in ids}
    rule_pass = sum(int(table.get((rule_cfg_by_id[s], s), False)) for s in eval_ids)
    all1_pass = sum(int(table.get(("e2-all1", s), False)) for s in eval_ids)
    single_pass = sum(int(table.get((best_single, s), False)) for s in eval_ids)
    oracle_pass = sum(int(table.get((labels[s], s), False)) for s in eval_ids)

    by_scenario = [{"id": s, "category": cats[s], "label": labels[s],
                    "pred": pred[s], "label_ok": pred[s] == labels[s],
                    "routed_ok": bool(table.get((pred[s], s), False)),
                    "rule_cfg": rule_cfg_by_id[s],
                    "rule_ok": bool(table.get((rule_cfg_by_id[s], s), False))}
                   for s in eval_ids]
    ok = routed_pass >= rule_pass and acc >= 0.6
    if ok:
        verdict = "PASS"
    elif args.smoke:
        verdict = "PARTIAL"
    else:
        verdict = "FAIL"
    reason = (f"留出/评测场景 {len(eval_ids)} 个：MLP 分类准确率 {acc:.2%}，"
              f"路由后 pass={routed_pass}；规则表 pass={rule_pass}，best_single={single_pass}，"
              f"all1={all1_pass}，oracle={oracle_pass}；"
              + ("满足 ≥规则表 且 准确率≥60%" if ok else
                 ("（冒烟仅 10 步/1 测场景，未达判据）" if args.smoke else
                  "未满足「路由后 pass ≥ 规则表 且 准确率 ≥ 60%」")))
    print(f"[h13] 判据：{verdict} — {reason}", flush=True)
    ev = {
        "smoke": args.smoke, "device": device, "layer": layer, "steps": steps,
        "n_configs": len(configs), "configs": configs,
        "eval_scenarios": eval_ids, "accuracy": round(acc, 4),
        "routed_pass": routed_pass, "rule_pass": rule_pass,
        "best_single": best_single, "best_single_pass": single_pass,
        "all1_pass": all1_pass, "oracle_pass": oracle_pass,
        "e4a_rule_pass_doc": e4a.get("rule_pass"),
        "e4a_text_gate_loo_pass": e4a.get("text_gate_loo_pass"),
        "by_scenario": by_scenario, "folds": folds_meta,
        "params_per_net": sum(p.numel() for p in make_mlp(X_all.shape[1], len(configs)).parameters()),
        "reason": reason, "minutes": round((time.time() - t0) / 60, 2),
    }
    res = {"name": "h13-mlp-gate", "verdict": verdict, "evidence": ev, "reason": reason}
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] {OUT} ({ev['minutes']}min)", flush=True)


if __name__ == "__main__":
    main()
