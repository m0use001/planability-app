# -*- coding: utf-8 -*-
"""H3③ CALM 式轻量 exit head + 深度–准确率 Pareto 表（本机 GPU 小训练线）。

做法：
  1. 复用 b1_early_exit.py 的底座加载（LFM3-1.7B + repair adapter，bf16，冻结底座）。
  2. 对 15 场景贪心生成答案，teacher-forcing 抓各深度（默认 6/9/12/15/18/21/24）hidden。
  3. 每个中间深度 k 训一个轻量 exit head（2 层 MLP，输入第 k 层 hidden，输出
     「第 k 层经 frozen norm+lm_head 的预测是否已与全深度一致」的二级判据），只训 head。
  4. 按场景划分训练/留出（默认留出最后 3 个场景，冒烟 3 场景留 1 个），
     在留出集上统计各退出深度档的准确率与平均使用层数 → 深度–准确率 Pareto 表。
判据：存在某中间深度档（层数 ≤ 75% 总层数）使准确率 ≥ 全深度−10% 且平均使用层数 ≤ 75%。
用法：
  tmp/kdenv/Scripts/python.exe -u tools/kd/h3_exit_head.py --smoke --device cpu
  tmp/kdenv/Scripts/python.exe -u tools/kd/h3_exit_head.py            # 完整跑（GPU）
结果：tmp/planixlab/eval_results/h3-exit-head.json（覆盖写）
"""
import argparse
import io
import json
import os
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
CASES = json.loads((KD / "cases-planability.json").read_text(encoding="utf-8"))["cases"]
OUT = ROOT / "tmp" / "planixlab" / "eval_results" / "h3-exit-head.json"
ALL_DEPTHS = [6, 9, 12, 15, 18, 21]


def pick_device(arg: str, smoke: bool) -> str:
    if arg:
        return arg
    if smoke:
        return "cpu"          # 冒烟默认不抢 GPU
    return "cuda" if torch.cuda.is_available() else "cpu"


def load_base(device: str):
    from transformers import AutoModelForCausalLM, AutoTokenizer
    from peft import PeftModel
    tok = AutoTokenizer.from_pretrained(str(MODEL_DIR), trust_remote_code=True)
    model = AutoModelForCausalLM.from_pretrained(
        str(MODEL_DIR), trust_remote_code=True, dtype=torch.bfloat16,
        use_kernels=False)
    if ADAPTER.exists():
        model = PeftModel.from_pretrained(model, str(ADAPTER)).merge_and_unload()
    else:
        print(f"[h3] 提示：adapter 不存在，用裸底座 {ADAPTER}", flush=True)
    model = model.to(device).eval()
    for p in model.parameters():
        p.requires_grad_(False)
    return model, tok


def extract_cases(model, tok, render, cases, depths, device, max_new):
    inner = model.model
    lm_head = model.lm_head
    norm = getattr(inner, "embedding_norm", None)
    n_layers = len(inner.layers)
    eos_ids = set()
    for src in (getattr(model, "generation_config", None), tok):
        e = getattr(src, "eos_token_id", None)
        if isinstance(e, int):
            eos_ids.add(e)
        elif isinstance(e, (list, tuple)):
            eos_ids.update(x for x in e if isinstance(x, int))
    rows = []
    for case in cases:
        # PromptRenderer 已含 BOS，add_special_tokens=False 避免双 BOS；
        # LFM3 上 model.generate 会退化复读（实测），改自写贪心（同 eval_bench.gen）
        ids = tok(render(case["prompt"]), return_tensors="pt",
                  add_special_tokens=False).input_ids
        cap = min(case.get("max_tokens", 384), max_new)
        past, cur, out_ids = None, ids.to(device), []
        with torch.no_grad():
            for _ in range(cap):
                o = model(input_ids=cur, past_key_values=past, use_cache=True)
                past = o.past_key_values
                nxt = o.logits[:, -1, :].argmax(-1, keepdim=True)
                tid = int(nxt.item())
                out_ids.append(tid)
                cur = nxt
                if tid in eos_ids:
                    break
        ans = torch.tensor(out_ids, dtype=torch.long, device=device)
        if ans.numel() == 0:
            print(f"[h3] 跳过 {case['id']}：生成答案为空", flush=True)
            continue
        full = torch.cat([ids[0].to(device), ans]).unsqueeze(0)
        with torch.no_grad():
            hs = model(full, output_hidden_states=True, use_cache=False).hidden_states
        P = full.shape[1] - ans.shape[0]
        n_ans = ans.shape[0]
        pos = torch.arange(P - 1, P + n_ans - 1, device=device)
        target = full[0, P:P + n_ans].cpu()
        with torch.no_grad():
            lg = lm_head(hs[n_layers][0, pos])
            pred_full = lg.argmax(-1).cpu()
        row = {"id": case["id"], "category": case["category"],
               "target": target.tolist(), "pred_full": pred_full.tolist(),
               "depths": {}}
        for k in depths:
            h = hs[k][0, pos].to(torch.float32).cpu()       # 第 k 层输出（pre-norm）
            h_dev = hs[k][0, pos]
            preds = []
            with torch.no_grad():
                for st in range(0, n_ans, 32):
                    x = norm(h_dev[st:st + 32]) if norm is not None else h_dev[st:st + 32]
                    preds.append(lm_head(x).argmax(-1).cpu())
            pred_k = torch.cat(preds)
            row["depths"][str(k)] = {
                "hidden": h, "pred": pred_k.tolist(),
                "agree": int((pred_k == pred_full).sum()),
            }
        rows.append(row)
        full_ok = int((pred_full == target).sum())
        print(f"[h3] {case['id']:<18} ans={n_ans:<3} full_agree={full_ok}/{n_ans} "
              f"d18={row['depths'].get('18', {}).get('agree', '-')}/{n_ans}", flush=True)
    return rows, n_layers


