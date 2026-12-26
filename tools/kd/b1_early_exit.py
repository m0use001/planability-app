# -*- coding: utf-8 -*-
"""1c H3 早退上界（logit-lens 代理，零训练）：
teacher-forcing 下，把第 k 层 hidden 经 final_norm+lm_head 投影，与全深度逐位对比，
统计「答案 token 前缀一致率」——若某题在第 k 层就 100% 一致，说明该题存在第 k 层早退空间。
判据（计划原文）：24 层里没有任何中间层能维持 pass^5>=0.867 → 早退无收益。
（代理口径：贪心一致率 100% ≈ 该层可独立答对；不是真 exit-head，是上界摸查。）
用法: tmp/kdenv4/Scripts/python.exe -u tools/kd/b1_early_exit.py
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

MODEL_DIR = KD.parent.parent / "tmp" / "hfshells" / "lfm3-1.7b"       # 底座（含 custom 代码）
ADAPTER = KD.parent.parent / "tmp" / "kd" / "adapters" / "lfm3-1.7b-repair"  # repair v1
CASES = json.loads((KD / "cases-planability.json").read_text(encoding="utf-8"))["cases"]
OUT = KD.parent.parent / "tmp" / "planixlab" / "eval_results" / "b1-early-exit.json"
DEPTHS = [6, 12, 18, 21]


def main():
    tok = AutoTokenizer.from_pretrained(str(MODEL_DIR), trust_remote_code=True)
    model = AutoModelForCausalLM.from_pretrained(
        str(MODEL_DIR), trust_remote_code=True, dtype=torch.bfloat16,
        use_kernels=False)
    from peft import PeftModel
    model = PeftModel.from_pretrained(model, str(ADAPTER)).merge_and_unload()
    model = model.to("cuda").eval()
    inner = model.model
    layers = getattr(inner, "layers", None)
    norm = getattr(inner, "embedding_norm", None)   # Lfm3Model 末端 norm 就叫这名
    lm_head = model.lm_head
    n_layers = len(layers)
    print(f"layers={n_layers} norm={type(norm).__name__}")
    render = __import__("eval_bench").PromptRenderer(tok, "chat")
    res = {"name": "b1-early-exit", "n_layers": n_layers, "depths": DEPTHS, "cases": []}
    for case in CASES:
        ids = tok(render(case["prompt"]), return_tensors="pt").input_ids.to("cuda")
        with torch.no_grad():
            gen_out = model.generate(ids, max_new_tokens=case.get("max_tokens", 384),
                                     do_sample=False,
                                     eos_token_id=[tok.eos_token_id, tok.convert_tokens_to_ids("<|endoftext|>")])
        ans = gen_out[0][ids.shape[1]:]
        if ans.numel() == 0:
            continue
        full = torch.cat([ids[0], ans]).unsqueeze(0)
        with torch.no_grad():
            hs = model(full, output_hidden_states=True, use_cache=False).hidden_states  # n+1
        n_ans = ans.numel()
        # 每层：对答案区每个位置 j，比 argmax(hs[k][0, P+j-1]) 与 token[P+j]
        P = full.shape[1] - n_ans          # 第一个答案 token 的下标
        row = {"id": case["id"], "ans_len": int(n_ans)}
        # 全深度自身一致率（自检，应≈1，否则 lm_head 口径有偏）
        for k in DEPTHS + [n_layers]:
            h = hs[min(k, n_layers)][0]
            pre_norm = k < n_layers              # hs[-1] 已过 embedding_norm
            agree, pref, counting = 0, 0, True
            for j in range(n_ans):
                tgt = int(full[0, P + j])                      # 答案第 j 个 token
                x = h[P + j - 1].unsqueeze(0)          # 保持 bf16，与 lm_head 权重同 dtype
                with torch.no_grad():
                    lg = lm_head(norm(x) if pre_norm else x)
                pred = int(lg.argmax(-1))
                agree += int(pred == tgt)
                if counting and pred == tgt:
                    pref += 1
                else:
                    counting = False
            row[f"agree@{k}"] = round(agree / n_ans, 3)
            row[f"pref@{k}"] = pref
        res["cases"].append(row)
        print(f"[ee] {case['id']:<18} len={n_ans:<3} " +
              " ".join(f"d{k}={row['agree@'+str(k)]:.2f}/p{row['pref@'+str(k)]}" for k in DEPTHS) +
              f" full={row['agree@'+str(n_layers)]:.2f}", flush=True)
    for k in DEPTHS:
        full_agree = sum(1 for c in res["cases"] if c[f"agree@{k}"] >= 0.999)
        res[f"depth{k}_full_cases"] = full_agree
        print(f"[summary] 深度 {k}: 完全可早退场景 {full_agree}/{len(res['cases'])}")
    OUT.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] {OUT}")


if __name__ == "__main__":
    main()
