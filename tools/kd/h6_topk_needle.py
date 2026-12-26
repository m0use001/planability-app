# -*- coding: utf-8 -*-
"""H6② 内容 top-k 索引 needle（= H18 原①，合并计此一项）。

不按位置滑窗，而按**内容重要性**只保留 top-k token，再问 needle。
降级口径（写进 notes）：逐层打分太贵，用**一次前向的中间层 hidden 与问题向量的
余弦相似度**给每个上下文 token 打分，保留 top-k 位置 + 问题/答案模板区，重建
被裁剪的输入后生成。

k 档：25% / 50%（上下文 token 数占比）。
判据：k=50% 命中率 >= full −1 个用例，且保留 token 数降 >=40% -> PASS。

用法:
  tmp/kdenv/Scripts/python.exe -u tools/kd/h6_topk_needle.py --smoke
  tmp/kdenv/Scripts/python.exe -u tools/kd/h6_topk_needle.py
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
from eval_bench import PromptRenderer, gen                  # noqa: E402

import torch                                                # noqa: E402, F401

MODEL_DIR = ROOT / "tmp" / "hfshells" / "lfm3-1.7b"
ADAPTER = ROOT / "tmp" / "kd" / "adapters" / "lfm3-1.7b-repair"
NEEDLE = ROOT / "tools" / "model-eval" / "cases-needle.json"
OUT = ROOT / "tmp" / "planixlab" / "eval_results" / "h6-topk-needle.json"
DEPTHS_K = (0.25, 0.50)
LAYER = 12          # 打分用中间层


def build_cases(smoke):
    allc = json.loads(NEEDLE.read_text(encoding="utf-8"))["cases"]
    return allc[:1] if smoke else allc


def pick_topk(model, tok, rendered, keep_ratio, device):
    """按中间层 hidden 与问题向量余弦相似度保留 top-k 位置，重建 token 序列。"""
    ids = tok(rendered, return_tensors="pt", add_special_tokens=False).input_ids.to(device)
    L = ids.shape[1]
    with torch.no_grad():
        o = model(ids, output_hidden_states=True, use_cache=False)
    h = o.hidden_states[LAYER][0]                     # (L, H)
    # 问题区 ≈ 最后 64 个 token（「根据上面的材料…」+ 模板尾巴）
    q = h[-min(64, L // 4):].mean(0)
    q = q / (q.norm() + 1e-6)
    hn = h / (h.norm(dim=-1, keepdim=True) + 1e-6)
    sim = (hn @ q).float()
    # 头部与尾部（模板/问题）恒保留，只对中间上下文做裁剪
    head = min(64, L // 10)
    tail = min(128, L // 6)
    mid = torch.arange(head, L - tail, device=device)
    k = max(1, int(len(mid) * keep_ratio))
    sel = torch.topk(sim[mid], k).indices.sort().values
    keep = torch.cat([torch.arange(0, head, device=device), mid[sel],
                      torch.arange(L - tail, L, device=device)]).unique(sorted=True)
    return ids[0, keep].unsqueeze(0), int(ids.shape[1]), int(keep.numel())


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
    max_new = 48 if smoke else 128
    print(f"[h6²] smoke={smoke} device={device} cases={[c['id'] for c in cases]}", flush=True)

    from transformers import AutoModelForCausalLM, AutoTokenizer
    tok = AutoTokenizer.from_pretrained(str(MODEL_DIR), trust_remote_code=True)
    model = AutoModelForCausalLM.from_pretrained(
        str(MODEL_DIR), trust_remote_code=True, dtype=torch.bfloat16, use_kernels=False)
    from peft import PeftModel
    model = PeftModel.from_pretrained(model, str(ADAPTER)).merge_and_unload()
    model = model.to(device).eval()
    render = PromptRenderer(tok, "chat")

    table = {}
    for ratio in DEPTHS_K:
        rows = []
        for case in cases:
            rendered = render(build_prompt(case))
            ids, n_orig, n_keep = pick_topk(model, tok, rendered, ratio, device)
            t0 = time.time()
            text, ntok, _ = gen(model, tok, tok.decode(ids[0], skip_special_tokens=False),
                                max_new=max_new)
            ok, details = grade(text, case.get("checks", []))
            rows.append({"id": case["id"], "ok": bool(ok),
                         "n_orig": n_orig, "n_keep": n_keep,
                         "sec": round(time.time() - t0, 1), "text": text[:120]})
            print(f"[k={ratio:.2f}] {case['id']:<12} ok={ok} "
                  f"{n_orig}->{n_keep} {rows[-1]['sec']}s", flush=True)
        table[f"k{int(ratio*100)}"] = rows

    # 对照：full 不裁剪（沿用 h6-mask-needle 的 hybrid 结果或现跑）
    full_rows = []
    for case in cases:
        rendered = render(build_prompt(case))
        text, ntok, _ = gen(model, tok, rendered, max_new=max_new)
        ok, _ = grade(text, case.get("checks", []))
        full_rows.append({"id": case["id"], "ok": bool(ok)})
        print(f"[full] {case['id']:<12} ok={ok}", flush=True)

    n = len(cases)
    k50 = table["k50"]
    hit50 = sum(1 for r in k50 if r["ok"])
    hit_full = sum(1 for r in full_rows if r["ok"])
    keep_ratio = (k50[0]["n_keep"] / k50[0]["n_orig"]) if k50 else 1.0
    res = {"name": "h6-topk-needle", "smoke": smoke, "layer": LAYER,
           "n_cases": n, "full_hit": hit_full,
           "k50_hit": hit50, "k25_hit": sum(1 for r in table["k25"] if r["ok"]),
           "keep_ratio_at_k50": round(keep_ratio, 3),
           "detail": {"full": full_rows, **table},
           "evidence": {"full_hit": hit_full, "k50_hit": hit50,
                        "keep_ratio": round(keep_ratio, 3)}}
    if smoke or n < 2:
        res["verdict"] = "PARTIAL"
        res["notes"] = "冒烟模式，未达判据"
    else:
        if hit50 >= hit_full - 1 and keep_ratio <= 0.6:
            res["verdict"] = "PASS"
            res["notes"] = (f"k=50% 命中 {hit50}/{n}（full {hit_full}/{n}），"
                            f"保留 token 比 {keep_ratio:.0%}")
        else:
            res["verdict"] = "FAIL"
            res["notes"] = (f"k=50% 命中 {hit50}/{n} vs full {hit_full}/{n}，"
                            f"保留比 {keep_ratio:.0%}（要求 >=full−1 且 <=60%）")
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[h6²] 判据：{res['verdict']} — {res['notes']}", flush=True)
    print(f"[done] {OUT}", flush=True)


if __name__ == "__main__":
    main()
