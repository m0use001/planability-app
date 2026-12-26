# -*- coding: utf-8 -*-
"""门控诊断：CM-79 token 级门控学到了什么（12-19 自研）。

tokgate 变体训完后回答三问：
  1. gate 学成什么强度了？（均值/分位数；全部≈0 → 学成恒等；全部≈1 → 没在路由）
  2. gate 和 token 难度（第一轮 NLL）相关吗？（按 NLL 四分档看 gate 均值）
  3. gate 在「第二轮帮得上的 token」上更高吗？（round2_help 分解口径：
     ΔNLL = NLL_loop2 − NLL_loop1；若 gate 高 ↔ ΔNLL<0，说明学会路由）

用法: python gate_probe.py --variant convloop-tokgate-tokgate [--docs 40] [--device cpu]
输出: eval_results/gate-probe-{variant}.json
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
    if not hasattr(model, "token_gate_w"):
        raise SystemExit(f"{args.variant} 没有 token_gate_w（不是 CM-79 变体）")
    base_loops = getattr(model.config, "num_loops", None) or 2
    model = model.to(args.device)
    if args.device == "cpu":
        model = model.to(torch.float32)
    model.eval()
    print(f"[gate_probe] w_norm={model.token_gate_w.norm().item():.4f} "
          f"b={model.token_gate_b.item():.3f} (初始 b=-8)", flush=True)

    picks, _ = ppl_picks(0.2, args.docs)
    gates, nll1, nll2 = [], [], []
    with torch.no_grad():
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
                if len(ids) < 64:
                    continue
                x = torch.tensor([ids[: args.seqlen]], dtype=torch.long,
                                 device=args.device)
                outs = {}
                for loops in (1, base_loops):
                    model.config.num_loops = loops
                    o = model(x)
                    lp = torch.log_softmax(o.logits[:, :-1].float(), dim=-1)
                    outs[loops] = -lp.gather(
                        -1, x[:, 1:].unsqueeze(-1)).squeeze(-1)[0]
                g = getattr(model, "_last_gate", None)
                if g is None:
                    continue
                # _last_gate 是当前 token 位置（prompt 末位/查询位）的维度对齐：
                # 形状 (B, T)；取前 T-1 对齐 next-token NLL 不行（gate 是「本轮
                # 输入 token 位置」的更新幅度）→ 按位置对齐：位置 i 的 gate
                # 决定位置 i 的 hidden 更新 → 对 next-token loss 影响的是它
                # 后面的预测。这里按同位置聚合即可（统计相关性用）。
                n = min(g.shape[-1], outs[1].shape[-1])
                gates.append(g[0, :n].float().cpu())
                nll1.append(outs[1][:n].cpu())
                nll2.append(outs[base_loops][:n].cpu())

    g = torch.cat(gates)
    a = torch.cat(nll1)
    b = torch.cat(nll2)
    delta = b - a
    q = torch.quantile(a, torch.tensor([0.25, 0.5, 0.75]))
    by_q = {}
    for qi, lo, hi in [(0, None, q[0]), (1, q[0], q[1]), (2, q[1], q[2]),
                       (3, q[2], None)]:
        m = (a <= hi) if lo is None else ((a > lo) & (a <= hi)) if hi is not None \
            else (a > lo)
        by_q[f"q{qi}"] = {
            "gate_mean": round(float(g[m].mean()), 4),
            "nll_mean": round(float(a[m].mean()), 3),
            "help_ratio": round(float((delta[m] < 0).float().mean()), 4),
        }
    help_m = delta < 0
    out = {
        "variant": args.variant,
        "w_norm": round(float(model.token_gate_w.norm().item()), 4),
        "b": round(float(model.token_gate_b.item()), 3),
        "gate_mean": round(float(g.mean()), 4),
        "gate_q25_q50_q75": [round(float(v), 4) for v in
                             torch.quantile(g, torch.tensor([0.25, 0.5, 0.75]))],
        "gate_on_help_mean": round(float(g[help_m].mean()), 4) if help_m.any() else None,
        "gate_on_harm_mean": round(float(g[~help_m].mean()), 4) if (~help_m).any() else None,
        "mean_dnll": round(float(delta.mean()), 5),
        "help_ratio": round(float(help_m.float().mean()), 4),
        "by_nll_quartile": by_q,
    }
    (RES / f"gate-probe-{args.variant}.json").write_text(
        json.dumps(out, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(out, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
