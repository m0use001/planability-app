# -*- coding: utf-8 -*-
"""H6① 位置杂交：attention 掩码三档跑 needle（need-in-middle）+ KV 占用。

LFM3 原生就是混合架构：24 层里 conv / full_attention / sliding_attention 交替
（config.layer_types），sliding_window=256。本实验把它改成三档：
  full    = 所有非 conv 层全改 full_attention（全注意力上界）
  sliding = 所有非 conv 层改 sliding_attention，窗口放大到 --window（默认 4096）
  hybrid  = 原样（原生混合，作对照）
判据：hybrid 命中率不掉出 full −1 个用例，且 KV 占用降 >=50% -> PASS。

KV 占用口径：full 档每层可看全部 L 个 token；sliding/hybrid 档每层只看
min(L, window) 个（conv 层按 conv_L_cache 固定）。用「平均可见 token 数 × 层数」
当相对占用，报告里给绝对数与百分比。

用法:
  tmp/kdenv/Scripts/python.exe -u tools/kd/h6_mask_needle.py --smoke
  tmp/kdenv/Scripts/python.exe -u tools/kd/h6_mask_needle.py            # 完整 8k+16k
"""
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
KD = Path(__file__).resolve().parent
ROOT = KD.parent.parent
sys.path.insert(0, str(KD.parent / "model-eval"))          # grader.py
sys.path.insert(0, str(KD / "planix_lab"))                  # eval_bench.PromptRenderer
sys.path.insert(0, str(KD))                                 # 复用 build_prompt

from grader import grade                                    # noqa: E402
from run_eval import build_prompt                           # noqa: E402
from eval_bench import PromptRenderer, gen                 # noqa: E402

import torch                                                # noqa: E402
from transformers import AutoModelForCausalLM, AutoTokenizer  # noqa: E402

MODEL_DIR = ROOT / "tmp" / "hfshells" / "lfm3-1.7b"
ADAPTER = ROOT / "tmp" / "kd" / "adapters" / "lfm3-1.7b-repair"
NEEDLE = ROOT / "tools" / "model-eval" / "cases-needle.json"
OUT = ROOT / "tmp" / "planixlab" / "eval_results" / "h6-mask-needle.json"


def build_cases(smoke):
    allc = json.loads(NEEDLE.read_text(encoding="utf-8"))["cases"]
    if smoke:
        return allc[:1]
    return allc


def apply_layer_types(model, mode, window):
    """改 config.layer_types 并重建 attention 的 sliding_window。"""
    cfg = model.config
    lt = list(cfg.layer_types)
    changed = 0
    for i, t in enumerate(lt):
        if t == "conv":
            continue                      # conv 层不动（LFM3 结构层）
        if mode == "full" and t != "full_attention":
            lt[i] = "full_attention"
            changed += 1
        elif mode == "sliding" and t != "sliding_attention":
            lt[i] = "sliding_attention"
            changed += 1
        # hybrid = 原样
    cfg.layer_types = lt
    # attention 模块在 __init__ 时按 layer_types 缓存了 sliding_window，要同步改
    for i, layer in enumerate(model.model.layers):
        attn = getattr(layer, "self_attn", None)
        if attn is None:
            continue
        want = window if lt[i] == "sliding_attention" else None
        if hasattr(attn, "sliding_window"):
            attn.sliding_window = want
    return changed


def kv_cost(model, mode, window, seq_len):
    """相对 KV 占用：所有层「平均可见 token 数」之和。"""
    cfg = model.config
    conv_cache = getattr(cfg, "conv_L_cache", 7)
    total = 0
    for t in cfg.layer_types:
        if t == "conv":
            total += conv_cache
        elif t == "sliding_attention":
            total += min(seq_len, window)
        else:
            total += seq_len
    return total


