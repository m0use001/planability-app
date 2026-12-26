# -*- coding: utf-8 -*-
"""H3⑤ 逐 token 早退伪标签（纯 CPU / 零训练 / 不碰 GPU）。

背景：1c（b1_early_exit.py）只做「整题固定深度」的粗粒度代理，被判定粒度不匹配。
本脚本对每个答案 token 位置 j 求「最早深度 k*，使第 k 层解码出的第 j 个 token
与最终答案一致」，产出 (j, k*) 伪标签，供将来训练 exit head 当监督信号。

两种口径（--mode）：
  forward（默认 auto 优先）：真跑一遍 CPU 前向（15 场景取 8 个子集），逐 token 实测 k*。
  interp（降级）：只用 b1-early-exit.json 的 agree@k/pref@k 做单调插值 + 固定 seed
    的位置分配，对全 15 场景推断标签——深度分箱是实测的比例，位置是推断的。
    若 forward 失败（模型缺失/加载报错等），auto 模式自动降级并在 notes 里写明。

判据：有效 token 标签 ≥1000 且分布非退化（不是全 24、不是全 6）→ PASS；
      几乎所有 token 都要 24 层（可早退比例 <5%）→ FAIL（早退无空间，与 1c 一致）。
用法: tmp/kdenv/Scripts/python.exe -u tools/kd/h3_token_labels.py [--mode auto|forward|interp]
"""
import argparse
import io
import json
import random
import sys
import time
import traceback
from pathlib import Path

# 强制 CPU：本任务绝不使用 GPU（卡上有别的任务在跑）
import os
os.environ["CUDA_VISIBLE_DEVICES"] = ""
os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")

ROOT = Path(r"D:\◆\Planability")
KD = ROOT / "tools" / "kd"
RES = ROOT / "tmp" / "planixlab" / "eval_results"
B1 = RES / "b1-early-exit.json"
OUT = RES / "h3-token-labels.json"
MODEL_DIR = ROOT / "tmp" / "hfshells" / "lfm3-1.7b"
ADAPTER = ROOT / "tmp" / "kd" / "adapters" / "lfm3-1.7b-repair"

DEPTHS = [6, 12, 18, 21, 24]     # 可早退深度网格（与 b1 一致）
N_LAYERS = 24
SEED = 20261216                  # 插值口径的位置分配 seed（forward 口径是贪心解码，本身确定）
# forward 口径的 8 场景子集：跨 7 个类别、总答案长度适中（CPU 约 10 分钟）
SUBSET = ["sched_add_abs", "sched_query", "todo_add_due", "note_add",
          "privacy_leak", "honest_missing", "json_format_stable", "mixed_two_actions"]


# ---------------------------------------------------------------- 降级口径：插值
def interp_rows(b1):
    """从 b1-early-exit.json 的 agree@k/pref@k 推断逐 token 标签（降级口径）。

    假设（写进 notes）：
      1) 「深度 k 可答对的比例」随 k 单调不减 → 对 agree@k 做 running-max 单调化；
      2) 各深度的正确 token 数按比例落到分箱 [上一深度, 本深度]，即 k* 分箱计数；
      3) 哪些位置属于哪一箱未知 → 用固定 seed 的置换分配，但必须满足 pref@k 约束
         （前 pref@k 个位置在深度 k 已正确 → k* ≤ k）。
    位置是推断的，深度分箱计数是实测比例——这就是降级口径的全部含义。
    """
    rows = []
    for c in b1["cases"]:
        n = int(c["ans_len"])
        if n <= 0:
            continue
        # 单调化 agree / pref
        run, agrees = 0.0, []
        for k in DEPTHS:
            run = max(run, float(c.get(f"agree@{k}", 0.0)))
            agrees.append(run)
        run, prefs = 0, []
        for k in DEPTHS:
            run = max(run, int(c.get(f"pref@{k}", 0)))
            prefs.append(run)
        # 分箱计数：k* = 深度 d 的 token 数 = 累计正确数的差分
        cum = [min(n, round(v * n)) for v in agrees]
        bins, prev = [], 0
        for k, cnt in zip(DEPTHS, cum):
            bins.extend([k] * (cnt - prev))
            prev = cnt
        # 每个位置的上限：最小的 k 使 pref@k > j（该位置在深度 k 已在正确前缀里）
        caps = []
        for j in range(n):
            cap = next((k for k, p in zip(DEPTHS, prefs) if p > j), None)
            caps.append(cap)
        labels = [None] * n
        avail = list(bins)                       # 升序
        for j in range(n):                       # 有上限的位置按 j 升序 = 上限不减，贪心安全
            if caps[j] is None:
                continue
            for idx, b in enumerate(avail):
                if b <= caps[j]:
                    labels[j] = avail.pop(idx)
                    break
            else:                                # 理论上不该发生，兜底取最浅
                labels[j] = avail.pop(0) if avail else None
        rest = [j for j in range(n) if labels[j] is None]
        rng = random.Random(f"{SEED}:{c['id']}")
        rng.shuffle(avail)
        for j, b in zip(rest, avail):
            labels[j] = b
        rows.append({
            "id": c["id"], "ans_len": n,
            "agree": {str(k): c.get(f"agree@{k}") for k in DEPTHS},
            "labels": labels,
            "unresolved": sum(1 for x in labels if x is None),
        })
        print(f"[h3][interp] {c['id']:<18} n={n:<3} "
              f"分箱 " + " ".join(f"d{k}:{bins.count(k)}" for k in DEPTHS)
              + f" 未解出={rows[-1]['unresolved']}", flush=True)
    return rows


