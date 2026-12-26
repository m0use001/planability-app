# -*- coding: utf-8 -*-
"""Planix-Lab 长上下文 needle 探针（通用变体版，2026-12-17）。

1.7B 的 h4/h6 needle 脚本是单实验专用的；本脚本把 needle 评测做成**对任意
--variant / --std-model 通用**的统一入口（族 7 长上下文专项的评测骨架）：

  - 用例：tools/model-eval/cases-needle.json（8k/16k）+ cases-needle-long.json
    （32k/64k/128k）+ 现场合成 256k（复用 128k 的 seed/needle/question，
    target_chars=347000 ≈ 0.738 token/字 口径）
  - 口径与 eval_bench v2.2 一致：PromptRenderer chat 模板（含 BOS/非思考）
    + 自写贪心 gen + grader 规则判分
  - 每档记录：命中、prompt_tokens、out_tokens、elapsed_s、KV 估算（仅 attention 层）
  - 输出：tmp/planixlab/eval_results/needle-<name>.json

判据（0.5B 实验线族 7 / X2 探索口径）：
  8K→256K 平坦度衰减 ≤10pp；KV ≤300MB（真机口径）；TTFT≤60s（读轻路后）。
  ⚠️ 8GB 卡全注意力长档会 OOM；先用 --lengths 8k,16k 冒烟，再逐档放大。

用法:
  python needle_variant.py --variant convloop --lengths 8k,16k
  python needle_variant.py --std-model lfm2.5-350m --lengths 8k,16k,32k
"""
from __future__ import annotations

import argparse
import copy
import io
import json
import os
import sys
import time
from pathlib import Path

os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")
os.environ.setdefault("PYTORCH_CUDA_ALLOC_CONF", "expandable_segments:True")

try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:  # noqa: BLE001
    sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8",
                                  errors="replace")

LAB = Path(__file__).resolve().parent
ROOT = LAB.parent.parent.parent
sys.path.insert(0, str(LAB))
sys.path.insert(0, str(ROOT / "tools" / "model-eval"))

import torch  # noqa: E402
import eval_bench as eb  # noqa: E402
from grader import grade  # noqa: E402
import lc_tasks  # noqa: E402

OUT_DIR = ROOT / "tmp" / "planixlab" / "eval_results"