def run_mode(model, tok, cases, mode, window, max_new, chars_override=0):
    results = []
    render = PromptRenderer(tok, "chat")     # instruct 模型必须套对话模板，否则输出空
    for case in cases:
        if chars_override:
            case = json.loads(json.dumps(case))   # 深拷贝，防改原对象
            case["context"]["target_chars"] = chars_override
        prompt = build_prompt(case)
        rendered = render(prompt)
        seq_len = tok(rendered, return_tensors="pt",
                      add_special_tokens=False).input_ids.shape[1]
        t0 = time.time()
        text, ntok, _early = gen(model, tok, rendered, max_new=max_new)
        ok, details = grade(text, case.get("checks", []))
        failed = [d for d in details if not getattr(d, "passed", True)]
        results.append({"id": case["id"], "ok": bool(ok),
                        "seq_len": seq_len,
                        "kv": kv_cost(model, mode, window, seq_len),
                        "sec": round(time.time() - t0, 1),
                        "text": text[:200],
                        "failed": [str(d) for d in failed]})
        print(f"[{mode}] {case['id']:<14} ok={ok} "
              f"seq={seq_len} kv={results[-1]['kv']} {results[-1]['sec']}s",
              flush=True)
    return results


def main():
    smoke = "--smoke" in sys.argv[1:]
    window = 4096
    chars_override = 0
    for a in sys.argv[1:]:
        if a.startswith("--window="):
            window = int(a.split("=")[1])
        if a.startswith("--chars="):
            chars_override = int(a.split("=")[1])
    device = "cuda" if torch.cuda.is_available() else "cpu"
    cases = build_cases(smoke)
    max_new = 64 if smoke else 128
    print(f"[h6] smoke={smoke} device={device} window={window} "
          f"cases={[c['id'] for c in cases]}", flush=True)

    tok = AutoTokenizer.from_pretrained(str(MODEL_DIR), trust_remote_code=True)
    model = AutoModelForCausalLM.from_pretrained(
        str(MODEL_DIR), trust_remote_code=True, dtype=torch.bfloat16, use_kernels=False)
    from peft import PeftModel
    model = PeftModel.from_pretrained(model, str(ADAPTER)).merge_and_unload()
    model = model.to(device).eval()
    print(f"[h6] 原生 layer_types = {model.config.layer_types}", flush=True)

    modes = ["hybrid", "full", "sliding"] if not smoke else ["hybrid"]
    table = {}
    for m in modes:
        changed = apply_layer_types(model, m, window)
        print(f"[h6] mode={m} 改了 {changed} 层", flush=True)
        table[m] = run_mode(model, tok, cases, m, window, max_new, chars_override)

    # 判据
    hit = {m: sum(1 for r in table[m] if r["ok"]) for m in table}
    n = len(cases)
    base_kv = table.get("hybrid", table[modes[0]])[0]["kv"] if cases else 0
    # full 档 KV 当上界；hybrid/sliding 相对它降多少
    full_kv = table["full"][0]["kv"] if "full" in table else base_kv
    res = {"name": "h6-mask-needle", "smoke": smoke, "window": window,
           "n_cases": n, "hits": hit, "chars_override": chars_override,
           "layer_types": model.config.layer_types,
           "kv_full": full_kv,
           "kv": {m: table[m][0]["kv"] for m in table if table[m]},
           "detail": table, "evidence": {}}

    if "full" in hit and "hybrid" in hit:
        kv_drop = 1 - (res["kv"].get("hybrid", full_kv) / max(full_kv, 1))
        ok_no_drop = hit["hybrid"] >= hit["full"] - 1
        res["evidence"] = {"hit_hybrid": hit["hybrid"], "hit_full": hit["full"],
                           "hit_sliding": hit.get("sliding"),
                           "kv_drop_hybrid_vs_full": round(kv_drop, 3)}
        if smoke:
            res["verdict"] = "PARTIAL"
            res["notes"] = "冒烟只跑 1 个用例，未达判据"
        elif ok_no_drop and kv_drop >= 0.5:
            res["verdict"] = "PASS"
            res["notes"] = (f"hybrid {hit['hybrid']}/{n} 不掉出 full−1，"
                            f"KV 降 {kv_drop:.0%}")
        else:
            res["verdict"] = "FAIL"
            res["notes"] = (f"hybrid {hit['hybrid']}/{n} vs full {hit['full']}/{n}，"
                            f"KV 降 {kv_drop:.0%}（要求 >=50% 且不掉出 full−1）")
    else:
        res["verdict"] = "PARTIAL"
        res["notes"] = "冒烟模式，只跑了 hybrid"

    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[h6] hits={hit}", flush=True)
    print(f"[h6] 判据：{res['verdict']} — {res['notes']}", flush=True)
    print(f"[done] {OUT}", flush=True)


if __name__ == "__main__":
    main()