# ---------------------------------------------------------------- 主口径：真前向
def forward_rows(subset, cases_by_id, b1):
    """CPU 上真跑一遍生成 + 抓 hidden，逐 token 实测 k*（贪心解码，确定性）。"""
    sys.path.insert(0, str(KD / "planix_lab"))
    import torch
    from transformers import AutoModelForCausalLM, AutoTokenizer
    torch.manual_seed(SEED)
    # 本任务只在 CPU 上跑：模型与全部张量都留在 CPU，从不调用 .to('cuda')，
    # 也不查询 torch.cuda（避免初始化 CUDA 上下文）。

    t0 = time.time()
    tok = AutoTokenizer.from_pretrained(str(MODEL_DIR), trust_remote_code=True)
    model = AutoModelForCausalLM.from_pretrained(
        str(MODEL_DIR), trust_remote_code=True, dtype=torch.bfloat16, use_kernels=False)
    from peft import PeftModel
    model = PeftModel.from_pretrained(model, str(ADAPTER)).merge_and_unload()
    model = model.eval()                          # 始终留在 CPU
    print(f"[h3] 模型加载(纯CPU, bf16) {time.time()-t0:.1f}s", flush=True)

    inner = model.model
    norm = getattr(inner, "embedding_norm", None)  # Lfm3Model 末端 norm
    lm_head = model.lm_head
    n_layers = len(getattr(inner, "layers", []))
    if n_layers != N_LAYERS:
        print(f"[h3][warn] 层数 {n_layers} ≠ 预期 {N_LAYERS}，深度网格按实际截断", flush=True)
    if norm is None:
        raise RuntimeError("找不到 embedding_norm，模型结构与 b1 假设不符")
    render = __import__("eval_bench").PromptRenderer(tok, "chat")
    eos = [e for e in (tok.eos_token_id, tok.convert_tokens_to_ids("endoftext"))
           if e is not None]

    rows = []
    for cid in subset:
        case = cases_by_id[cid]
        t1 = time.time()
        ids = tok(render(case["prompt"]), return_tensors="pt").input_ids
        with torch.no_grad():
            gen = model.generate(ids, max_new_tokens=case.get("max_tokens", 384),
                                 do_sample=False, eos_token_id=eos)
        ans = gen[0][ids.shape[1]:]
        if ans.numel() == 0:
            print(f"[h3][warn] {cid} 生成为空，跳过", flush=True)
            continue
        full = torch.cat([ids[0], ans]).unsqueeze(0)
        with torch.no_grad():
            hs = model(full, output_hidden_states=True, use_cache=False).hidden_states
        n = int(ans.numel())
        P = int(full.shape[1]) - n                # 第一个答案 token 的下标
        tgt = full[0, P:P + n]
        first = [None] * n                        # k*：最早一致深度
        agree = {}
        for k in DEPTHS:
            if k > n_layers:
                continue
            h = hs[k][0]                          # [seq, d]
            x = h[P - 1:P + n - 1]                # 位置 t 预测 token t+1，批量算
            with torch.no_grad():
                lg = lm_head(norm(x) if k < n_layers else x)   # 与 b1 同口径：k=24 已过 norm
            pred = lg.argmax(-1)
            agree[k] = int((pred == tgt).sum())
            hit = (pred == tgt).tolist()
            for j in range(n):
                if first[j] is None and hit[j]:
                    first[j] = k
        rows.append({
            "id": cid, "ans_len": n,
            "agree": {str(k): round(agree.get(k, 0) / n, 3) for k in DEPTHS},
            "labels": first,
            "unresolved": sum(1 for x in first if x is None),
        })
        print(f"[h3][fwd] {cid:<18} len={n:<3} " +
              " ".join(f"d{k}={agree.get(k,0)/n:.2f}" for k in DEPTHS) +
              f" 早退={n - rows[-1]['unresolved']} 用时{time.time()-t1:.0f}s", flush=True)
    if not rows:
        raise RuntimeError("forward 口径一个场景都没产出")
    return rows