def make_head(dim):
    return nn.Sequential(nn.Linear(dim, 64), nn.ReLU(), nn.Linear(64, 1))


def train_heads(rows, train_ids, depths, steps, device):
    heads = {}
    losses = {}
    for k in depths:
        X = torch.cat([r["depths"][str(k)]["hidden"] for r in rows if r["id"] in train_ids], 0)
        y = []
        for r in rows:
            if r["id"] in train_ids:
                p_full = r["pred_full"]
                y.extend([1.0 if p == f else 0.0
                          for p, f in zip(r["depths"][str(k)]["pred"], p_full)])
        y = torch.tensor(y, dtype=torch.float32)
        head = make_head(X.shape[1]).to(device)
        opt = torch.optim.AdamW(head.parameters(), lr=1e-3)
        lossf = nn.BCEWithLogitsLoss()
        first = last = None
        for step in range(steps):
            if X.shape[0] > 1024:
                idx = torch.randint(0, X.shape[0], (512,))
                xb, yb = X[idx].to(device), y[idx].to(device)
            else:
                xb, yb = X.to(device), y.to(device)
            logits = head(xb).squeeze(-1)
            loss = lossf(logits, yb)
            opt.zero_grad()
            loss.backward()
            opt.step()
            if first is None:
                first = float(loss.detach())
            last = float(loss.detach())
        heads[k] = head.eval()
        losses[str(k)] = {"first": round(first, 4), "last": round(last, 4),
                          "n_train": int(X.shape[0]), "pos_rate": round(float(y.mean()), 3)}
        print(f"[h3] head@{k} loss {first:.4f}→{last:.4f} n={X.shape[0]} "
              f"pos_rate={float(y.mean()):.2f}", flush=True)
    return heads, losses


def evaluate(rows, hold_ids, depths, heads, n_layers, device, thresholds):
    hold = [r for r in rows if r["id"] in hold_ids]
    if not hold:
        raise RuntimeError("留出集为空，无法评测")
    n_pos = sum(len(r["pred_full"]) for r in hold)
    full_acc = sum(sum(1 for p, t in zip(r["pred_full"], r["target"]) if p == t)
                   for r in hold) / n_pos
    pareto = []
    for tier_idx, k in enumerate(depths):
        sub_depths = depths[:tier_idx + 1]
        raw_ok = 0
        for r in hold:
            for p, t in zip(r["depths"][str(k)]["pred"], r["target"]):
                raw_ok += int(p == t)
        row = {"depth": k, "depth_ratio": round(k / n_layers, 3),
               "raw_lens_acc": round(raw_ok / n_pos, 4), "policies": []}
        for thr in thresholds:
            ok, depth_sum, exited = 0, 0, 0
            for r in hold:
                for j in range(len(r["pred_full"])):
                    used, used_d = r["pred_full"][j], n_layers
                    for d in sub_depths:
                        with torch.no_grad():
                            x = r["depths"][str(d)]["hidden"][j].unsqueeze(0).to(device)
                            prob = float(torch.sigmoid(heads[d](x)).reshape(-1)[0])
                        if prob >= thr:
                            used = r["depths"][str(d)]["pred"][j]
                            used_d = d
                            exited += 1
                            break
                    ok += int(used == r["target"][j])
                    depth_sum += used_d
            pol = {"threshold": thr, "acc": round(ok / n_pos, 4),
                   "eff_depth": round(depth_sum / n_pos, 2),
                   "eff_depth_ratio": round(depth_sum / n_pos / n_layers, 3),
                   "exit_rate": round(exited / n_pos, 3)}
            row["policies"].append(pol)
        pareto.append(row)
        print(f"[h3] 深度 {k:>2} ({k/n_layers:.0%}) raw_acc={row['raw_lens_acc']:.3f} " +
              " ".join(f"thr{p['threshold']}:acc={p['acc']:.3f}/d={p['eff_depth']:.1f}"
                       for p in row["policies"]), flush=True)
    return {"full_depth_acc": round(full_acc, 4), "n_positions": n_pos,
            "pareto": pareto}


