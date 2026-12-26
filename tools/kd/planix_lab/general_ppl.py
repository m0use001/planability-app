# -*- coding: utf-8 -*-
"""通用文本留出 PPL（12-20 自研）。

用途：补现有评测盲区——eval_bench 的 PPL 留出区只来自 agent 语料，看不出
「通用能力漂移」（MMLU 29→21 时 PPL 仍正常）。本脚本在 general_holdout.jsonl
（COIG + Infinity-Instruct 的**未入 mix 样本**）上算 chat 格式的 token 级
平均 NLL / PPL，用来对比底座、旧配方、新材料配方。

口径：
  - 每条 messages 用 tokenizer 的 chat template 渲染（add_generation_prompt=False）
  - 定长切窗 512（尾块丢弃），逐窗算 mean NLL（shift 后，忽略首 token）
    ——NLL 按**所有 token**平均（不做 mask；与 lab_bench 的 PPL 口径方向一致，
    但这里是通用域，不能与 agent 域 PPL 数值混比）
  - 支持 PLANIX_EVAL_LOOPS（同权重档位切换，复用 planix_loop 的 env 开关）

用法: python general_ppl.py --variants convloop-core2-mix,convloop-core2-mix2
"""
from __future__ import annotations

import argparse
import json
import math
import os
import sys
from pathlib import Path

# 与 planix_train 同：全离线加载 + 禁 kernels 联网校验（hf.co 不可达）
os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")

import torch

LAB = Path(r"D:\◆\Planability\tmp\planixlab")
sys.path.insert(0, str(Path(__file__).resolve().parent))
from planix_loop import load_loop_variant  # noqa: E402


def _docs(path: Path, limit: int, clip_chars: int = 4000):
    out = []
    with path.open("r", encoding="utf-8") as f:
        for line in f:
            if limit and len(out) >= limit:
                break
            try:
                r = json.loads(line)
            except ValueError:
                continue
            msgs = []
            for m in r.get("messages") or []:
                role = m.get("role")
                c = m.get("content")
                if role in ("system", "user", "assistant", "tool") and isinstance(c, str) and c.strip():
                    msgs.append({"role": role, "content": c[:clip_chars]})
            if msgs:
                out.append(msgs)
    return out


def _variant_dir(name: str) -> Path:
    p = LAB / name
    # 12-23 plain 变体（CM-20/21 抽层档）：目录根就是 HF 权重（无 base/ 子目录）
    if not (p / "base" / "config.json").exists() and not (p / "config.json").exists():
        raise SystemExit(f"变体不存在: {p}")
    return p


def eval_variant(name: str, holdout: Path, limit: int, seqlen: int = 512,
                 device: str | None = None, max_batches: int = 0):
    vdir = _variant_dir(name)
    trained = vdir / "trained"
    dev = device or ("cuda" if torch.cuda.is_available() else "cpu")
    from transformers import AutoTokenizer
    if (vdir / "base" / "config.json").exists() or (vdir / "planix_config.json").exists():
        base_dir = trained if (trained / "config.json").exists() else None
        model, meta = load_loop_variant(vdir, dtype=torch.bfloat16, base_dir=base_dir)
        tok = AutoTokenizer.from_pretrained(str(vdir / "base"))
    else:
        # plain 变体（12-23 CM-20/21）：走 variant_loader（优先 trained/）
        from variant_loader import load_variant
        model, tok, meta = load_variant(name)
    model.to(dev)
    model.eval()
    docs = _docs(holdout, limit)
    # 渲染 + 切片
    windows = []
    for msgs in docs:
        try:
            s = tok.apply_chat_template(msgs, tokenize=False,
                                        add_generation_prompt=False)
        except Exception:
            s = "\n".join(m["content"] for m in msgs)
        ids = tok(s, add_special_tokens=False)["input_ids"]
        for i in range(0, len(ids) - seqlen + 1, seqlen):
            windows.append(ids[i:i + seqlen])
    if not windows:
        raise SystemExit("留出集太短，0 个满窗")
    nll_sum, n_tok, n_batches = 0.0, 0, 0
    bs = 8
    with torch.no_grad():
        for i in range(0, len(windows), bs):
            batch = windows[i:i + bs]
            ids = torch.tensor(batch, dtype=torch.long, device=dev)
            out = model(input_ids=ids, labels=ids, use_cache=False)
            logits = out.logits
            # 逐窗 mean NLL（ignore 首 token）
            b = ids.shape[0]
            # 12-23 CM-35 workspace-tokens：模型前插 k 个可学习 token → logits 比
            # ids 长 k；predict ids[:, j] 的 logit 在 k+j-1 位置 → 切 logits[:, k:-1]。
            _k = logits.shape[1] - ids.shape[1]
            lp = logits[:, _k:-1, :].float()
            tgt = ids[:, 1:]
            lse = torch.logsumexp(lp, dim=-1)
            nll = (lse - lp.gather(-1, tgt.unsqueeze(-1)).squeeze(-1))
            nll_sum += nll.sum().item()
            n_tok += tgt.numel()
            n_batches += 1
            if max_batches and n_batches >= max_batches:
                break
    ppl = math.exp(nll_sum / max(1, n_tok))
    return {"variant": name, "docs": len(docs), "windows": len(windows),
            "tokens": n_tok, "nll": nll_sum / max(1, n_tok), "ppl": ppl}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--variants", required=True,
                    help="逗号分隔变体名（或 --std-base 用底座）")
    ap.add_argument("--holdout", default=str(LAB / "general_holdout.jsonl"))
    ap.add_argument("--limit", type=int, default=0, help="用前 N 条文档（0=全部）")
    ap.add_argument("--seqlen", type=int, default=512)
    ap.add_argument("--out", default="", help="结果 json 路径（可选）")
    args = ap.parse_args()
    hold = Path(args.holdout)
    if not hold.exists():
        raise SystemExit(f"缺留出集 {hold}（先跑 make_general_holdout.py）")
    outs = []
    for name in [x.strip() for x in args.variants.split(",") if x.strip()]:
        r = eval_variant(name, hold, args.limit, args.seqlen)
        print(f"[gppl] {name}: PPL={r['ppl']:.2f} nll={r['nll']:.3f} "
              f"docs={r['docs']} tok={r['tokens']}", flush=True)
        outs.append(r)
    if args.out:
        Path(args.out).write_text(json.dumps(outs, ensure_ascii=False, indent=2),
                                  encoding="utf-8")


if __name__ == "__main__":
    main()
