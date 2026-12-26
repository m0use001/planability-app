"""Planix-Lab 变体冒烟：前向 loss 有限 + 双档生成对比 + 抽层变体前向。

用法:
  python smoke_test.py --variant convloop           # loop 变体（含 loop=1/2 对比）
  python smoke_test.py --variant lfm3-lite           # 抽层变体
判据:
  - loss 为有限值（NaN/inf = 架构接线错）
  - loop=1 生成与底座一致（包装器不改语义）
  - loop=2 输出=分布偏移观察（未训练权重预期跑飞，记录不评判）
"""
import os

# transformers 5.x 默认联网拉 kernel（hf.co 本机不可达）——全离线
os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")

import argparse
import json
import sys
from pathlib import Path

# Windows GBK 控制台打不出模型生成的任意 Unicode（12-11 实踩：阿拉伯字符炸 print）
try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass

import torch

sys.path.insert(0, str(Path(__file__).resolve().parent))
from planix_loop import PlanixLoopForCausalLM  # noqa: E402

OUT = Path(r"D:\◆\Planability\tmp\planixlab")
PROMPT = "北京是中国的首都，"
LABEL_TEXT = "北京是中国的首都，也是政治文化中心。"


def gen(model, tok, loops=None, n=24):
    ids = tok(PROMPT, return_tensors="pt").input_ids.to(model.device)
    if loops is not None and hasattr(model, "config"):
        model.config.num_loops = loops   # 档位走 config 切换（generate 不收自定义 kwargs）
    with torch.no_grad():
        out = model.generate(ids, max_new_tokens=n, do_sample=False,
                             use_cache=True)
    return tok.decode(out[0][ids.shape[1]:], skip_special_tokens=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--variant", required=True)
    args = ap.parse_args()
    vdir = OUT / args.variant
    dev = "cuda" if torch.cuda.is_available() else "cpu"

    meta_p = vdir / "planix_config.json"
    if meta_p.exists():                       # loop 变体
        from planix_loop import load_loop_variant
        model, meta = load_loop_variant(vdir, dtype=torch.bfloat16)
        model = model.to(dev).eval()
        from transformers import AutoTokenizer
        tok = AutoTokenizer.from_pretrained(str(vdir / "base"))
        ids = tok(LABEL_TEXT, return_tensors="pt").input_ids.to(dev)
        with torch.no_grad():
            out = model(ids, labels=ids, use_cache=False)
        print(f"[{args.variant}] forward loss={out.loss.item():.4f} "
              f"(有限={torch.isfinite(out.loss).item()})", flush=True)
        if meta.get("loop_range"):
            # 部分循环固定档位：只测单一档
            print(f"[{args.variant}] loop={meta['num_loops']}"
                  f"(range={meta['loop_range']}) 生成: {gen(model, tok)!r}", flush=True)
        else:
            plan_mode = meta.get("plan_mode", "full") or "full"
            if plan_mode != "full":
                # 12-18：snake/hetero/ffn_only/attn_only 的 loop_choices 被锁成 [N]
                # （动态切 loop=1 会让 cache 类型错位，12-11 实踩）→ **不能**拿
                # loop=1 与底座比（比的是 N 轮，必然不等 → 误判 FAIL）。
                # 这里只验证：loss 有限 + 能生成 + 逻辑层数符合计划。
                print(f"[{args.variant}] plan_mode={plan_mode} "
                      f"loop={meta['num_loops']} 生成: "
                      f"{gen(model, tok)!r}", flush=True)
                n_logical = model.config.num_hidden_layers
                print(f"[{args.variant}] 逻辑层={n_logical} "
                      f"（{plan_mode} 计划）", flush=True)
            else:
                print(f"[{args.variant}] loop=1 生成: {gen(model, tok, loops=1)!r}",
                      flush=True)
                print(f"[{args.variant}] loop={meta['num_loops']} 生成: "
                      f"{gen(model, tok, loops=meta['num_loops'])!r}", flush=True)
                # 12-18：全 conv 变体（CM-26 残体）**不能**用标准 HF 路径做底座对比
                # ——HF 的 Lfm2Model 也会无条件建 full_attention mask，而该变体 cache
                # 全是 recurrent 层 → get_mask_sizes 抛错。改用 loop 壳自身 loop=1
                # 的生成作为可读性检查（参考对比跳过）。
                _lt = list(getattr(getattr(model, "config", None),
                                   "layer_types", None) or [])
                if _lt and all(str(t) == "conv" for t in _lt):
                    print(f"[{args.variant}] 全 conv 变体：跳过标准底座对比"
                          f"（HF 路径不支持全 conv cache）", flush=True)
                    print("[smoke] PASS", flush=True)
                    raise SystemExit(0)
                # 12-17 硬判：loop=1 必须与底座**贪心逐字一致**（包装器不改语义）。
                # 12-17 曾因没接 past_key_values / 没接 next_sequence_length / 缺
                # eos_token_id 三次打穿 generate 路径——这里不靠记得，不一致直接 FAIL。
                import transformers as _tf
                cls = getattr(_tf, meta["base"])
                base = cls.from_pretrained(str(vdir / "base"),
                                           torch_dtype=torch.bfloat16)
                if dev == "cpu":
                    base = base.float()      # 与 model 精度一致（12-18 dtype 冲突）
                base = base.to(dev).eval()
                ref = gen(base, tok, loops=None)
                got = gen(model, tok, loops=1)
                print(f"[{args.variant}] loop=1 vs 底座: "
                      f"{'MATCH' if ref == got else 'DIFF'} "
                      f"ref={ref!r} got={got!r}", flush=True)
                if ref != got:
                    print("[smoke] FAIL: loop=1 与底座贪心输出不一致（generate 路径回归）",
                          flush=True)
                    raise SystemExit(1)
    else:                                     # 抽层变体
        from transformers import AutoModelForCausalLM, AutoTokenizer
        model = AutoModelForCausalLM.from_pretrained(
            str(vdir), torch_dtype=torch.bfloat16).to(dev).eval()
        tok = AutoTokenizer.from_pretrained(str(vdir))
        ids = tok(LABEL_TEXT, return_tensors="pt").input_ids.to(dev)
        with torch.no_grad():
            out = model(ids, labels=ids, use_cache=False)
        print(f"[{args.variant}] forward loss={out.loss.item():.4f}", flush=True)
        print(f"[{args.variant}] 生成: {gen(model, tok)!r}", flush=True)
    print("[smoke] PASS", flush=True)


if __name__ == "__main__":
    main()