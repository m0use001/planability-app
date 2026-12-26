# -*- coding: utf-8 -*-
"""LC3 长上下文 attention 三档（full / sliding / hybrid），2026-12-17。

族 7「超长可用上下文」的第一道实测：在 0.5B 底座上把「全注意」换成
「滑窗」或「混合」，看 needle 命中曲线随长度怎么塌、哪一档先撑不住。

三档定义（对纯 attn 底座 Qwen3-0.6B，28 层）：

  full    : 现状，28 层全全注意（config.layer_types 全 full_attention）
  sliding : 28 层全滑窗（layer_types 全 sliding_attention，窗口 W）
  hybrid  : 周期保留全注意层（每 interval 层一个 full_attention，其余滑窗）——
            StreamingLLM「sink + 周期全局层」思路的最小形态

为什么不用 LFM2.5-350M 做滑窗档：transformers 5.27 的 Lfm2Model 只建
`full_attention` / `conv` 两种 mask（causal_mask_mapping 硬编码），把
layer_types 改成 sliding_attention 会直接 KeyError；LFM2 的长上下文主要
靠 10/16 的 conv 层（状态空间），滑窗对它意义有限。滑窗三档用纯 attn 底座做。

Qwen3 侧依据（读 transformers 5.27 源码）：
  - Qwen3Model.__init__: has_sliding_layers = "sliding_attention" in config.layer_types
  - Qwen3Model.forward:  has_sliding_layers 时额外建 create_sliding_window_causal_mask
  - Qwen3Config.__post_init__: layer_types 缺省按「i >= max_window_layers 为滑窗」生成，
    但显式给 layer_types 会原样使用 → 周期混合档靠这个入口
  - Qwen3Attention 不自带窗口逻辑，窗口全在 mask 层 → 权重可原样复用（零训练对照）

用法:
  python lc_attn_modes.py --list
  python lc_attn_modes.py --model qwen3-0.6b --mode sliding --window 4096
"""
from __future__ import annotations

import json
import os
from pathlib import Path

os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")

HF = Path(r"D:\◆\Planability\tmp\hfshells")

MODES = ("full", "sliding", "hybrid")


def apply_attn_mode(cfg, mode: str, window: int = 4096, interval: int = 4):
    """把 config 改成目标 attention 档位（就地修改并返回）。

    full    : 全部 full_attention（等价底座原样）
    sliding : 全部 sliding_attention，窗口 window
    hybrid  : 每 interval 层一个 full_attention，其余滑窗
    """
    if mode not in MODES:
        raise ValueError(f"未知 mode={mode}（可选 {MODES}）")
    n = getattr(cfg, "num_hidden_layers", None)
    lt = list(getattr(cfg, "layer_types", None) or [])
    if not n or not lt:
        raise ValueError("该底座没有 layer_types，无法做 attention 档位切换")
    if len(lt) != n:
        raise ValueError(f"layer_types 长度 {len(lt)} != 层数 {n}")
    if mode == "full":
        new_lt = ["full_attention"] * n
        cfg.use_sliding_window = False
        cfg.sliding_window = None
    else:
        cfg.use_sliding_window = True
        cfg.sliding_window = int(window)
        if mode == "sliding":
            new_lt = ["sliding_attention"] * n
        else:  # hybrid：周期全局层
            iv = max(1, int(interval))
            new_lt = ["full_attention" if i % iv == 0 else "sliding_attention"
                      for i in range(n)]
    cfg.layer_types = new_lt
    return cfg


def patch_cache_no_crop():
    """混合滑窗档的 KV 裁剪补丁（12-17）。

    为什么需要：transformers 5.27 的 `DynamicSlidingWindowLayer` 会把滑窗层
    KV 裁到 `sliding_window-1`，而 full 层 KV 全长 → **混合档下各层 KV 长度
    不一致** → RoPE 位置/ mask 错位 → 长序列输出乱码（实测 5331 token > 4096
    窗口时 hybrid 档 13 题全乱；短序列三档逐字一致 → 机制本身没问题）。

    补丁：滑窗层 update 不裁剪，**可见范围只由 mask 层限制**
    （`create_sliding_window_causal_mask` 内部按窗口限窗）。这样各层 KV 等长，
    位置一致，测出来的「窗口外取不回」是**结构性语义**而不是实现 bug。

    ⚠️ 这是**能力曲线测量**用的口径，不是部署形态：不裁剪 = 滑窗档不省内存
    （KV 仍按全长计），真机/部署要另做正确实现（跨层 KV 共享、量化、内容稀疏）。
    """
    import torch as _t
    from transformers import cache_utils as _cu

    if getattr(_cu.DynamicSlidingWindowLayer, "_planix_nocrop", False):
        return False

    def update(self, key_states, value_states, *args, **kwargs):
        if not self.is_initialized:
            self.lazy_initialization(key_states, value_states)
        self.cumulative_length += key_states.shape[-2]
        self.keys = _t.cat([self.keys, key_states], dim=-2)
        self.values = _t.cat([self.values, value_states], dim=-2)
        return self.keys, self.values

    _cu.DynamicSlidingWindowLayer.update = update
    _cu.DynamicSlidingWindowLayer._planix_nocrop = True
    return True


