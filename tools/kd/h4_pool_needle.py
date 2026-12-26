# -*- coding: utf-8 -*-
"""H4① 软压缩记忆：固定步长池化 hidden 当软 token → needle 命中（零训练）。

做法：对输入 token 的 embedding 做固定步长 S 平均池化（每 S 个 token → 平均成
1 个软 token），用 inputs_embeds 前向（prefill），然后按正常贪心解码续写答案，
看 needle 是否仍命中。
S 档位：2 / 4 / 8。判据：S=4 命中 >= full−1 且 token 数降 >=60% -> PASS。

降级口径：若 LFM3 的 forward 不支持 inputs_embeds，退化为「步长 S 抽 token」并在
notes 写明。

用法:
  tmp/kdenv/Scripts/python.exe -u tools/kd/h4_pool_needle.py --smoke
  tmp/kdenv/Scripts/python.exe -u tools/kd/h4_pool_needle.py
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

from grader import grade                                    # noqa: E402
from run_eval import build_prompt                           # noqa: E402
from eval_bench import PromptRenderer                       # noqa: E402

import torch                                                # noqa: E402

MODEL_DIR = ROOT / "tmp" / "hfshells" / "lfm3-1.7b"
ADAPTER = ROOT / "tmp" / "kd" / "adapters" / "lfm3-1.7b-repair"
NEEDLE = ROOT / "tools" / "model-eval" / "cases-needle.json"
OUT = ROOT / "tmp" / "planixlab" / "eval_results" / "h4-pool-needle.json"
STEPS = (2, 4, 8)


def build_cases(smoke):
    allc = json.loads(NEEDLE.read_text(encoding="utf-8"))["cases"]
    return allc[:1] if smoke else allc


def decode_from_embeds(model, tok, ids, pool_s, max_new, device):
    """把输入 embedding 按步长 pool_s 平均池化后 prefill，再贪心解码。"""
    embed = model.get_input_embeddings()
    with torch.no_grad():
        emb = embed(ids)                                     # (1, L, D)
    L = emb.shape[1]
    n_blk = L // pool_s
    emb = emb[:, :n_blk * pool_s].view(1, n_blk, pool_s, -1).mean(dim=2)
    eos_ids = set()
    for src in (getattr(model, "generation_config", None), tok):
        e = getattr(src, "eos_token_id", None)
        if isinstance(e, int):
            eos_ids.add(e)
        elif isinstance(e, (list, tuple)):
            eos_ids.update(x for x in e if isinstance(x, int))
    out_ids = []
    with torch.no_grad():
        o = model(inputs_embeds=emb, use_cache=True)
        past = o.past_key_values
        nxt = o.logits[:, -1, :].argmax(-1, keepdim=True)
        tid = int(nxt.item())
        out_ids.append(tid)
        cur = nxt
        if tid in eos_ids:
            return tok.decode(torch.tensor(out_ids), skip_special_tokens=True), n_blk, L
        for _ in range(max_new - 1):
            o = model(input_ids=cur, past_key_values=past, use_cache=True)
            past = o.past_key_values
            nxt = o.logits[:, -1, :].argmax(-1, keepdim=True)
            tid = int(nxt.item())
            out_ids.append(tid)
            cur = nxt
            if tid in eos_ids:
                break
    return tok.decode(torch.tensor(out_ids), skip_special_tokens=True), n_blk, L


def main():
    smoke = "--smoke" in sys.argv[1:]
    device = "cuda" if torch.cuda.is_available() else "cpu"
    chars_override = 0
    for a in sys.argv[1:]:
        if a.startswith("--chars="):
            chars_override = int(a.split("=")[1])
    cases = build_cases(smoke)
    if chars_override:
        for c in cases:
            c["context"]["target_chars"] = chars_override
    max_new = 48 if smoke else 96
    print(f"[h4] smoke={smoke} device={device} cases={[c['id'] for c in cases]}", flush=True)

    from transformers import AutoModelForCausalLM, AutoTokenizer
    tok = AutoTokenizer.from_pretrained(str(MODEL_DIR), trust_remote_code=True)
    model = AutoModelForCausalLM.from_pretrained(
        str(MODEL_DIR), trust_remote_code=True, dtype=torch.bfloat16, use_kernels=False)
    from peft import PeftModel
    model = PeftModel.from_pretrained(model, str(ADAPTER)).merge_and_unload()
    model = model.to(device).eval()
    render = PromptRenderer(tok, "chat")

    # 支持性探测
    import inspect
    sig = inspect.signature(type(model).forward)
    has_ie = "inputs_embeds" in sig.parameters
    print(f"[h4] forward 支持 inputs_embeds = {has_ie}", flush=True)

    from eval_bench import gen
    full_rows = []
    for case in cases:
        rendered = render(build_prompt(case))
        ids0 = tok(rendered, return_tensors="pt",
                   add_special_tokens=False).input_ids
        t0 = time.time()
        if has_ie:
            text, nb, L = decode_from_embeds(model, tok, ids0.to(device), 1, max_new, device)
        else:
            text, _, _ = gen(model, tok, rendered, max_new=max_new)
            nb, L = 0, ids0.shape[1]
        ok, _ = grade(text, case.get("checks", []))
        full_rows.append({"id": case["id"], "ok": bool(ok), "L": int(L)})
        print(f"[full] {case['id']:<12} ok={ok} L={L} {time.time()-t0:.1f}s", flush=True)

    table = {}
    for s in STEPS:
        rows = []
        for case in cases:
            rendered = render(build_prompt(case))
            ids0 = tok(rendered, return_tensors="pt",
                       add_special_tokens=False).input_ids.to(device)
            t0 = time.time()
            if has_ie:
                text, nb, L = decode_from_embeds(model, tok, ids0, s, max_new, device)
            else:
                # 降级：步长抽 token
                sub = ids0[0, ::s].unsqueeze(0)
                text, _, _ = gen(model, tok, tok.decode(sub[0], skip_special_tokens=False),
                                 max_new=max_new)
                nb, L = sub.shape[1], ids0.shape[1]
            ok, _ = grade(text, case.get("checks", []))
            rows.append({"id": case["id"], "ok": bool(ok),
                         "n_keep": int(nb), "n_orig": int(L),
                         "sec": round(time.time() - t0, 1), "text": text[:80]})
            print(f"[S={s}] {case['id']:<12} ok={ok} {L}->{nb} {rows[-1]['sec']}s", flush=True)
        table[f"s{s}"] = rows

    n = len(cases)
    hit_full = sum(1 for r in full_rows if r["ok"])
    s4 = table["s4"]
    hit4 = sum(1 for r in s4 if r["ok"])
    ratio4 = (s4[0]["n_keep"] / s4[0]["n_orig"]) if s4 and s4[0]["n_orig"] else 1.0
    notes_extra = "" if has_ie else "（降级口径：步长抽 token，非真平均池化）"
    res = {"name": "h4-pool-needle", "smoke": smoke,
           "inputs_embeds_supported": bool(has_ie), "n_cases": n,
           "full_hit": hit_full, "s4_hit": hit4,
           "s2_hit": sum(1 for r in table["s2"] if r["ok"]),
           "s8_hit": sum(1 for r in table["s8"] if r["ok"]),
           "ratio_s4": round(ratio4, 3),
           "detail": {"full": full_rows, **table},
           "evidence": {"full_hit": hit_full, "s4_hit": hit4,
                        "ratio_s4": round(ratio4, 3),
                        "inputs_embeds_supported": bool(has_ie)}}
    if smoke or n < 2:
        res["verdict"] = "PARTIAL"
        res["notes"] = "冒烟模式，未达判据" + notes_extra
    elif hit4 >= hit_full - 1 and ratio4 <= 0.4:
        res["verdict"] = "PASS"
        res["notes"] = (f"S=4 命中 {hit4}/{n}（full {hit_full}/{n}），"
                        f"token 保留比 {ratio4:.0%}" + notes_extra)
    else:
        res["verdict"] = "FAIL"
        res["notes"] = (f"S=4 命中 {hit4}/{n} vs full {hit_full}/{n}，"
                        f"保留比 {ratio4:.0%}（要求 >=full−1 且 <=40%）" + notes_extra)
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[h4] 判据：{res['verdict']} — {res['notes']}", flush=True)
    print(f"[done] {OUT}", flush=True)


if __name__ == "__main__":
    main()