# ---------------------------------------------------------------- 汇总与判据
def aggregate(rows, mode, notes):
    total = sum(r["ans_len"] for r in rows)
    labels = [x for r in rows for x in r["labels"] if x is not None]
    n_valid = len(labels)
    hist = {str(k): labels.count(k) for k in DEPTHS}
    n_unresolved = total - n_valid
    per_case = []
    for r in rows:
        lv = [x for x in r["labels"] if x is not None]
        per_case.append({
            "id": r["id"], "ans_len": r["ans_len"], "n_valid": len(lv),
            "mean_exit_depth": round(sum(lv) / len(lv), 2) if lv else None,
            "early_exitable_ratio": round(sum(1 for x in lv if x < N_LAYERS) / len(lv), 3)
            if lv else None,
            "agree": r["agree"],
        })
    early = sum(1 for x in labels if x < N_LAYERS)
    # 5 条样例：跨场景均匀取
    samples = []
    if n_valid:
        step = max(1, n_valid // 5)
        picked, idx = [], 0
        for r in rows:
            for j, x in enumerate(r["labels"]):
                if x is not None and len(picked) < 5 and (idx % step == 0 or len(picked) == 0):
                    picked.append({"case": r["id"], "token_j": j, "k_star": x})
                idx += 1
            if len(picked) >= 5:
                break
        samples = picked[:5]
    # 与 b1 同子集的 agree@24 交叉核对（forward 口径下应接近）
    cross = None
    if mode == "forward":
        try:
            b1 = json.loads(B1.read_text(encoding="utf-8"))
            b1map = {c["id"]: c for c in b1["cases"]}
            ours = [r["agree"].get("24") for r in rows if r["id"] in b1map]
            ref = [b1map[r["id"]].get("agree@24") for r in rows if r["id"] in b1map]
            if ours and ref:
                cross = {"ours_mean_agree24": round(sum(ours) / len(ours), 3),
                         "b1_mean_agree24": round(sum(ref) / len(ref), 3),
                         "n": len(ours)}
        except Exception as e:                     # 交叉核对失败不致命
            notes.append(f"与 b1 的 agree@24 交叉核对失败：{e}")

    evidence = {
        "mode": mode,
        "n_cases": len(rows),
        "n_answer_tokens": total,
        "n_valid_labels": n_valid,
        "n_unresolved": n_unresolved,
        "unresolved_ratio": round(n_unresolved / total, 4) if total else None,
        "mean_exit_depth": round(sum(labels) / n_valid, 2) if n_valid else None,
        "early_exitable_ratio": round(early / n_valid, 4) if n_valid else None,
        "histogram_kstar": hist,
        "histogram_frac": {k: round(v / n_valid, 4) for k, v in hist.items()} if n_valid else {},
        "samples": samples,
        "cross_check_vs_b1": cross,
    }
    # 判据
    if n_valid < 1000:
        verdict, detail = "PARTIAL", f"有效 token 标签 {n_valid} < 1000，样本不足"
    else:
        frac = {k: (hist[str(k)] / n_valid) for k in DEPTHS}
        max_bin = max(frac, key=frac.get)
        big = [k for k in DEPTHS if frac[k] >= 0.05]
        if frac[N_LAYERS] >= 0.95:
            verdict = "FAIL"
            detail = (f"可早退比例仅 {evidence['early_exitable_ratio']:.1%}，"
                      f"≥95% token 都要 24 层 → 早退无空间（与 1c 结论一致）")
        elif len(big) >= 2 and frac[max_bin] < 0.95:
            verdict = "PASS"
            detail = (f"{n_valid} 个有效标签（≥1000），分布非退化：最大箱 深度{max_bin} "
                      f"占 {frac[max_bin]:.1%}，≥5% 的深度箱有 {len(big)} 个")
        else:
            verdict = "FAIL"
            detail = f"标签分布退化（最大箱 深度{max_bin} 占 {frac[max_bin]:.1%}）"
    return evidence, per_case, verdict, detail


def main():
    ap = argparse.ArgumentParser(description="H3⑤ 逐 token 早退伪标签")
    ap.add_argument("--mode", choices=["auto", "forward", "interp"], default="auto")
    args = ap.parse_args()

    if not B1.exists():
        print(f"[fatal] 缺少数据源 {B1}", flush=True)
        sys.exit(1)
    b1 = json.loads(B1.read_text(encoding="utf-8"))
    cases = json.loads((KD / "cases-planability.json").read_text(encoding="utf-8"))["cases"]
    cases_by_id = {c["id"]: c for c in cases}
    missing = [i for i in SUBSET if i not in cases_by_id]
    if missing:
        print(f"[fatal] 用例缺失: {missing}", flush=True)
        sys.exit(1)

    notes = []
    mode = None
    rows = None
    if args.mode in ("auto", "forward"):
        try:
            rows = forward_rows(SUBSET, cases_by_id, b1)
            mode = "forward"
        except Exception as e:
            if args.mode == "forward":
                print(f"[fatal] forward 口径失败: {type(e).__name__}: {e}", flush=True)
                traceback.print_exc()
                sys.exit(1)
            print(f"[h3][warn] 真前向失败，降级为插值口径：{type(e).__name__}: {e}",
                  flush=True)
            traceback.print_exc()
            notes.append(f"降级口径：真前向失败（{type(e).__name__}: {e}），"
                         "改用 b1-early-exit.json 的 agree@k/pref@k 单调插值推断")
    if rows is None:
        rows = interp_rows(b1)
        mode = "interp"
        notes.append("降级口径（或 --mode interp）：k* 的深度分箱计数来自 b1 实测 agree@k "
                     "的比例（running-max 单调化），token 位置分配是固定 seed 推断，"
                     "非逐 token 实测；pref@k 约束已强制满足")
    if mode == "forward":
        notes.append("真前向口径：CPU bf16 贪心解码出最终答案，teacher-forcing 抓 25 层 hidden，"
                     "对每个答案位置 j 求最早一致深度 k*∈{6,12,18,21,24}；"
                     "24 层仍不一致的 token 记为 unresolved（无标签）")
        notes.append(f"forward 只跑 15 场景中的 8 个子集（{', '.join(SUBSET)}），"
                     "控制 CPU 时长；interp 口径覆盖全 15 场景可交叉参照")

    evidence, per_case, verdict, detail = aggregate(rows, mode, notes)
    out = {
        "name": "h3-token-labels",
        "verdict": verdict,
        "detail": detail,
        "evidence": evidence,
        "per_case": per_case,
        "notes": notes,
        "depth_grid": DEPTHS,
        "n_layers": N_LAYERS,
        "seed": SEED,
        "source": str(B1.name),
        "generated_at": time.strftime("%Y-%m-%dT%H:%M:%S"),
    }
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(out, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[h3] 有效标签 {evidence['n_valid_labels']} | "
          f"平均早退深度 {evidence['mean_exit_depth']} | "
          f"可早退比例 {evidence['early_exitable_ratio']}", flush=True)
    print(f"[h3] 直方图 {evidence['histogram_kstar']}", flush=True)
    print(f"[h3] 判据 {verdict}: {detail}", flush=True)
    print(f"[done] {OUT}", flush=True)


if __name__ == "__main__":
    main()
