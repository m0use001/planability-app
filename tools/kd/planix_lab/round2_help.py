# -*- coding: utf-8 -*-
"""逐 token loss 分解：量化「第二轮在下一 token 预测上到底有没有在帮忙」。

自研诊断（12-19，不是抄来的）：同权重 L1 vs L2 消融回答的是「开循环结果好不好」，
本探针回答的是更底层的问题——**在下一 token 预测这个目标函数里，第二轮的
梯度信号到底存不存在**。

方法：留出语料（skip 越过训练区）逐 token 计算
    ΔNLL(token) = NLL_{loop=2}(token) − NLL_{loop=1}(token)
统计：
  - mean ΔNLL：>0 = 第二轮整体在加 loss（恒等才是最优解）
  - help_ratio：ΔNLL < 0 的 token 占比（第二轮在哪些 token 上真有用）
  - 按第一轮 NLL 分四档（易→难）：如果只有难 token 有负 Δ，说明
    「梯度信号太稀疏」→ 训练动力学自然滑向恒等（H1 的直接证据）
  - ΔNLL<0 的 token 占的 loss 总量占比：梯度话语权有多大

判读：
  help_ratio 很低且集中在最难档 → H1 成立：目标函数几乎不给第二轮信号，
  我们的所有训练激励注定无效，翻案要换数据分布（混深度敏感任务）或换目标。
  若难档上 ΔNLL 显著为负但训后 IFEval 仍负 → 第二轮在学但对最终能力无贡献（H2/H5）。

用法: python round2_help.py --variant convloop-core2 [--docs 40] [--seqlen 512] [--device cpu]
输出: eval_results/round2-help-{variant}.json
"""
from __future__ import annotations

import argparse
import json
import os
import sys
from pathlib import Path

os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")

LAB = Path(__file__).resolve().parent
sys.path.insert(0, str(LAB))
sys.path.insert(0, str(LAB.parent.parent / "kd" / "planix_lab"))
RES = LAB / "eval_results"
RES.mkdir(exist_ok=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--variant", required=True)
    ap.add_argument("--docs", type=int, default=40)
    ap.add_argument("--seqlen", type=int, default=512)
    ap.add_argument("--device", default="cpu")
    args = ap.parse_args()

    import torch
    from variant_loader import load_variant
    from eval_bench import ppl_picks, TMP_KD

    model, tok, meta = load_variant(args.variant)
    base_loops = getattr(model.config, "num_loops", None) or 2
    model = model.to(args.device)
    if args.device == "cpu":
        model = model.to(torch.float32)
    model.eval()

    # 留出区文档：复用 eval_bench 的 ppl_picks（各来源块尾部 20%，与 PPL 同源同闸）
    picks, _ = ppl_picks(0.2, args.docs)
    seqs = []
    with TMP_KD.joinpath("public_corpus.jsonl").open("rb") as f:
        for src, off in picks:
            f.seek(off)
            try:
                r = json.loads(f.readline().decode("utf-8"))
            except (ValueError, UnicodeDecodeError):
                continue
            parts = [m.get("content") for m in r.get("messages") or []
                     if isinstance(m.get("content"), str)]
            if not parts:
                continue
            ids = tok("\n".join(parts), add_special_tokens=False)["input_ids"]
            if len(ids) >= 64:
                seqs.append(ids[: args.seqlen])
    print(f"[round2_help] {args.variant} 留出序列 {len(seqs)} 条", flush=True)

    nll = {1: [], base_loops: []}
    with torch.no_grad():
        for loops in (1, base_loops):
            model.config.num_loops = loops
            for ids in seqs:
                x = torch.tensor([ids], dtype=torch.long, device=args.device)
                logits = model(x).logits[:, :-1, :]
                tgt = x[:, 1:]
                lp = torch.log_softmax(logits.float(), dim=-1)
                tok_nll = -lp.gather(-1, tgt.unsqueeze(-1)).squeeze(-1)[0]
                nll[loops].append(tok_nll)
    a = torch.cat(nll[1])
    b = torch.cat(nll[base_loops])
    delta = b - a  # >0 = 第二轮在加 loss

    q = torch.quantile(a, torch.tensor([0.25, 0.5, 0.75]))
    by_q = {}
    for qi, lo, hi in [(0, None, q[0]), (1, q[0], q[1]), (2, q[1], q[2]),
                       (3, q[2], None)]:
        m = (a <= hi) if lo is None else ((a > lo) & (a <= hi)) if hi is not None \
            else (a > lo)
        by_q[f"q{qi}"] = {
            "help_ratio": round(float((delta[m] < 0).float().mean()), 4),
            "mean_dnll": round(float(delta[m].mean()), 5),
        }

    help_m = delta < 0
    out = {
        "variant": args.variant,
        "n_tokens": int(delta.numel()),
        "mean_dnll": round(float(delta.mean()), 5),
        "median_dnll": round(float(delta.median()), 5),
        "help_ratio": round(float(help_m.float().mean()), 4),
        "help_loss_share": round(float(a[help_m].sum() / a.sum()), 4),
        "by_nll_quartile": by_q,
    }
    (RES / f"round2-help-{args.variant}.json").write_text(
        json.dumps(out, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(out, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
