# -*- coding: utf-8 -*-
"""loop=1 逐字哨兵（批0，2026-12-17）。

判据：loop 壳在 **num_loops=1** 时必须与底座**贪心逐字一致**——
不一致就说明包装器改了语义（12-17 曾因没接 `past_key_values` 别名，
每步丢上下文、解码只看最后 token；修后 loop=1 与底座一致才通过）。

批0 重建了 attnloop，需复验；convloop 沿用 12-17 目录也一并复验。

用法:
  python loop1_sentinel.py                # 全部 loop 变体
  python loop1_sentinel.py --variant attnloop --n 64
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

try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:  # noqa: BLE001
    pass

LAB = Path(__file__).resolve().parent
OUT = Path(r"D:\◆\Planability\tmp\planixlab")
sys.path.insert(0, str(LAB))

import torch  # noqa: E402

# 变体 -> (底座目录, 底座 HF 类名)
SENTINELS = {
    "convloop": ("lfm2.5-350m", "Lfm2ForCausalLM"),
    "attnloop": ("qwen3-0.6b", "Qwen3ForCausalLM"),
}

PROMPTS = [
    "北京是中国的首都，",
    "The capital of France is",
    "1, 2, 3, 4, ",
    "翻译成英文：今天天气很好。",
    "def add(a, b):",
    "Q: 1+1 等于多少？A:",
]


def greedy(model, tok, prompt: str, n: int, loops: int | None) -> str:
    ids = tok(prompt, return_tensors="pt").input_ids.to(model.device)
    if loops is not None:
        model.config.num_loops = loops
    with torch.no_grad():
        out = model.generate(ids, max_new_tokens=n, do_sample=False,
                             use_cache=True)
    return tok.decode(out[0][ids.shape[1]:], skip_special_tokens=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--variant", action="append",
                    help="只跑指定变体（可重复）；缺省跑全部哨兵对")
    ap.add_argument("--n", type=int, default=64, help="每条生成的 token 数")
    args = ap.parse_args()

    from transformers import AutoModelForCausalLM, AutoTokenizer

    targets = args.variant or list(SENTINELS)
    results = {}
    for v in targets:
        if v not in SENTINELS:
            raise SystemExit(f"未知哨兵变体 {v}（可选 {list(SENTINELS)}）")
        base_name, cls_name = SENTINELS[v]
        vdir = OUT / v
        if not (vdir / "planix_config.json").exists():
            print(f"[{v}] 跳过：无 planix_config.json", flush=True)
            continue
        import planix_loop as pl

        loop_model, meta = pl.load_loop_variant(vdir, dtype=torch.bfloat16)
        loop_model = loop_model.to("cuda").eval()
        tok = AutoTokenizer.from_pretrained(str(vdir / "base"))

        import transformers
        cls = getattr(transformers, cls_name)
        base_model = cls.from_pretrained(
            str(OUT / v / "base"), torch_dtype=torch.bfloat16
        ).to("cuda").eval()

        print(f"[{v}] 底座={base_name} loop num_loops={meta['num_loops']} "
              f"prompts={len(PROMPTS)} n={args.n}", flush=True)
        mismatches = []
        for p in PROMPTS:
            ref = greedy(base_model, tok, p, args.n, None)
            got = greedy(loop_model, tok, p, args.n, 1)
            same = ref == got
            if not same:
                mismatches.append({"prompt": p, "base": ref, "loop1": got})
            print(f"  {'MATCH' if same else 'DIFF '} {p!r} -> "
                  f"{got[:40]!r}", flush=True)
        ok = not mismatches
        results[v] = {"ok": ok,
                      "n_prompts": len(PROMPTS),
                      "n_mismatch": len(mismatches),
                      "mismatches": mismatches}
        print(f"[{v}] {'PASS' if ok else 'FAIL'} "
              f"({len(PROMPTS)-len(mismatches)}/{len(PROMPTS)} 逐字一致)",
              flush=True)
        del loop_model, base_model
        torch.cuda.empty_cache()

    out = OUT / "eval_results" / "loop1_sentinel.json"
    out.write_text(json.dumps(
        {"created": __import__("time").strftime("%Y-%m-%dT%H:%M:%S"),
         "n_tokens": args.n, "results": results},
        ensure_ascii=False, indent=2), encoding="utf-8")
    all_ok = all(r["ok"] for r in results.values()) if results else False
    print(f"[done] all_ok={all_ok} -> {out}", flush=True)
    return 0 if all_ok else 1


if __name__ == "__main__":
    sys.exit(main())
