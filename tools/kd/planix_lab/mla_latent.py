# -*- coding: utf-8 -*-
"""CM-37 mla-latent-kv：潜空间 KV（DeepSeek MLA / CCGQA 思路的 0.5B 单底座版）。

机制（对 Qwen3-0.6B 的 28 层全注意、GQA 8 KV 头×128）：
  - 原来每层每 token 缓存 K 和 V：2 × 8 × 128 = 2048 个标量；
  - 改成只缓存一个低秩潜变量 c_kv ∈ R^{latent_dim}（默认 256 → **8.0× KV 压缩**）：
      c_kv = W_down · h                  （down: hidden 1024 → latent 256）
      K = W_uk · c_kv,  V = W_uv · c_kv  （up: 256 → 1024 = 8 头×128）
      K 先过原 k_norm，再和 Q 一起走原 RoPE（位置相关的旋转在「解压后」做——
      与 DeepSeek 的「解耦 RoPE key」不同，这里把 RoPE 原样套在重建的 K 上，
      因此 decode 时需要对缓存潜变量做一次 O(T) 的 up-project，属于
      「用算力/显存中的临时重算换 KV 显存 -8×」，和 MLA 的省内存目标一致）；
  - Q 投影 / Q-norm / K-norm / O 投影 / FFN 全部原权重不动；只有 K、V 投影被
    低秩分解替代（k_proj/v_proj 原权重保留为死参数、不参与前向，保持 HF
    state_dict 完全兼容原 Qwen3 权重布局）。

初始化：对原 [W_k; W_v]（2048×1024）做截断 SVD（rank=latent_dim）——零训练
起点就是原 K/V 投影的最优低秩近似，不是随机初始化。

参数归属：低秩投影放在 PlanixLoopForCausalLM.mla_layers（ModuleList），
不进 base → 自动落 loop_extra.pt（和 dwa_logits 同一套存取机制），
base 的 safetensors 仍是标准 Qwen3（加载/续训/评测链路零改动）。

安装：PlanixLoopConfig.mla_latent_dim > 0 → PlanixLoopForCausalLM.__init__
调 install_mla_on_qwen3(base, latent_dim)：给每层 self_attn 绑一个 MLA 前向
（实例属性覆盖方法，不动模块结构 → 不新增 base state_dict 键）。
"""
from __future__ import annotations

import types

import torch
import torch.nn as nn


class MLALatentProjections(nn.Module):
    """每层一套：down 压到 latent，up_k/up_v 解压回 GQA 的 K/V。"""

    def __init__(self, hidden_size: int, n_kv_heads: int, head_dim: int,
                 latent_dim: int, k_weight: torch.Tensor,
                 v_weight: torch.Tensor):
        super().__init__()
        self.hidden_size = int(hidden_size)
        self.n_kv_heads = int(n_kv_heads)
        self.head_dim = int(head_dim)
        self.latent_dim = int(latent_dim)
        out_dim = self.n_kv_heads * self.head_dim
        dtype = k_weight.dtype
        self.down = nn.Linear(hidden_size, latent_dim, bias=False,
                              dtype=dtype)
        self.up_k = nn.Linear(latent_dim, out_dim, bias=False, dtype=dtype)
        self.up_v = nn.Linear(latent_dim, out_dim, bias=False, dtype=dtype)
        self._init_from_kv(k_weight, v_weight)

    @torch.no_grad()
    def _init_from_kv(self, k_weight: torch.Tensor, v_weight: torch.Tensor):
        """截断 SVD 暖启动：W_kv ≈ [U_k; U_v] · S · Vᵀ 取前 latent_dim 项。"""
        W = torch.cat([k_weight.detach().float(),
                       v_weight.detach().float()], dim=0)   # (2*out, H)
        out_dim = self.n_kv_heads * self.head_dim
        dc = self.latent_dim
        q = min(dc + 8, min(W.shape))
        if q < 1 or W.numel() == 0:
            return
        try:
            U, S, V = torch.svd_lowrank(W, q=q, niter=4)
        except Exception:  # noqa: BLE001
            return
        # W ≈ U[:, :dc] @ diag(S[:dc]) @ V[:, :dc]ᵀ
        down_w = V[:, :dc].t().contiguous()             # (dc, H)
        A = U[:, :dc] * S[:dc]                           # (2*out, dc)
        self.down.weight.data.copy_(down_w.to(self.down.weight.dtype))
        self.up_k.weight.data.copy_(A[:out_dim].contiguous()
                                    .to(self.up_k.weight.dtype))
        self.up_v.weight.data.copy_(A[out_dim:].contiguous()
                                    .to(self.up_v.weight.dtype))


