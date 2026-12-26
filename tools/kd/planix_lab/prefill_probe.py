# -*- coding: utf-8 -*-
"""Planix-Lab prefill 吞吐探针（2026-12-17）。

**为什么要有**：用户 12-17 明确「prefill 速度也是要提升的参数（能不能靠架构实现）」。
但「要快」如果没有**可测口径**就只是一句愿望——现有 eval_bench.latency 只测短 prompt 的
首 token 时延（first_token_p50_ms），**测不到长上下文 prefill 墙**（端侧 256K 的真墙）。

本探针测三件事（全部与训练无关，纯推理）：
  1. **prefill 吞吐 tok/s** = 输入 token 数 / 单次 forward 墙钟（不含 decode）
  2. **prefill TTFT**（等价首 token 时延，纯 prefill 路径）
  3. **峰值显存**（torch.cuda.max_memory_allocated）——长上下文的第二道墙

口径：
  - 语料取 `tmp/kd/public_corpus.jsonl` **头部**（各来源块前 80% 区，**避开 PPL 留出区**，
    这里只测速度不测质量，但口径仍保持干净）
  - 一次 forward、`use_cache=False`（=纯 prefill，不写 KV 也不做 decode）
  - 每档预热 1 次、测 2 次取中位数
  - OOM 捕获并记录（不崩整个脚本），后续档位跳过

用法:
  python prefill_probe.py --variant convloop --lengths 1k,4k,8k,16k
  python prefill_probe.py --std-model lfm2.5-350m --lengths 8k,32k
产物: tmp/planixlab/eval_results/prefill-<name>.json
"""
from __future__ import annotations

import argparse
import io
import json
import os
import statistics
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

OUT_DIR = ROOT / "tmp" / "planixlab" / "eval_results"
CORPUS = ROOT / "tmp" / "kd" / "public_corpus.jsonl"


def load_corpus_text(target_chars=400_000, max_docs=4000):
    """读语料**头部**拼长文本（避开 PPL 留出区：文件按来源分块，前部=非留出区）。"""
    parts = []
    total = 0
    with CORPUS.open("rb") as f:
        for i, line in enumerate(f):
            if i >= max_docs or total >= target_chars:
                break
            try:
                r = json.loads(line.decode("utf-8"))
            except (ValueError, UnicodeDecodeError):
                continue
            for m in r.get("messages") or []:
                c = m.get("content")
                if isinstance(c, str) and c:
                    parts.append(c)
                    total += len(c)
                    if total >= target_chars:
                        break
    return "\n".join(parts)


def token_budgets(spec):
    """'1k,4k,16k' -> [1024, 4096, 16384]"""
    out = []
    for x in spec.split(","):
        x = x.strip().lower()
        if not x:
            continue
        mult = {"k": 1024, "m": 1024 * 1024}.get(x[-1], 1024)
        try:
            n = int(float(x[:-1]) * mult) if x[-1] in "km" else int(x)
        except ValueError:
            continue
        out.append(n)
    return out


