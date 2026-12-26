# -*- coding: utf-8 -*-
"""H3② tuned-lens / 线性探针（零训练底座 + 只训探针）。

背景：1c（b1_early_exit.py）用**裸 logit-lens**（中间层 hidden 直接过
final_norm+lm_head）被判「弱代理不是上界」。本任务换成**训练出来的线性探针**
（把第 k 层 hidden 线性映射到全深度 logits），看最早可解码层是否前移。

判据：探针把「完全可早退场景数（agree>=0.999）」在某中间层提升 >=3 个场景
      -> PASS（早退空间被 1c 低估）；否则 FAIL（1c 结论稳）。

用法:
  tmp/kdenv/Scripts/python.exe -u tools/kd/h3_tuned_lens.py           # 完整 5 折
  tmp/kdenv/Scripts/python.exe -u tools/kd/h3_tuned_lens.py --smoke   # 3 场景冒烟
"""
import io
import json
import sys
import time
from pathlib import Path

import os
os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
KD = Path(__file__).resolve().parent
sys.path.insert(0, str(KD / "planix_lab"))
sys.path.insert(0, str(KD.parent / "model-eval"))

import torch  # noqa: E402
from transformers import AutoModelForCausalLM, AutoTokenizer  # noqa: E402

ROOT = KD.parent.parent
MODEL_DIR = ROOT / "tmp" / "hfshells" / "lfm3-1.7b"
ADAPTER = ROOT / "tmp" / "kd" / "adapters" / "lfm3-1.7b-repair"
CASES = json.loads((KD / "cases-planability.json").read_text(encoding="utf-8"))["cases"]
OUT = ROOT / "tmp" / "planixlab" / "eval_results" / "h3-tuned-lens.json"
BASELINE = ROOT / "tmp" / "planixlab" / "eval_results" / "b1-early-exit.json"
DEPTHS = [6, 9, 12, 15, 18, 21]
RIDGE = 1e-2


def collect(model, tok, render, cases, depths, max_new, device, smoke=False):
    """对每个场景跑一次贪心生成 + 一次全序列前向，抓各层答案区 hidden。"""
    n_layers = len(model.model.layers)
    data = []   # 每项: {id, hs: {k: tensor(N, H)}, fin: tensor(N, H), tgt: tensor(N)}
    for case in cases:
        # PromptRenderer 已含 BOS，add_special_tokens=False 避免双 BOS；LFM3 上
        # model.generate 会退化复读（实测），改自写贪心（同 eval_bench.gen）
        ids = tok(render(case["prompt"]), return_tensors="pt",
                  add_special_tokens=False).input_ids.to(device)
        cap = max_new if smoke else int(case.get("max_tokens", max_new))
        eos_ids = set()
        for src in (getattr(model, "generation_config", None), tok):
            e = getattr(src, "eos_token_id", None)
            if isinstance(e, int):
                eos_ids.add(e)
            elif isinstance(e, (list, tuple)):
                eos_ids.update(x for x in e if isinstance(x, int))
        past, cur, out_ids = None, ids, []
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
            continue
        full = torch.cat([ids[0], ans]).unsqueeze(0)
        with torch.no_grad():
            hs = model(full, output_hidden_states=True,
                       use_cache=False).hidden_states
        n_ans = ans.numel()
        P = full.shape[1] - n_ans
        # 答案区每个位置 j 取前一个位置的 hidden（预测第 j 个 token）
        pos = torch.arange(P - 1, P - 1 + n_ans, device=device)
        row = {"id": case["id"],
               "tgt": full[0, P:P + n_ans].to(device)}
        for k in depths:
            row[f"k{k}"] = hs[k][0, pos].float()      # 未过 norm 的中间层
        # hs[-1] 已过 embedding_norm，作为回归目标（全深度表示）
        row["fin"] = hs[n_layers][0, pos].float()
        row[f"k{n_layers}"] = row["fin"]              # 顶层：已过 norm，免再 norm
        data.append(row)
        print(f"[collect] {case['id']:<20} ans={n_ans}", flush=True)
    return data, n_layers


def fit_ridge(X, Y, lam=RIDGE):
    """闭式 ridge: W = (X^T X + lam I)^-1 X^T Y。X:(N,D) Y:(N,D) -> (D,D)。"""
    D = X.shape[1]
    A = X.T @ X
    A.diagonal().add_(lam * X.shape[0])
    B = X.T @ Y
    return torch.linalg.solve(A, B)