def _mla_attention_forward(self, hidden_states, position_embeddings=None,
                           attention_mask=None, cache=None, **kwargs):
    """替换 Qwen3Attention.forward 的 MLA 版本。

    self 是原 Qwen3Attention 实例（保留 q_proj/q_norm/k_norm/o_proj 与
    num_key_value_groups/scaling/config/attention_dropout/training/
    is_causal/sliding_window 等全部属性）；低秩投影在 self._mla_proj
    （用 object.__setattr__ 挂的纯属性，不进 state_dict 也不重复注册）。
    """
    from transformers.models.qwen3.modeling_qwen3 import (
        apply_rotary_pos_emb, eager_attention_forward, rotate_half)
    from transformers.modeling_utils import ALL_ATTENTION_FUNCTIONS

    proj = object.__getattribute__(self, "_mla_proj")
    input_shape = hidden_states.shape[:-1]          # (B, T)
    B, T = input_shape[0], input_shape[1]
    Hd = self.head_dim
    n_q = self.q_proj.out_features // Hd
    n_kv = proj.n_kv_heads

    # Q 与原来完全一致（q_proj → q_norm → reshape → transpose）
    q = self.q_proj(hidden_states).view(*input_shape, n_q, Hd)
    q = self.q_norm(q).transpose(1, 2)              # (B, n_q, T, Hd)

    # latent 压缩；有 cache 时只把 latent 写进缓存（第 2 个槽位放 1 维占位，
    # 不存 V → KV 账 = latent_dim + 1 vs 原 2*n_kv*Hd）
    latent = proj.down(hidden_states)               # (B, T, dc)
    if cache is not None:
        lat = latent.unsqueeze(1)                   # (B, 1, T, dc)
        dummy_v = torch.zeros((B, 1, T, 1), dtype=lat.dtype,
                              device=lat.device)
        lat_all, _ = cache.update(lat, dummy_v, self.layer_idx,
                                  kwargs=kwargs)    # (B, 1, S, dc)
        lat_all = lat_all.squeeze(1)                # (B, S, dc)
    else:
        lat_all = latent
    S = lat_all.shape[1]
    k = proj.up_k(lat_all).view(B, S, n_kv, Hd)
    v = proj.up_v(lat_all).view(B, S, n_kv, Hd)
    k = self.k_norm(k).transpose(1, 2)              # (B, n_kv, S, Hd)
    v = v.transpose(1, 2)

    cos, sin = position_embeddings
    if S == T:
        # prefill / 训练：全序列同长，cos/sin 直接对应每个 key
        q, k = apply_rotary_pos_emb(q, k, cos, sin)
    else:
        # 12-24 修 decode RoPE bug：缓存里存的是**未旋转 latent**，decode 时必须
        # 用「每个缓存 token 自己的位置」重新旋转解压出的 K；而 position_
        # embeddings 只给了当前 T 个位置的 cos/sin → q 用它，k 需要全序列
        # 位置 0..S-1 重新算 cos/sin（否则旧 key 被按新 token 位置旋转 → 生成
        # 退化成复读，实测 8k 训后 IFE degen 29/33）。
        q = (q * cos.unsqueeze(1)) + (rotate_half(q) * sin.unsqueeze(1))
        rot = getattr(self, "_mla_rotary", None)
        if rot is not None:
            full_pos = torch.arange(S, device=hidden_states.device).unsqueeze(0)
            cos_full, sin_full = rot(hidden_states, position_ids=full_pos)
            cos_full = cos_full.unsqueeze(1)
            sin_full = sin_full.unsqueeze(1)
            k = (k * cos_full) + (rotate_half(k) * sin_full)
        else:
            q, k = apply_rotary_pos_emb(q, k, cos, sin)

    attention_interface = ALL_ATTENTION_FUNCTIONS.get_interface(
        self.config._attn_implementation, eager_attention_forward)
    attn_output, attn_weights = attention_interface(
        self, q, k, v, attention_mask,
        dropout=0.0 if not self.training else self.attention_dropout,
        scaling=self.scaling,
        sliding_window=self.sliding_window,
        **kwargs)
    attn_output = attn_output.reshape(*input_shape, -1).contiguous()
    attn_output = self.o_proj(attn_output)
    return attn_output, attn_weights