def main():
    ap = argparse.ArgumentParser()
    g = ap.add_mutually_exclusive_group(required=True)
    g.add_argument("--variant")
    g.add_argument("--std-model")
    ap.add_argument("--lengths", default="1k,4k,8k,16k")
    ap.add_argument("--repeats", type=int, default=2)
    ap.add_argument("--device", choices=["auto", "cpu", "cuda"], default="auto")
    ap.add_argument("--name", default="")
    ap.add_argument("--out", default="")
    ap.add_argument("--allow-untrained", action="store_true",
                    help="允许未训练变体（结果名加 -untrained）")
    ap.add_argument("--attn-mode", default="full",
                    choices=["full", "sliding", "hybrid"],
                    help="12-19 加：attention 稀疏档（X9 prefill 闸验证）——"
                         "sliding=滑窗 window，hybrid=每 interval 层一个全注意")
    ap.add_argument("--attn-window", type=int, default=4096)
    ap.add_argument("--attn-interval", type=int, default=4)
    args = ap.parse_args()

    budgets = token_budgets(args.lengths)
    if not budgets:
        raise SystemExit("--lengths 解析不出档位")

    import eval_bench as eb
    if args.variant:
        import variant_loader
        _, _, _, _n = variant_loader.require_trained(
            args.variant, allow_untrained=args.allow_untrained,
            result_name=args.name)
        if _n and not args.name:
            args.name = _n
        model, tok, meta = eb.load_variant(args.variant)
        name = args.name or args.variant
    else:
        model, tok, meta = eb.load_std(args.std_model)
        name = args.name or f"std-{args.std_model}"
        if args.attn_mode and args.attn_mode != "full":
            # 12-19：X9 prefill 闸——用 lc_attn_modes 把 attention 换成滑窗/混合。
            # 复用它的加载入口（含 patch_sliding_mask_fullwidth 的修复）
            import lc_attn_modes as _lm
            _m2, _t2, _ = _lm.load_std_attn_mode(
                args.std_model, args.attn_mode, args.attn_window, args.attn_interval)
            model = _m2
            name = args.name or f"std-{args.std_model}-{args.attn_mode}"

    dev = ("cpu" if args.device == "cpu" or
           (args.device == "auto" and not torch.cuda.is_available()) else "cuda")
    if dev == "cpu":
        model = model.float()
    model.to(dev).eval()

    print(f"[prefill] {name} dev={dev} budgets={budgets}", flush=True)
    text = load_corpus_text()
    ids_all = tok(text, add_special_tokens=False)["input_ids"]
    print(f"[prefill] 语料 {len(text)} chars -> {len(ids_all)} tokens", flush=True)

    def sync():
        if torch.cuda.is_available():
            torch.cuda.synchronize()

    rows = []
    for n in budgets:
        if len(ids_all) < n:
            print(f"[prefill] 语料不足 {n} tokens（只有 {len(ids_all)}）→ 跳过",
                  flush=True)
            break
        ids = torch.tensor([ids_all[:n]], device=dev)
        rec = {"tokens": n, "repeats": args.repeats}
        try:
            # 预热一次（触发 kernel 编译/显存池）
            with torch.no_grad():
                model(input_ids=ids, use_cache=False)
            sync()
            times = []
            for _ in range(max(1, args.repeats)):
                if torch.cuda.is_available():
                    torch.cuda.reset_peak_memory_stats()
                t0 = time.time()
                with torch.no_grad():
                    model(input_ids=ids, use_cache=False)
                sync()
                times.append(time.time() - t0)
            dt = statistics.median(times)
            rec.update({
                "ok": True,
                "prefill_s": round(dt, 4),
                "prefill_tps": round(n / dt, 1),
                "prefill_ms_per_1k": round(dt * 1000 / (n / 1024), 2),
                "peak_mem_mb": (round(torch.cuda.max_memory_allocated() / 1e6, 1)
                                if torch.cuda.is_available() else None),
            })
            print(f"[prefill] {n:>7} tok: {dt:7.3f}s  "
                  f"{rec['prefill_tps']:>9.1f} tok/s  "
                  f"peak={rec['peak_mem_mb']}MB", flush=True)
        except Exception as e:  # noqa: BLE001
            rec.update({"ok": False, "error": f"{type(e).__name__}: {e}"})
            print(f"[prefill] {n:>7} tok: ERROR {rec['error']}", flush=True)
            if torch.cuda.is_available():
                try:
                    torch.cuda.empty_cache()
                except Exception:  # noqa: BLE001
                    pass
            rows.append(rec)
            break
        rows.append(rec)

    res = {
        "name": name,
        "meta": {**meta, "device": dev,
                 "probe": "prefill_probe v1 (2026-12-17)",
                 "corpus": {"file": "public_corpus.jsonl", "region": "head (非留出区)"},
                 "created": time.strftime("%Y-%m-%dT%H:%M:%S")},
        "summary": {"max_tokens_tested": max([r["tokens"] for r in rows], default=0),
                    "max_prefill_tps": max([r.get("prefill_tps", 0) for r in rows],
                                           default=0)},
        "rows": rows,
    }
    out = Path(args.out) if args.out else (OUT_DIR / f"prefill-{name}.json")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] -> {out}", flush=True)


if __name__ == "__main__":
    main()
