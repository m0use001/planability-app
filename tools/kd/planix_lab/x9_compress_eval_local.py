# -*- coding: utf-8 -*-
"""X9 压缩 → **模型作答** 端到端（本地 GPU 版，2026-12-18）。

补上 `x9_compress.py` 缺的一环：之前只验证「needle 字符串还在压缩结果里」，
**没验证「模型读完压缩结果真的能答对」**。本脚本做完整闭环：

  1. 长上下文（真实 public_corpus 文本 + 埋 needle）
  2. anchor（内容寻址）压缩到 keep_ratio
  3. **让模型真读压缩后的上下文作答**（本地 HF 底座，GPU）
  4. 判分：答案里有没有 needle（保真的可操作定义）
  5. 对照组：不压缩、直接截断到 nCtx（针被挤出窗口）→ 应答不出
     → 差值 = 「压缩换来的保真增益」

与 `x9_phone_e2e.py` 的区别：那个走**手机 GenieX**（真实端侧），这个走**本地 GPU**
（手机服务半死时的替代路径，也是「压缩后模型是否真能答」的机制验证）。

用法:
  python x9_compress_eval_local.py --length 16k --keep-ratio 0.3
  python x9_compress_eval_local.py --model lfm2.5-350m --length 32k
产物: tmp/planixlab/eval_results/x9-local-e2e.json
"""
from __future__ import annotations

import argparse
import json
import os
import sys
import time
from pathlib import Path

os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")

LAB = Path(__file__).resolve().parent
ROOT = LAB.parent.parent.parent
sys.path.insert(0, str(LAB))
sys.path.insert(0, str(ROOT / "tools" / "model-eval"))

OUT_DIR = ROOT / "tmp" / "planixlab" / "eval_results"
NEEDLE = "青禾-731"
QUESTION = "上下文里的内部代号是什么？只回答代号。"


def answer(model, tok, prompt, max_tokens=24):
    import torch
    from eval_bench import PromptRenderer, gen
    try:
        render = PromptRenderer(tok, "chat")
    except SystemExit:
        render = PromptRenderer(tok, "raw")
    t0 = time.time()
    # 12-19 修：eval_bench.gen 的参数名是 max_new 不是 max_new_tokens
    text, ntok, _early = gen(model, tok, render(prompt), max_new=max_tokens)
    dt = time.time() - t0
    return {"text": (text or "")[:200], "tokens": ntok,
            "elapsed_s": round(dt, 2),
            "tps": round(ntok / dt, 2) if dt > 0 else None,
            "correct": NEEDLE in (text or "")}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--length", default="16k")
    ap.add_argument("--keep-ratio", type=float, default=0.3)
    ap.add_argument("--model", default="qwen3-0.6b",
                    help="hfshells 里的底座名（qwen3-0.6b / lfm2.5-350m）")
    ap.add_argument("--source", default="corpus",
                    choices=["corpus", "synthetic"])
    ap.add_argument("--nctx", type=int, default=8192,
                    help="对照组的截断长度（模拟端侧 nCtx）")
    ap.add_argument("--out", default="")
    args = ap.parse_args()

    import torch
    import x9_compress as x9
    from eval_bench import load_std

    text = x9.build_text(args.length, args.source, NEEDLE)
    kept, _idx, _n = x9.compress(text, "anchor", args.keep_ratio,
                                 keywords=[NEEDLE, "731"])

    model, tok, meta = load_std(args.model)
    dev = "cuda" if torch.cuda.is_available() else "cpu"
    if dev == "cpu":
        model = model.float()
    model.to(dev).eval()
    # 12-19 16:50 修：对照组要用**真实 tokenizer** 截到 nctx token（4.63 是平均值，
    # 本语料真实 2.57 字/token → 之前 8192×4.63 字符实际 ~14k token → 8GB 卡跑 1002s/OOM）
    _ids = tok(text, add_special_tokens=False)["input_ids"]
    truncated = tok.decode(_ids[-args.nctx:], skip_special_tokens=False)
    _ntok = lambda s: len(tok(s, add_special_tokens=False)["input_ids"])  # noqa: E731
    print(f"[x9local] 底座={args.model} dev={dev}；压缩后 ≈"
          f"{_ntok(kept)} tok（原始 ≈{_ntok(text)} tok）", flush=True)

    rows = []
    for tag, prompt in (("compressed", kept), ("truncated_control", truncated)):
        r = answer(model, tok, prompt + "\n\n" + QUESTION)
        r["case"] = tag
        r["chars"] = len(prompt)
        r["est_tokens"] = _ntok(prompt)
        r["needle_in_prompt"] = NEEDLE in prompt
        rows.append(r)
        print(f"[x9local] {tag}: 针在prompt={r['needle_in_prompt']} "
              f"答对={r['correct']} {r['tps']} tok/s "
              f"reply={r['text'][:50]!r}", flush=True)

    comp = next((r for r in rows if r["case"] == "compressed"), {})
    ctrl = next((r for r in rows if r["case"] == "truncated_control"), {})
    res = {"created": time.strftime("%Y-%m-%dT%H:%M:%S"),
           "model": args.model, "length": args.length,
           "keep_ratio": args.keep_ratio, "source": args.source,
           "nctx": args.nctx, "rows": rows,
           "summary": {"compressed_correct": comp.get("correct"),
                       "truncated_correct": ctrl.get("correct"),
                       "fidelity_gain": (bool(comp.get("correct"))
                                         and not ctrl.get("correct"))}}
    out = Path(args.out) if args.out else (OUT_DIR / "x9-local-e2e.json")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[x9local] 保真增益={res['summary']['fidelity_gain']} -> {out}",
          flush=True)


if __name__ == "__main__":
    main()