def install_mla_on_qwen3(base_model, latent_dim: int) -> nn.ModuleList:
    """把 Qwen3 各层 self_attn.forward 换成 MLA 版本，返回低秩投影 ModuleList。

    base_model 可以是 Qwen3ForCausalLM（base.model.layers），也允许直接传
    带 .model.layers 的任何 Qwen3 系模型。
    """
    bb = getattr(base_model, "model", base_model)
    layers = getattr(bb, "layers", None)
    if not layers:
        raise RuntimeError("install_mla_on_qwen3: 找不到 layers（需 Qwen3 系底座）")
    projs = nn.ModuleList()
    for li, layer in enumerate(layers):
        attn = getattr(layer, "self_attn", None)
        if attn is None or not hasattr(attn, "q_proj") or \
                not hasattr(attn, "k_norm"):
            raise RuntimeError(f"第 {li} 层不是 Qwen3Attention（缺 q_proj/k_norm）")
        cfg = attn.config
        Hd = attn.head_dim
        n_kv = cfg.num_key_value_heads
        proj = MLALatentProjections(
            hidden_size=cfg.hidden_size, n_kv_heads=n_kv, head_dim=Hd,
            latent_dim=latent_dim, k_weight=attn.k_proj.weight,
            v_weight=attn.v_proj.weight)
        # 用 object.__setattr__ 绕开 nn.Module 的模块注册 —— 投影参数由
        # ModuleList 统一持有（进 loop_extra.pt），不在 base 里重复出现。
        object.__setattr__(attn, "_mla_proj", proj)
        # 记下原 Qwen3Attention.forward 的底层函数：校准（激活感知 SVD）时要
        # 临时切回原注意力收集「真·原始 hidden 分布」。
        _orig_fn = getattr(attn.forward, "__func__", None)
        object.__setattr__(attn, "_mla_orig_forward", _orig_fn)
        # RoPE 模块引用（decode 重算全序列位置的 cos/sin 用；不进 state_dict）
        _rot = getattr(bb, "rotary_emb", None)
        object.__setattr__(attn, "_mla_rotary", _rot)
        attn.forward = types.MethodType(_mla_attention_forward, attn)
        projs.append(proj)
    return projs


def kv_bytes_per_token(total_layers: int, n_kv_heads: int, head_dim: int,
                       latent_dim: int, dtype_bytes: int = 2) -> dict:
    """KV 账对照（推理视角）：原 GQA KV vs MLA latent（含 1 维占位）。"""
    orig = total_layers * 2 * n_kv_heads * head_dim * dtype_bytes
    mla = total_layers * (latent_dim + 1) * dtype_bytes
    return {"orig_bytes_per_tok": orig, "mla_bytes_per_tok": mla,
            "ratio": round(orig / max(1, mla), 3)}