def decide(ev, n_layers):
    limit = 0.75
    for row in ev["pareto"]:
        if row["depth_ratio"] > limit:
            continue
        for p in row["policies"]:
            if p["acc"] >= ev["full_depth_acc"] - 0.10 and p["eff_depth_ratio"] <= limit:
                return True, {"depth": row["depth"], "threshold": p["threshold"],
                              "acc": p["acc"], "eff_depth": p["eff_depth"],
                              "full_depth_acc": ev["full_depth_acc"]}
    return False, None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--smoke", action="store_true", help="3 场景 / 10 步 / 默认 CPU")
    ap.add_argument("--device", default="", help="cpu / cuda / 留空自动")
    ap.add_argument("--steps", type=int, default=0, help="每个 head 训练步数（默认完整 200，冒烟 10）")
    ap.add_argument("--max-new", type=int, default=0, help="生成答案 token 上限（默认完整 256，冒烟 16）")
    ap.add_argument("--depths", type=int, nargs="+", default=ALL_DEPTHS)
    ap.add_argument("--held-out", type=int, default=3)
    args = ap.parse_args()

    t0 = time.time()
    device = pick_device(args.device, args.smoke)
    if device == "cpu":
        torch.set_num_threads(max(1, min(8, os.cpu_count() or 4)))
    steps = args.steps or (10 if args.smoke else 200)
    max_new = args.max_new or (16 if args.smoke else 256)
    cases = CASES[:3] if args.smoke else CASES
    held_n = 1 if args.smoke else args.held_out

    print(f"[h3] device={device} smoke={args.smoke} cases={len(cases)} "
          f"steps={steps} max_new={max_new}", flush=True)
    model, tok = load_base(device)
    from eval_bench import PromptRenderer
    render = PromptRenderer(tok, "chat")
    n_layers = len(model.model.layers)
    depths = sorted(d for d in args.depths if 0 < d < n_layers)
    if not depths:
        raise SystemExit("没有合法中间深度")
    rows, n_layers = extract_cases(model, tok, render, cases, depths, device, max_new)
    if len(rows) < 2:
        raise SystemExit("有效场景太少（<2），无法划分训练/留出")
    hold_ids = {r["id"] for r in rows[-held_n:]}
    train_ids = {r["id"] for r in rows} - hold_ids
    print(f"[h3] 训练场景 {len(train_ids)}，留出 {sorted(hold_ids)}", flush=True)

    heads, losses = train_heads(rows, train_ids, depths, steps, device)
    ev = evaluate(rows, hold_ids, depths, heads, n_layers, device, [0.5, 0.7, 0.85])
    ok, witness = decide(ev, n_layers)
    n_params = sum(p.numel() for h in heads.values() for p in h.parameters())
    if ok:
        verdict = "PASS"
    elif args.smoke:
        verdict = "PARTIAL"
    else:
        verdict = "FAIL"
    reason = (f"深度 {witness['depth']} 档（阈值 {witness['threshold']}）留出准确率 "
              f"{witness['acc']} ≥ 全深度 {ev['full_depth_acc']}−0.10 且平均层数 "
              f"{witness['eff_depth']} ≤ 75%×{n_layers}") if ok else (
        f"无中间深度档满足 准确率≥全深度({ev['full_depth_acc']})−0.10 且 平均层数≤75%；"
        + ("（冒烟样本/步数有限，仅验证流水线）" if args.smoke else ""))
    print(f"[h3] 判据：{verdict} — {reason}", flush=True)
    ev.update({
        "smoke": args.smoke, "device": device, "n_layers": n_layers,
        "depths": depths, "steps": steps, "max_new": max_new,
        "train_cases": sorted(train_ids), "held_out_cases": sorted(hold_ids),
        "head_train_loss": losses, "head_params_total": n_params,
        "witness": witness, "reason": reason,
        "minutes": round((time.time() - t0) / 60, 2),
    })
    res = {"name": "h3-exit-head", "verdict": verdict, "evidence": ev,
           "pareto": ev["pareto"], "reason": reason}
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] {OUT} ({ev['minutes']}min)", flush=True)


if __name__ == "__main__":
    main()