def build_prompt(case: dict) -> str:
    """与 tools/model-eval/run_eval.py 的 build_prompt 逐字一致（就地复制免耦合）。"""
    ctx = case.get("context")
    if not ctx:
        return case["prompt"]
    seed = ctx["seed"]
    target = int(ctx.get("target_chars", 8000))
    if not seed:
        raise ValueError("context.seed required")
    text = (seed * (target // max(1, len(seed)) + 1))[:target]
    needle = ctx.get("needle", "")
    pos = int(len(text) * 0.55)
    text = text[:pos] + "\n" + needle + "\n" + text[pos:]
    return text + "\n\n" + ctx["question"]


def load_cases(lengths):
    cases = {}
    for p in (ROOT / "tools" / "model-eval" / "cases-needle.json",
              ROOT / "tools" / "model-eval" / "cases-needle-long.json"):
        if p.exists():
            d = json.loads(p.read_text(encoding="utf-8"))
            for c in d.get("cases", []):
                cases[c["id"]] = c
    if "needle_128k" in cases and "needle_256k" not in cases:
        c = copy.deepcopy(cases["needle_128k"])
        c["id"] = "needle_256k"
        c["context"]["target_chars"] = 347000
        cases["needle_256k"] = c
    out = []
    for L in lengths:
        cid = f"needle_{L}"
        if cid in cases:
            out.append(cases[cid])
        else:
            print(f"[needle] 未找到用例 {cid}（可选 "
                  f"{sorted(k for k in cases if k.startswith('needle_'))}）",
                  flush=True)
    return out


def _kv_attn_per_token(model):
    """仅 attention 层（+ kv_share 折半）的 KV B/token 准确口径。"""
    cfg = model.config
    base = getattr(cfg, "base_config", None) or {}
    lt = getattr(cfg, "layer_types", None) or base.get("layer_types")
    n_layers = getattr(cfg, "num_hidden_layers", 0) or base.get("num_hidden_layers", 0)
    n_attn = sum(1 for t in lt if "attention" in str(t)) if lt else n_layers
    if getattr(cfg, "kv_share", False):
        n_attn = max(1, n_attn // 2)
    n_kv = (getattr(cfg, "num_key_value_heads", None)
            or base.get("num_key_value_heads"))
    head_dim = getattr(cfg, "head_dim", None) or base.get("head_dim")
    hidden = getattr(cfg, "hidden_size", None) or base.get("hidden_size")
    n_heads = (getattr(cfg, "num_attention_heads", None)
               or base.get("num_attention_heads"))
    if head_dim is None and hidden and n_heads:
        head_dim = hidden // n_heads
    if not (n_attn and n_kv and head_dim):
        return None
    return n_attn * n_kv * head_dim * 2 * 2


def main():
    ap = argparse.ArgumentParser()
    g = ap.add_mutually_exclusive_group(required=True)
    g.add_argument("--variant")
    g.add_argument("--std-model")
    ap.add_argument("--lengths", default="8k,16k",
                    help="逗号分隔，如 8k,16k,32k,64k,128k,256k")
    ap.add_argument("--suite", choices=["needle", "agg", "both"], default="needle",
                    help="needle=单针用例；agg=13 聚合任务（RULER 式）；both=两者")
    ap.add_argument("--max-new", type=int, default=0, help=">0 覆盖用例 max_tokens")
    ap.add_argument("--device", choices=["auto", "cpu", "cuda"], default="auto")
    ap.add_argument("--name", default="")
    ap.add_argument("--out", default="")
    ap.add_argument("--attn-mode", default="full",
                    choices=["full", "sliding", "hybrid"],
                    help="attention 档位（LC3）：full=全注意；sliding=全滑窗；"
                         "hybrid=每 interval 层一个全注意层")
    ap.add_argument("--attn-window", type=int, default=4096, help="滑窗大小")
    ap.add_argument("--attn-interval", type=int, default=4,
                    help="hybrid 档：每几层保留一个全注意层")
    ap.add_argument("--allow-untrained", action="store_true",
                    help="允许未训练变体（结果名加 -untrained）")
    args = ap.parse_args()

    lengths = [x.strip().lower() for x in args.lengths.split(",") if x.strip()]
    cases = []
    if args.suite in ("needle", "both"):
        cases += [{**c, "family": "needle"} for c in load_cases(lengths)]
    if args.suite in ("agg", "both"):
        cases += lc_tasks.build_aggregate_cases(lengths)
    if not cases:
        raise SystemExit("没有可用用例（检查 --lengths / --suite）")

    if args.variant:
        # 12-17 门：未训练变体不跑全量（统一 variant_loader.require_trained）
        import variant_loader
        _, _, _, _name = variant_loader.require_trained(
            args.variant, allow_untrained=getattr(args, "allow_untrained", False),
            result_name=args.name)
        if _name and not args.name:
            args.name = _name
        model, tok, meta = eb.load_variant(args.variant)
        name = args.name or args.variant
    else:
        if args.attn_mode != "full":
            # LC3：attention 档位切换（权重零改动，仅 config 层类型变）
            import lc_attn_modes
            model, tok, meta = lc_attn_modes.load_std_attn_mode(
                args.std_model, args.attn_mode, args.attn_window,
                args.attn_interval)
            meta = {**meta, "attn_mode": args.attn_mode,
                    "attn_window": args.attn_window,
                    "attn_interval": args.attn_interval}
        else:
            model, tok, meta = eb.load_std(args.std_model)
        name = args.name or (f"std-{args.std_model}"
                             + ("" if args.attn_mode == "full"
                                else f"-{args.attn_mode}"))
    dev = ("cpu" if args.device == "cpu" or
           (args.device == "auto" and not torch.cuda.is_available()) else "cuda")
    if dev == "cpu":
        model = model.float()
    model.to(dev).eval()
    try:
        render = eb.PromptRenderer(tok, "chat")
    except SystemExit:
        render = eb.PromptRenderer(tok, "raw")
    kv_per_tok = _kv_attn_per_token(model)
    print(f"[needle] {name} dev={dev} kv_attn={kv_per_tok} B/tok "
          f"cases={[c['id'] for c in cases]}", flush=True)

    out_cases = []
    _oom_len = None          # 12-18：某长度 OOM 后，同长度其余 case 直接跳过
    # 12-18 10:30：**长度预检**——8GB 卡上 loop 变体的 16k 上下文要 14.3GB，
    # 实测它不是「抛 OOM」而是**卡在巨量分配的过程中**（GPU 100% 死磕、几分钟无输出，
    # 队列停摆）。所以在**尝试之前**就按 KV 需求估算，超预算直接跳过。
    _free_b = 0
    if dev == "cuda" and torch.cuda.is_available():
        try:
            _free_b = torch.cuda.mem_get_info()[0]
        except Exception:  # noqa: BLE001
            _free_b = 0
    for case in cases:
        # 预检：估算该 case 的 KV 占用（kv_per_tok × 目标 token 数）
        _est_tok = 0
        try:
            _L = str(case.get("length") or "")
            if _L.endswith("k"):
                _est_tok = int(float(_L[:-1]) * 1024)
        except Exception:  # noqa: BLE001
            _est_tok = 0
        if (_free_b and _est_tok and kv_per_tok):
            _need = _est_tok * kv_per_tok
            if _need > _free_b * 0.7:
                out_cases.append({
                    "id": case["id"], "family": case.get("family", "needle"),
                    "task": case.get("task"), "length": case.get("length"),
                    "ok": False, "skipped_oom": True,
                    "error": (f"skipped: 预检显存不足（需≈{_need/1e9:.1f}GB > "
                              f"可用 {_free_b/1e9:.1f}GB 的 70%）")})
                print(f"[needle] {case['id']}: SKIP（预检显存不足："
                      f"需≈{_need/1e9:.1f}GB）", flush=True)
                continue
        if _oom_len is not None and case.get("length") == _oom_len:
            out_cases.append({"id": case["id"],
                              "family": case.get("family", "needle"),
                              "task": case.get("task"),
                              "length": case.get("length"),
                              "ok": False, "skipped_oom": True,
                              "error": "skipped: 同长度先例 OOM（本卡显存不足）"})
            print(f"[needle] {case['id']}: SKIP（同长度 OOM）", flush=True)
            continue
        cid = case["id"]
        max_new = args.max_new or int(case.get("max_tokens", 48))
        t0 = time.time()
        rec = {"id": cid, "family": case.get("family", "needle"),
               "task": case.get("task"), "length": case.get("length"),
               "max_new": max_new}
        try:
            prompt = build_prompt(case)
            rendered = render(prompt)
            try:
                rec["prompt_tokens"] = len(tok(rendered, add_special_tokens=False).input_ids)
            except Exception:  # noqa: BLE001
                rec["prompt_tokens"] = None
            text, ntok_out, early = eb.gen(model, tok, rendered, max_new=max_new)
            ok, details = grade(text or "", case.get("checks", []))
            dt = time.time() - t0
            rec.update({
                "ok": bool(ok),
                "out_tokens": int(ntok_out),
                "early_stopped": bool(early),
                "elapsed_s": round(dt, 2),
                "kv_est_bytes": (kv_per_tok * (rec["prompt_tokens"] + ntok_out)
                                 if (kv_per_tok and rec.get("prompt_tokens")) else None),
                "reply": (text or "")[:200],
                "details": [str(d) for d in (details or [])][:4],
            })
            print(f"[needle] {cid}: {'HIT' if ok else 'MISS'} "
                  f"ptoks={rec['prompt_tokens']} otoks={ntok_out} "
                  f"{dt:.1f}s reply={rec['reply'][:60]!r}", flush=True)
        except Exception as e:  # noqa: BLE001
            rec.update({"ok": False, "error": f"{type(e).__name__}: {e}",
                        "elapsed_s": round(time.time() - t0, 2)})
            print(f"[needle] {cid}: ERROR {rec['error']}", flush=True)
            if torch.cuda.is_available():
                try:
                    torch.cuda.empty_cache()
                except Exception:  # noqa: BLE001
                    pass
            # 12-18：8GB 卡跑 loop 变体的 16k 上下文要 14.3GB → **必然 OOM**。
            # 旧行为是「这个 case OOM 后，下一个同长度 case 继续尝试同样的巨量分配」
            # → 反复失败 + 每次分配尝试都很慢 → 实测卡死 21 分钟无输出。
            # 现在：一旦某长度 OOM，**同长度的其余 case 直接跳过**（记 skipped_oom）。
            if "out of memory" in str(e).lower():
                _oom_len = case.get("length")
                print(f"[needle] 长度 {_oom_len} 在本卡显存不足 → "
                      f"该长度剩余 case 全部跳过", flush=True)
        out_cases.append(rec)

    passed = sum(1 for c in out_cases if c.get("ok"))
    by_suite = {}
    for c in out_cases:
        fam = c.get("family", "needle")
        s = by_suite.setdefault(fam, {"passed": 0, "total": 0})
        s["total"] += 1
        s["passed"] += 1 if c.get("ok") else 0
    res = {
        "name": name,
        "meta": {**meta, "device": dev, "probe": "needle_variant v2 (2026-12-17)",
                 "suite": args.suite,
                 "created": time.strftime("%Y-%m-%dT%H:%M:%S"),
                 "renderer": render.props() if hasattr(render, "props") else None,
                 "kv_attn_bytes_per_token": kv_per_tok},
        "summary": {"passed": passed, "total": len(out_cases),
                    "by_suite": by_suite,
                    "by_id": {c["id"]: bool(c.get("ok")) for c in out_cases}},
        "cases": out_cases,
    }
    # 12-17 修：agg suite 原先也写 needle-<name>.json → 与单针结果互相覆盖
    # （实测：full 的 agg13 把先前 8k needle 结果冲掉）。单针与聚合分开落盘。
    if args.out:
        out = Path(args.out)
    elif args.suite == "agg":
        out = OUT_DIR / f"lcagg-{name}.json"
    else:
        out = OUT_DIR / f"needle-{name}.json"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] {passed}/{len(out_cases)} -> {out}", flush=True)


if __name__ == "__main__":
    main()