@torch.no_grad()
def reinit_mla_activation_aware(loop_model, texts, tok, latent_dim: int,
                                max_tokens: int = 4096, verbose: bool = True):
    """激活感知 SVD 暖启动（12-24 加，替换纯权重 SVD）。

    纯权重 SVD 最小化 ||W_kv − AB||_F，对实际激活分布不最优（实测保留误差
    held-out ~0.26–0.47）；对层输入协方差做白化后再做 SVD（minimize
    E||W_kv x − AB x||²）→ 留出相对误差降到 ~0.18–0.37、初始 loss 降一截。

    做法：用 base 模型跑一遍校准文本，钩住每层 self_attn 的输入 hidden（已过
    input_layernorm），算 Σ = XᵀX/N；取 Σ^{1/2} 白化 W_kv 后 SVD，再按
    down = V_dcᵀ Σ^{-1/2}, up = U_dc·S_dc 回填 mla_layers。
    """
    import torch as _t

    base = loop_model.base
    bb = getattr(base, "model", base)
    layers = bb.layers
    dev = next(base.parameters()).device
    captures: dict[int, list] = {}

    def _mk_pre(li):
        def _pre(mod, args, kwargs):
            h = kwargs.get("hidden_states", args[0] if args else None)
            if h is not None and h.dim() >= 2:
                captures.setdefault(li, []).append(
                    h.detach().reshape(-1, h.shape[-1]).float().cpu())
        return _pre

    hooks = [layer.self_attn.register_forward_pre_hook(
        _mk_pre(li), with_kwargs=True) for li, layer in enumerate(layers)]
    was_training = base.training
    base.eval()
    # 临时切回原 Qwen3Attention.forward：必须用**原始注意力**的 hidden 分布
    # 做校准（用 MLA 自身的前向会递归放大初始 SVD 误差）
    _saved = []
    for layer in layers:
        _fn = getattr(layer.self_attn, "_mla_orig_forward", None)
        if _fn is not None:
            _saved.append((layer.self_attn, layer.self_attn.forward))
            layer.self_attn.forward = types.MethodType(_fn, layer.self_attn)
    try:
        for i in range(0, len(texts), 4):
            batch = texts[i:i + 4]
            enc = tok(batch, return_tensors="pt", padding=True,
                      truncation=True, max_length=256)
            ids = enc.input_ids.to(dev)
            mask = enc.attention_mask.to(dev)
            base(input_ids=ids, attention_mask=mask)
    finally:
        for h in hooks:
            h.remove()
        for _attn, _f in _saved:
            _attn.forward = _f
        base.train(was_training)

    for li, layer in enumerate(layers):
        if li not in captures or li >= len(loop_model.mla_layers):
            continue
        X = _t.cat(captures[li], 0)
        if X.shape[0] > max_tokens:
            idx = _t.randperm(X.shape[0])[:max_tokens]
            X = X[idx]
        H = X.shape[1]
        Sigma = (X.t() @ X) / X.shape[0] + 1e-6 * _t.eye(H)
        evals, evecs = _t.linalg.eigh(Sigma)
        evals = evals.clamp_min(1e-8)
        sqrtS = (evecs * evals.sqrt()) @ evecs.t()
        invSqrt = (evecs * evals.rsqrt()) @ evecs.t()
        attn = layer.self_attn
        W = _t.cat([attn.k_proj.weight.detach().float().cpu(),
                    attn.v_proj.weight.detach().float().cpu()], dim=0)
        Wp = W @ sqrtS
        dc = int(loop_model.mla_layers[li].latent_dim)
        q = min(dc + 8, min(Wp.shape))
        U, S, V = _t.svd_lowrank(Wp, q=q, niter=4)
        down_w = (V[:, :dc].t() @ invSqrt).contiguous()
        out_dim = attn.config.num_key_value_heads * attn.head_dim
        A = U[:, :dc] * S[:dc]
        proj = loop_model.mla_layers[li]
        proj.down.weight.data.copy_(down_w.to(proj.down.weight.dtype))
        proj.up_k.weight.data.copy_(A[:out_dim].contiguous()
                                    .to(proj.up_k.weight.dtype))
        proj.up_v.weight.data.copy_(A[out_dim:].contiguous()
                                    .to(proj.up_v.weight.dtype))
        if verbose:
            print(f"[mla] act-aware init L{li}: X={tuple(X.shape)} dc={dc}",
                  flush=True)
    return True