def load_std_attn_mode(model_name: str, mode: str = "full", window: int = 4096,
                       interval: int = 4, dtype=None):
    """按 attention 档位加载 hfshells 底座（权重零改动，仅 config 变）。

    返回 (model, tok, meta)；meta 记录档位参数，便于结果溯源。
    """
    import torch
    from transformers import AutoConfig, AutoModelForCausalLM, AutoTokenizer

    src = HF / model_name
    if not src.exists():
        raise SystemExit(f"底座不存在：{src}")
    cfg = AutoConfig.from_pretrained(str(src))
    apply_attn_mode(cfg, mode, window, interval)
    nocrop = mode != "full" and patch_cache_no_crop()
    # 12-18：滑窗/混合档必须同时打「mask 全宽」补丁（否则 decode 尺寸不匹配崩）
    if mode in ("sliding", "hybrid"):
        patch_sliding_mask_fullwidth()
    dtype = dtype or torch.bfloat16
    model = AutoModelForCausalLM.from_pretrained(str(src), config=cfg,
                                                 dtype=dtype)
    tok = AutoTokenizer.from_pretrained(str(src))
    meta = {
        "std_model": model_name,
        "attn_mode": mode,
        "attn_window": getattr(cfg, "sliding_window", None),
        "attn_interval": interval if mode == "hybrid" else None,
        "n_full_attn": sum(1 for t in cfg.layer_types if t == "full_attention"),
        "n_sliding_attn": sum(1 for t in cfg.layer_types
                              if t == "sliding_attention"),
        "cache_crop_disabled": bool(nocrop),
        "src": str(src),
    }
    return model, tok, meta


def main():
    import argparse

    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="qwen3-0.6b")
    ap.add_argument("--mode", default="full", choices=list(MODES))
    ap.add_argument("--window", type=int, default=4096)
    ap.add_argument("--interval", type=int, default=4)
    ap.add_argument("--list", action="store_true", help="只列底座")
    args = ap.parse_args()
    if args.list:
        print(json.dumps(sorted(p.name for p in HF.iterdir() if p.is_dir()),
                         ensure_ascii=False, indent=2))
        return
    model, tok, meta = load_std_attn_mode(args.model, args.mode, args.window,
                                          args.interval)
    print(json.dumps(meta, ensure_ascii=False, indent=2))
    print(f"params={sum(p.numel() for p in model.parameters())/1e6:.0f}M",
          flush=True)


if __name__ == "__main__":
    main()


def patch_sliding_mask_fullwidth():
    """滑窗 mask 宽度改为 kv 全长（12-18 修 hybrid 档崩溃）。

    **原 bug**：transformers 的 `create_sliding_window_causal_mask` 生成的 mask
    **宽度按窗口**（如 4096），而混合档里 cache 的 k 是**全长**（如 5332）→
    decode 时 `RuntimeError: expanded size (5332) must match existing size (4096)`。
    **修法**：mask 宽度 = kv 全长，可见区仍按「最近 window 个 key」限制 →
    尺寸与 cache 一致，语义不变（窗外不可见）。
    """
    import torch
    from transformers.models.qwen3 import modeling_qwen3 as _q3

    if getattr(_q3, "_planix_fullwidth_sliding", False):
        return False

    def _patched(config, inputs_embeds, attention_mask, cache, position_ids=None,
                 or_mask_function=None, and_mask_function=None,
                 block_sequence_ids=None, layer_idx=None,
                 allow_is_causal_skip=True, **kwargs):
        q_len = inputs_embeds.shape[1]
        past = 0
        if cache is not None:
            try:
                past = int(cache.get_seq_length(
                    layer_idx if layer_idx is not None else 0))
            except Exception:  # noqa: BLE001
                past = 0
        kv_len = past + q_len
        dev = inputs_embeds.device
        dt = inputs_embeds.dtype
        w = int(getattr(config, "sliding_window", None) or 4096)
        q_pos = torch.arange(past, past + q_len, device=dev).unsqueeze(1)
        k_pos = torch.arange(kv_len, device=dev).unsqueeze(0)
        keep = (k_pos <= q_pos) & (k_pos > (q_pos - w))
        m = torch.zeros((1, 1, q_len, kv_len), device=dev, dtype=dt)
        m.masked_fill_(~keep.view(1, 1, q_len, kv_len),
                       torch.finfo(dt).min)
        return m

    _q3.create_sliding_window_causal_mask = _patched
    _q3._planix_fullwidth_sliding = True
    return True