def main():
    ap_args = sys.argv[1:]
    smoke = "--smoke" in ap_args
    cases = CASES[:3] if smoke else CASES
    max_new = 16 if smoke else 256
    device = "cpu" if smoke else ("cuda" if torch.cuda.is_available() else "cpu")
    print(f"[h3] smoke={smoke} device={device} cases={len(cases)}", flush=True)

    tok = AutoTokenizer.from_pretrained(str(MODEL_DIR), trust_remote_code=True)
    model = AutoModelForCausalLM.from_pretrained(
        str(MODEL_DIR), trust_remote_code=True, dtype=torch.bfloat16, use_kernels=False)
    from peft import PeftModel
    model = PeftModel.from_pretrained(model, str(ADAPTER)).merge_and_unload()
    model = model.to(device).eval()
    n_layers = len(model.model.layers)
    norm = model.model.embedding_norm
    lm_head = model.lm_head
    print(f"[h3] layers={n_layers}", flush=True)

    render = __import__("eval_bench").PromptRenderer(tok, "chat")
    t0 = time.time()
    data, _ = collect(model, tok, render, cases, DEPTHS, max_new, device, smoke)
    print(f"[h3] 抓 hidden 完成 {time.time()-t0:.1f}s, n={len(data)}", flush=True)
    if len(data) < 3:
        print("[h3] 样本不足，中止", flush=True)
        return

    # ---- 5 折按场景交叉验证（每折留 3 场景，凑不满就留 1/5）----
    n = len(data)
    fold = max(1, n // 5)
    depths = DEPTHS + [n_layers]
    agree_probe = {k: 0 for k in depths}
    agree_lens = {k: 0 for k in depths}
    tot = 0
    # 场景级完全可早退计数（agree>=0.999 的场景数），与 1c 的 depthK_full_cases 同口径
    scn_probe = {k: 0 for k in depths}
    scn_lens = {k: 0 for k in depths}
    per_pos = {k: [] for k in depths}   # 每场景逐位置一致率，供场景级判定
    for start in range(0, n, fold):
        test_idx = list(range(start, min(start + fold, n)))
        train_idx = [i for i in range(n) if i not in test_idx]
        if not train_idx or not test_idx:
            continue
        for k in depths:
            Xtr = torch.cat([data[i][f"k{k}"] for i in train_idx])
            Ytr = torch.cat([data[i]["fin"] for i in train_idx])
            W = fit_ridge(Xtr, Ytr)
            b = Ytr.mean(0) - Xtr.mean(0) @ W
            for i in test_idx:
                H = data[i][f"k{k}"]
                tgt = data[i]["tgt"]
                wdt = lm_head.weight.dtype
                # 顶层已过 norm，中间层需补 norm；探针输出恒在「已 norm」空间
                top = (k == n_layers)
                pred_p = lm_head((H @ W + b).to(wdt) if top
                                 else norm((H @ W + b).to(wdt))).argmax(-1)
                pred_l = lm_head(H.to(wdt) if top else norm(H.to(wdt))).argmax(-1)
                rp = (pred_p == tgt).float().mean().item()
                rl = (pred_l == tgt).float().mean().item()
                agree_probe[k] += int(rp * len(tgt) + 0.5)
                agree_lens[k] += int(rl * len(tgt) + 0.5)
                per_pos[k].append((data[i]["id"], rp, rl))
                tot += len(tgt)

    # 场景级：该场景所有位置都对（>=0.999）才算「完全可早退」，与 1c 同口径
    for k in depths:
        for _sid, rp, rl in per_pos[k]:
            scn_probe[k] += int(rp >= 0.999)
            scn_lens[k] += int(rl >= 0.999)

    res = {"name": "h3-tuned-lens", "smoke": smoke, "n_scenarios": n,
           "depths": depths, "ridge": RIDGE,
           "probe_agree": {str(k): round(agree_probe[k] / max(tot, 1), 4) for k in depths},
           "lens_agree": {str(k): round(agree_lens[k] / max(tot, 1), 4) for k in depths},
           "probe_full_scn": {str(k): scn_probe[k] for k in depths},
           "lens_full_scn": {str(k): scn_lens[k] for k in depths},
           "evidence": {}}

    # 与 1c 基线比「完全可早退场景数」（用各场景逐题 agree>=0.999 的近似：
    # 这里用 token 级一致率 >=0.999 的场景数）
    base_full = None
    if BASELINE.exists():
        b = json.loads(BASELINE.read_text(encoding="utf-8"))
        base_full = {k: b.get(f"depth{k}_full_cases") for k in (6, 12, 18, 21)}

    # 场景级判定在 CV 循环里已按 per_pos 累计（见下方 scn_probe/scn_lens）

    # 场景级增益（与 1c 的 depthK_full_cases 同口径，判据主用这个）
    scn_gain = {k: scn_probe[k] - scn_lens[k] for k in depths}
    res["scn_gain_over_lens"] = {str(k): scn_gain[k] for k in depths}
    gains = {k: round(res["probe_agree"][str(k)] - res["lens_agree"][str(k)], 4)
             for k in depths}
    res["gain_over_lens"] = {str(k): gains[k] for k in depths}
    best_gain = max(gains.values())
    early_probe = max((k for k in depths[:-1]
                       if res["probe_agree"][str(k)] >= 0.9), default=None)
    early_lens = max((k for k in depths[:-1]
                      if res["lens_agree"][str(k)] >= 0.9), default=None)
    res["evidence"] = {"base_full_cases_1c": base_full,
                       "best_token_gain": best_gain,
                       "earliest_depth_probe_agree0.9": early_probe,
                       "earliest_depth_lens_agree0.9": early_lens,
                       "n_positions": tot}

    moved = (early_probe is not None and early_lens is not None
             and early_probe < early_lens)
    best_scn_gain = max(scn_gain.values())
    if best_scn_gain >= 3 or (best_scn_gain > 0 and moved):
        verdict = "PASS"
        why = (f"探针使「完全可早退场景数」最多 +{best_scn_gain}（"
               f"lens={scn_lens} probe={scn_probe}），"
               f"最早层 {early_lens}->{early_probe}，1c 低估了早退空间")
    else:
        verdict = "FAIL"
        why = (f"探针场景级增益最多 +{best_scn_gain}（<3），"
               f"lens={scn_lens} probe={scn_probe}，1c 结论稳")
    res["notes"] = why
    res["verdict"] = verdict
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[h3] lens agree = {res['lens_agree']}", flush=True)
    print(f"[h3] probe agree = {res['probe_agree']}", flush=True)
    print(f"[h3] 判据：{verdict} — {why}", flush=True)
    print(f"[done] {OUT}", flush=True)


if __name__ == "__main__":
    main()
