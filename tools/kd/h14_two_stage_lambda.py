# -*- coding: utf-8 -*-
"""H14① 两段式 λ：prefill 关 adapter（读轻）→ decode 全开（写贵）。

E5a 已验「读轻」路由（开头 40 字即可判场景类别）。本任务验计算侧的两段式：
  prefill 阶段 model.disable_adapter()（省算力/少算一次 LoRA 增量）
  decode  阶段正常开 adapter（保输出质量）
三臂对比：①full（全程开）②two_stage（prefill 关/decode 开）③off（全程关，下界）。
判据：two_stage pass^5 >= full −1 场景，且 prefill 有可量化节省 -> PASS。

用法:
  tmp/kdenv/Scripts/python.exe -u tools/kd/h14_two_stage_lambda.py --smoke
  tmp/kdenv/Scripts/python.exe -u tools/kd/h14_two_stage_lambda.py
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
sys.path.insert(0, str(KD.parent / "model-eval"))
sys.path.insert(0, str(KD / "planix_lab"))
sys.path.insert(0, str(KD))

from grader import grade
from eval_bench import PromptRenderer

import torch

MODEL_DIR = ROOT / "tmp" / "hfshells" / "lfm3-1.7b"
ADAPTER = ROOT / "tmp" / "kd" / "adapters" / "lfm3-1.7b-repair"
CASES = KD / "cases-planability.json"
OUT = ROOT / "tmp" / "planixlab" / "eval_results" / "h14-two-stage.json"


def greedy(model, tok, rendered, max_new, device, mode):
    """自写贪心解码；mode = full / two_stage / off。返回 (text, prefill_sec, decode_sec)。"""
    ids = tok(rendered, return_tensors="pt", add_special_tokens=False).input_ids.to(device)
    eos_ids = set()
    for src in (getattr(model, "generation_config", None), tok):
        e = getattr(src, "eos_token_id", None)
        if isinstance(e, int):
            eos_ids.add(e)
        elif isinstance(e, (list, tuple)):
            eos_ids.update(x for x in e if isinstance(x, int))

    out_ids = []
    t0 = time.time()
    with torch.no_grad():
        if mode == "off" or mode == "two_stage":
            with model.disable_adapter():
                o = model(input_ids=ids, use_cache=True)
        else:
            o = model(input_ids=ids, use_cache=True)
        past = o.past_key_values
        t_pre = time.time() - t0
        nxt = o.logits[:, -1, :].argmax(-1, keepdim=True)
        tid = int(nxt.item())
        out_ids.append(tid)
        cur = nxt
        t1 = time.time()
        if tid not in eos_ids:
            for _ in range(max_new - 1):
                if mode == "off":
                    with model.disable_adapter():
                        o = model(input_ids=cur, past_key_values=past, use_cache=True)
                else:
                    o = model(input_ids=cur, past_key_values=past, use_cache=True)
                past = o.past_key_values
                nxt = o.logits[:, -1, :].argmax(-1, keepdim=True)
                tid = int(nxt.item())
                out_ids.append(tid)
                cur = nxt
                if tid in eos_ids:
                    break
        t_dec = time.time() - t1
    text = tok.decode(torch.tensor(out_ids), skip_special_tokens=True)
    return text, t_pre, t_dec, len(ids[0])


def main():
    smoke = "--smoke" in sys.argv[1:]
    device = "cuda" if torch.cuda.is_available() else "cpu"
    cases = json.loads(CASES.read_text(encoding="utf-8"))["cases"]
    if smoke:
        cases = cases[:2]
    max_new = 24 if smoke else 128
    print(f"[h14] smoke={smoke} device={device} cases={len(cases)}", flush=True)

    from transformers import AutoModelForCausalLM, AutoTokenizer
    from peft import PeftModel
    tok = AutoTokenizer.from_pretrained(str(MODEL_DIR), trust_remote_code=True)
    model = AutoModelForCausalLM.from_pretrained(
        str(MODEL_DIR), trust_remote_code=True, dtype=torch.bfloat16, use_kernels=False)
    # 不 merge：two_stage 需要运行时 disable/enable adapter（merge 后就没有开关了）
    model = PeftModel.from_pretrained(model, str(ADAPTER))
    model = model.to(device).eval()
    render = PromptRenderer(tok, "chat")

    arms = ("full", "two_stage", "off")
    table = {a: [] for a in arms}
    for mode in arms:
        for case in cases:
            rendered = render(case["prompt"])
            text, tp, td, n_in = greedy(model, tok, rendered, max_new, device, mode)
            ok, _ = grade(text, case.get("checks", []))
            table[mode].append({"id": case["id"], "ok": bool(ok),
                                "prefill_sec": round(tp, 3),
                                "decode_sec": round(td, 3),
                                "n_in": int(n_in), "text": text[:120]})
            print(f"[{mode}] {case['id']:<20} ok={ok} "
                  f"pre={tp:.2f}s dec={td:.2f}s", flush=True)

    def hits(m):
        return sum(1 for r in table[m] if r["ok"])

    n = len(cases)
    h = {m: hits(m) for m in arms}
    pre_full = sum(r["prefill_sec"] for r in table["full"]) / max(n, 1)
    pre_ts = sum(r["prefill_sec"] for r in table["two_stage"]) / max(n, 1)
    save = (pre_full - pre_ts) / pre_full if pre_full > 0 else 0.0
    res = {"name": "h14-two-stage", "smoke": smoke, "n_cases": n,
           "hits": h, "prefill_sec_full": round(pre_full, 3),
           "prefill_sec_two_stage": round(pre_ts, 3),
           "prefill_saving_ratio": round(save, 3),
           "detail": table,
           "evidence": {"hits": h, "prefill_saving_ratio": round(save, 3),
                        "n_cases": n}}
    if smoke or n < 3:
        res["verdict"] = "PARTIAL"
        res["notes"] = "冒烟模式，未达判据"
    elif h["two_stage"] >= h["full"] - 1 and save > 0.0:
        res["verdict"] = "PASS"
        res["notes"] = (f"two_stage {h['two_stage']}/{n}（full {h['full']}/{n}，"
                        f"off {h['off']}/{n}），prefill 省 {save:.0%}")
    else:
        res["verdict"] = "FAIL"
        res["notes"] = (f"two_stage {h['two_stage']}/{n} vs full {h['full']}/{n}，"
                        f"prefill 省 {save:.0%}（要求 >=full−1 且有节省）")
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[h14] 判据：{res['verdict']} — {res['notes']}", flush=True)
    print(f"[done] {OUT}", flush=True)


if __name__ == "__main__":
    main()
