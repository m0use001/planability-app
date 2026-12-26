"""Planix-Lab 四变体构建器（§4.7 四变体封顶；用户 12-11「不只试一种」）。

| 变体 | 配方 | 权重策略 |
|---|---|---|
| convloop   | LFM2.5-350M(16层=10conv+6attn) + loop×2 | 全复用（loop 不改形状） |
| attnloop   | Qwen3.5-0.8B(纯attn) + loop×2          | 全复用 |
| lfm3-lite  | LFM3-1.7B 均匀抽层 -> ~0.5B 档          | 部分继承（抽层） |
| granite-lite | granite-4.0-micro 3B 均匀抽层         | 部分继承（抽层） |

用法:
  python build_variants.py --variant convloop attnloop
  python build_variants.py --variant lfm3-lite --keep 8
  python build_variants.py --all
产出: tmp/planixlab/<variant>/（HF 目录，可直接加载冒烟/训练）
"""
import os

# 同 planix_train：transformers 5.x 联网拉 kernel 链路全断
os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")

import argparse
import json
import sys
from pathlib import Path

import torch

sys.path.insert(0, str(Path(__file__).resolve().parent))
from planix_loop import PlanixLoopForCausalLM, PlanixLoopConfig  # noqa: E402

HF = Path(r"D:\◆\Planability\tmp\hfshells")
OUT = Path(r"D:\◆\Planability\tmp\planixlab")

LOOP_BASES = {
    "convloop": ("lfm2.5-350m", "Lfm2ForCausalLM"),
    # 纯 attn 对照：Qwen3-0.6B（Qwen3.5-0.8B 是 GatedDeltaNet 混合+多模态 composite，不适合当纯 attn 对照）
    "attnloop": ("qwen3-0.6b", "Qwen3ForCausalLM"),
}
PRUNE_BASES = {
    "lfm3-lite": ("lfm3-1.7b", "Lfm3ForCausalLM"),
    # 真 hybrid 底座（36 mamba+4 attn）——原 granite-4.0-micro 是 40 层纯 attn
    # （12-11 agentA 外部摸查抓出，granite-lite 因此重建）
    "granite-lite": ("granite-4.0-h-micro", "AutoModelForCausalLM"),
}


def build_loop(variant: str, num_loops: int, loop_range=None, dwa: bool = False,
               kv_share: bool = False, plan_mode: str = "full",
               hetero_counts=None, tag: str = "", loop_input_inject: bool = False,
               kept_indices=None, zero_init_dup: bool = False,
               loop_input_inject_mode: str = "add",
               loop_gate: bool = False,
               loop_round_pos: bool = False,
               loop_round_pos_offset: int = 0,
               sandwich_norm: bool = False,
               loop_depth_emb: bool = False,
               depth_prior: str = "none",
               truncate_bp: int = 0,
               loop_round_scale: str = "none",
               identity_penalty: float = 0.0,
               loop_token_gate: bool = False,
               loop_choices=None,
               asym_decode_loops: int = 0,
               early_exit_conf: float = 0.0,
               noise_ensemble: float = 0.0,
               halt_head: bool = False,
               halt_weight: float = 0.05,
               layer_mask: bool = False,
               mla_latent_dim: int = 0,
               loop_summary_tokens: int = 0,
               fast_weights_rank: int = 0,
               fast_weights_vdim: int = 64,
               fast_weights_decay: float = 0.95,
               fast_weights_gate_init: float = -4.0,
               fast_weights_out_scale: float = 1.0,
               memory_slots: int = 0,
               memory_vdim: int = 64,
               memory_topk: int = 8,
               memory_layers: str = "7,11",
               pool_embed_stride: int = 0):
    from transformers import AutoModelForCausalLM
    import transformers
    sub, cls_name = LOOP_BASES[variant]
    src = str(HF / sub)
    cls = getattr(transformers, cls_name, None) or AutoModelForCausalLM
    if plan_mode == "hetero" and not hetero_counts:
        # 自动按层类型取次数：--hetero-conv / --hetero-attn 在 main 里拼好传入
        cfg = json.loads((HF / sub / "config.json").read_text(encoding="utf-8"))
        lt = cfg.get("layer_types") or []
        hetero_counts = [1 for _ in lt] or None
    if loop_choices:
        print(f"[{variant}] loop_choices={loop_choices} (CM-11 elastic)", flush=True)
    print(f"[{variant}] load {cls_name} from {src} (loop_range={loop_range}, "
          f"dwa={dwa}, kv_share={kv_share}, plan_mode={plan_mode}, "
          f"hetero_counts={hetero_counts}, inject={loop_input_inject}, "
          f"tag={tag!r})", flush=True)
    model = PlanixLoopForCausalLM.from_base_pretrained(
        cls, src, num_loops=num_loops, loop_range=loop_range, dwa=dwa,
        kv_share=kv_share, plan_mode=plan_mode, hetero_counts=hetero_counts,
        loop_choices=loop_choices,
        asym_decode_loops=asym_decode_loops,
        early_exit_conf=early_exit_conf,
        noise_ensemble=noise_ensemble,
        halt_head=halt_head,
        halt_weight=halt_weight,
        layer_mask=layer_mask,
        loop_input_inject=loop_input_inject,
        loop_input_inject_mode=loop_input_inject_mode,
        loop_gate=loop_gate,
        loop_round_pos=loop_round_pos,
        loop_round_pos_offset=loop_round_pos_offset,
        sandwich_norm=sandwich_norm,
        loop_depth_emb=loop_depth_emb,
        depth_prior=depth_prior,
        truncate_bp=truncate_bp,
        loop_round_scale=loop_round_scale,
        identity_penalty=identity_penalty,
        loop_token_gate=loop_token_gate,
        mla_latent_dim=mla_latent_dim,
        loop_summary_tokens=loop_summary_tokens,
        fast_weights_rank=fast_weights_rank,
        fast_weights_vdim=fast_weights_vdim,
        fast_weights_decay=fast_weights_decay,
        fast_weights_gate_init=fast_weights_gate_init,
        fast_weights_out_scale=fast_weights_out_scale,
        memory_slots=memory_slots,
        memory_vdim=memory_vdim,
        memory_topk=memory_topk,
        memory_layers=memory_layers,
        pool_embed_stride=pool_embed_stride,
        torch_dtype=torch.bfloat16)
    # 12-18 CM-22 扫描引导抽层：先按指定层索引裁物理层，再套 loop 壳
    # （kept_indices 由 scan_prune_pick.py 依据 layer_scan 结果给出）
    if kept_indices:
        import torch as _t
        _idx = [int(x) for x in kept_indices]
        _layers = model.base.model.layers
        _n_orig = len(_layers)
        # 层复制（CM-14 三明治配比）要用**独立权重副本**：直接复用同一对象 →
        # save_pretrained 报「shared tensors not properly defined」。
        import copy as _copy
        _new_layers = []
        for _i in _idx:
            _new_layers.append(_copy.deepcopy(_layers[_i]))
        model.base.model.layers = _t.nn.ModuleList(_new_layers)
        _cfg = model.base.config
        _cfg.num_hidden_layers = len(_idx)
        _lt = getattr(_cfg, "layer_types", None)
        if _lt and len(_lt) == _n_orig:      # 长度应对齐**原**层数，不是抽后数
            _cfg.layer_types = [_lt[i] for i in _idx]
        # loop 壳 config 也要按新物理层数重算（build_plan 用 base_config）
        model.config.base_config = _cfg.to_dict()
        model.config.num_hidden_layers = len(
            model.config.build_plan(len(_idx), num_loops))
        _bt = model.config.base_config.get("layer_types")
        if _bt:
            model.config.layer_types = [_bt[i] for i, _l in
                                       model.config.build_plan(len(_idx), num_loops)]
        if zero_init_dup:
            # 12-26 组 B 攻坚：复制层残差分支输出投影零初始化 → 起点严格等价底座
            # （不扰动原通路/IFE），训练中梯度非零、可逐渐学开；标准 zero-init residual。
            _seen, _dup_pos = set(), []
            for _pos, _i in enumerate(_idx):
                if _i in _seen:
                    _dup_pos.append(_pos)
                _seen.add(_i)
            for _pos in _dup_pos:
                _lay = _new_layers[_pos]
                for _attr in ("conv", "self_attn"):
                    _sub = getattr(_lay, _attr, None)
                    if _sub is not None and hasattr(_sub, "out_proj"):
                        _t.nn.init.zeros_(_sub.out_proj.weight)
                _ff = getattr(_lay, "feed_forward", None) or getattr(_lay, "mlp", None)
                if _ff is not None:
                    for _op in ("w2", "down_proj"):
                        if hasattr(_ff, _op):
                            _t.nn.init.zeros_(getattr(_ff, _op).weight)
            print(f"[{variant}] zero-init 残差分支复制层位置={_dup_pos}", flush=True)
        print(f"[{variant}] 扫描引导抽层：{len(_idx)}/{_cfg.num_hidden_layers}"
              f" 层，kept={_idx}", flush=True)
    if mla_latent_dim:
        # 12-24 CM-37：激活感知 SVD 暖启动（用 mix_v5 前几篇实录 hidden 的
        # 协方差白化后做低秩分解；纯权重 SVD 留出误差大很多，见 mla_latent.py）
        from mla_latent import reinit_mla_activation_aware, kv_bytes_per_token
        from transformers import AutoTokenizer as _AT
        _calib_path = OUT / "mix_v5.jsonl"
        _texts = []
        if _calib_path.exists():
            with _calib_path.open("r", encoding="utf-8") as _f:
                for _line in _f:
                    try:
                        _r = json.loads(_line)
                    except ValueError:
                        continue
                    _parts = [m.get("content") for m in (_r.get("messages") or [])
                              if isinstance(m.get("content"), str)]
                    if _parts:
                        _texts.append("\n".join(_parts))
                    if len(_texts) >= 24:
                        break
        _tok = _AT.from_pretrained(src)
        _use_cuda = torch.cuda.is_available()
        if _use_cuda:
            model.to("cuda")
        reinit_mla_activation_aware(model, _texts, _tok, mla_latent_dim)
        if _use_cuda:
            model.to("cpu")
        _bcfg = model.base.config
        _kv = kv_bytes_per_token(_bcfg.num_hidden_layers,
                                 _bcfg.num_key_value_heads,
                                 _bcfg.head_dim, mla_latent_dim)
        print(f"[{variant}] mla_latent_dim={mla_latent_dim} KV 账: {_kv}",
              flush=True)
    suffix = ""
    if plan_mode not in ("full", "range"):
        suffix += "-" + plan_mode.replace("_", "")
    dest = OUT / (variant + ("-dwa" if dwa else "") +
                  ("-kvshare" if kv_share else "") +
                  ("-inject" if loop_input_inject else "") +
                  ("-gate" if loop_gate else "") +
                  ("-rpos" if loop_round_pos else "") +
                  ("-sand" if sandwich_norm else "") +
                  ("-demb" if loop_depth_emb else "") +
                  (f"-dp{depth_prior}" if depth_prior != "none" else "") +
                  (f"-tb{truncate_bp}" if truncate_bp else "") +
                  (f"-rs{loop_round_scale}" if loop_round_scale != "none" else "") +
                  (f"-idpen{identity_penalty:g}" if identity_penalty else "") +
                  ("-tokgate" if loop_token_gate else "")
                  + (f"-mla{mla_latent_dim}" if mla_latent_dim else "")
                  + (f"-ls{loop_summary_tokens}" if loop_summary_tokens else "")
                  + (f"-fw{fast_weights_rank}" if fast_weights_rank else "")
                  + (f"g{'m' if fast_weights_gate_init < 0 else ''}{abs(fast_weights_gate_init):g}"
                     if fast_weights_rank and fast_weights_gate_init != -4.0 else "")
                  + (f"s{fast_weights_out_scale:g}" if fast_weights_rank and fast_weights_out_scale != 1.0 else "")
                  + (f"-mem{memory_slots}" if memory_slots else "")
                  + (f"-pool{pool_embed_stride}" if pool_embed_stride else "")
                  + suffix + tag)
    dest.mkdir(parents=True, exist_ok=True)
    # 底座与 loop config 一起落盘；加载走 smoke_test 的 from_base_pretrained 路径
    model.base.save_pretrained(str(dest / "base"), safe_serialization=True)
    from transformers import AutoTokenizer
    AutoTokenizer.from_pretrained(src).save_pretrained(str(dest / "base"))
    if dwa and hasattr(model, "dwa_logits"):
        import torch as _t
        _t.save({"dwa_logits": model.dwa_logits.detach().cpu()},
                dest / "dwa.pt")
    # 12-24 CM-37：loop 壳自己的参数（如 mla_layers 的激活感知 SVD 暖启动
    # 投影）也要落盘到 base/loop_extra.pt —— 否则加载变体时按纯权重 SVD
    # 重新初始化，白丢暖启动。
    _extras = {k: v.detach().cpu() for k, v in model.state_dict().items()
               if not k.startswith("base.")}
    if _extras:
        torch.save(_extras, dest / "base" / "loop_extra.pt")
        print(f"[{variant}] base/loop_extra.pt: {len(_extras)} keys "
              f"({', '.join(sorted(_extras)[:4])}...)", flush=True)
    (dest / "planix_config.json").write_text(json.dumps({
        "variant": variant, "base": cls_name, "num_loops": num_loops,
        "loop_range": loop_range, "dwa": bool(dwa),
        "kv_share": bool(kv_share), "plan_mode": plan_mode,
        "hetero_counts": hetero_counts,
        "loop_input_inject": bool(loop_input_inject),
        "loop_input_inject_mode": loop_input_inject_mode,
        "loop_gate": bool(loop_gate),
        "loop_round_pos": bool(loop_round_pos),
        "loop_round_pos_offset": int(loop_round_pos_offset or 0),
        "sandwich_norm": bool(sandwich_norm),
        "loop_depth_emb": bool(loop_depth_emb),
        "depth_prior": depth_prior,
        "truncate_bp": int(truncate_bp or 0),
        "loop_round_scale": loop_round_scale,
        "identity_penalty": float(identity_penalty or 0.0),
        "loop_token_gate": bool(loop_token_gate),
        "loop_choices": model.config.loop_choices,
        "asym_decode_loops": int(asym_decode_loops or 0),
        "early_exit_conf": float(early_exit_conf or 0.0),
        "noise_ensemble": float(noise_ensemble or 0.0),
        "halt_head": bool(halt_head),
        "halt_weight": float(halt_weight or 0.05),
        "layer_mask": bool(layer_mask),
        "mla_latent_dim": int(mla_latent_dim or 0),
        "loop_summary_tokens": int(loop_summary_tokens or 0),
        "fast_weights_rank": int(fast_weights_rank or 0),
        "fast_weights_vdim": int(fast_weights_vdim or 64),
        "fast_weights_decay": float(fast_weights_decay or 0.95),
        "fast_weights_gate_init": float(fast_weights_gate_init),
        "fast_weights_out_scale": float(fast_weights_out_scale or 1.0),
        "memory_slots": int(memory_slots or 0),
        "memory_vdim": int(memory_vdim or 64),
        "memory_topk": int(memory_topk or 8),
        "memory_layers": str(memory_layers or "7,11"),
        "pool_embed_stride": int(pool_embed_stride or 0),
    }, indent=2), encoding="utf-8")
    n_params = sum(p.numel() for p in model.parameters())
    print(f"[{variant}] done -> {dest} params={n_params/1e6:.0f}M "
          f"(loop×{num_loops}, plan_mode={plan_mode}, "
          f"逻辑层={model.config.num_hidden_layers})", flush=True)


def _typed_prune_indices(layer_types, keep: int):
    """类型感知抽层（12-17 修）：混合架构不能均匀抽。

    前科：granite-4.0-h-micro 40 层（attention 在 idx 5/15/25/35）均匀抽 8 层
    → 索引 [0,6,11,17,22,28,33,39] 全是 mamba → 0 个 attention 层 →
    layer_types 全 linear_attention → 加载即炸
    （get_mask_sizes: Cache seem to only contain LinearAttention layers）。
    lfm3-1.7b 24 层均匀抽 8 层同样丢光 full_attention → 前向 loss 13.6 跑飞。

    规则：full_attention（承担长程检索）优先全保留；余量从其余层等间隔抽；
    抽出来的索引必须保持原顺序（层序即深度）。
    """
    full = [i for i, t in enumerate(layer_types) if t == "full_attention"]
    other = [i for i, t in enumerate(layer_types) if t != "full_attention"]
    if len(full) >= keep:
        # attention 层就超过预算：等间隔抽 attention 层本身
        if keep == 1:
            sel_full = [full[0]]
        else:
            sel_full = [full[round(j * (len(full) - 1) / (keep - 1))]
                        for j in range(keep)]
        return sorted(set(sel_full))
    q = keep - len(full)
    if not other:
        return sorted(full[:keep])
    if q == 1:
        sel_other = [other[len(other) // 2]]
    else:
        sel_other = [other[round(j * (len(other) - 1) / (q - 1))]
                     for j in range(q)]
    return sorted(set(full + sel_other))


def build_prune(variant: str, keep: int):
    from transformers import AutoModelForCausalLM
    sub, cls_name = PRUNE_BASES[variant]
    src = str(HF / sub)
    print(f"[{variant}] load {src}", flush=True)
    model = AutoModelForCausalLM.from_pretrained(src, torch_dtype=torch.bfloat16)
    cfg = model.config
    n = cfg.num_hidden_layers
    if keep >= n:
        raise SystemExit(f"keep={keep} >= 原层数 {n}，无需抽层")
    lt = list(getattr(cfg, "layer_types") or [])
    if lt:
        idx = _typed_prune_indices(lt, keep)
        new_lt = [lt[i] for i in idx]
        # 12-17 硬断言：原底座有 full_attention 时抽后绝不能 0 个（12-17 前科：
        # 均匀抽层把 4 个 attention 层全抽光 → 加载即炸 / loss 13.6 跑飞）
        if "full_attention" in lt and "full_attention" not in new_lt:
            raise SystemExit(
                f"[{variant}] 抽层丢了全部 full_attention（keep={keep}）→ 拒绝产出；"
                f"原层类型={lt} 抽得={new_lt}")
    else:
        # 纯 attn 底座：均匀抽层即可（保深度覆盖）：round(i*(n-1)/(keep-1))
        idx = sorted({round(i * (n - 1) / (keep - 1)) for i in range(keep)})
        new_lt = None
    layers = model.model.layers
    kept = torch.nn.ModuleList([layers[i] for i in idx])
    model.model.layers = kept
    cfg.num_hidden_layers = len(idx)
    if new_lt:
        cfg.layer_types = new_lt
        # 落盘前自检：赋值必须生效，否则抽层后结构与 config 不符（12-17 实踩）
        assert list(cfg.layer_types) == new_lt, "layer_types 赋值未生效"
    dest = OUT / variant
    dest.mkdir(parents=True, exist_ok=True)
    model.save_pretrained(str(dest), safe_serialization=True)
    from transformers import AutoTokenizer
    AutoTokenizer.from_pretrained(src).save_pretrained(str(dest))
    n_params = sum(p.numel() for p in model.parameters())
    # 落盘后复读 config.json 校验（保存路径也可能改写 layer_types）
    saved = json.loads((dest / "config.json").read_text(encoding="utf-8"))
    saved_lt = saved.get("layer_types")
    if new_lt and saved_lt != new_lt:
        saved["layer_types"] = new_lt
        (dest / "config.json").write_text(
            json.dumps(saved, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"[{variant}] 修正落盘 layer_types {saved_lt} -> {new_lt}", flush=True)
    (dest / "prune_info.json").write_text(json.dumps({
        "base": sub, "orig_layers": n, "kept_indices": idx,
        "layer_types": new_lt,
        "layer_type_counts": ({t: new_lt.count(t) for t in set(new_lt)}
                              if new_lt else None),
        "params_M": round(n_params / 1e6),
    }, indent=2), encoding="utf-8")
    print(f"[{variant}] done -> {dest} {n}->{len(idx)} 层 "
          f"params={n_params/1e6:.0f}M 层类型={new_lt}", flush=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--variant", nargs="+")
    ap.add_argument("--all", action="store_true")
    ap.add_argument("--loops", type=int, default=2)
    ap.add_argument("--keep", type=int, default=8, help="抽层保留层数")
    ap.add_argument("--loop-range", default="", help="部分循环区间如 4:12（空=全循环）")
    ap.add_argument("--dwa", action="store_true", help="DenseFormer DWA 跨迭代加权")
    ap.add_argument("--kv-share", action="store_true",
                    help="推理期跨迭代 KV 共享（仅全循环）")
    ap.add_argument("--plan-mode", default="full",
                    choices=["full", "snake", "hetero", "ffn_only", "attn_only"],
                    help="执行计划形态（full=全循环默认；snake=回文；hetero=逐层次数表）")
    ap.add_argument("--hetero-counts", default="",
                    help="hetero 逐层循环次数 CSV（如 3,3,1,3,3,1,...）")
    ap.add_argument("--hetero-conv", type=int, default=0,
                    help="hetero 简化：conv 层循环次数（按底座 layer_types 展开）")
    ap.add_argument("--hetero-attn", type=int, default=0,
                    help="hetero 简化：attention 层循环次数")
    ap.add_argument("--tag", default="", help="输出目录后缀（避免覆盖同名变体）")
    ap.add_argument("--kept-indices", default="",
                    help="CM-22 扫描引导抽层：逗号分隔的物理层索引（先抽层再套 loop）")
    ap.add_argument("--zero-init-dup", action="store_true",
                    help="12-26 组 B：复制层的残差分支输出投影零初始化（起点严格等价底座）")
    ap.add_argument("--loop-gate", action="store_true",
                    help="CM-12 门控循环：每轮一个可学习乘性增益(零初始化=训练前等价原样)")
    ap.add_argument("--inject-mode", default="add",
                    choices=["add", "concat_adapter"],
                    help="注入方式：add=hidden+inputs_embeds；concat_adapter="
                         "Linear([hidden, inputs_embeds])（Huginn arXiv:2502.05171）")
    ap.add_argument("--loop-inject", action="store_true",
                    help="loop 输入注入（12-18 配方A：每轮起点把输入 embedding 加回，无新参数）")
    ap.add_argument("--loop-round-pos", action="store_true",
                    help="CM-65 每轮位置偏移：第 r 轮 position_ids + r×offset，"
                         "让第二轮的位置分布与第一轮不同 → 打破「共享权重+同输入=恒等不动点」")
    ap.add_argument("--loop-round-pos-offset", type=int, default=0,
                    help="每轮位置偏移量（0=自动取 4096）")
    ap.add_argument("--sandwich-norm", action="store_true",
                    help="CM-67 sandwich norm：第二轮起每层输出再过 RMSNorm"
                         "（Huginn 论文防状态坍缩的手段；第一轮不动 → loop=1 等价底座）")
    ap.add_argument("--loop-depth-emb", action="store_true",
                    help="CM-68 每轮可学习深度嵌入（零初始化 → 训练前等价底座；"
                         "UT「时间嵌入」的可学习版本）")
    ap.add_argument("--depth-prior", default="none",
                    choices=["none", "log_normal_poisson", "uniform"],
                    help="CM-69 深度采样先验（Huginn：对数正态泊松，均值≈num_loops/2；"
                         "训练时每步采 R，同一 CE 监督所有深度 → 深度鲁棒）")
    ap.add_argument("--truncate-bp", type=int, default=0,
                    help="CM-70 截断反传：只反传最后 k 轮（Huginn k=8）；0=全程反传")
    ap.add_argument("--loop-round-scale", default="none",
                    choices=["none", "inv_l", "learnable"],
                    help="CM-71 每轮残差缩放：权重共享下残差方差二次增长，"
                         "1/√L 不够 → 按 1/L 缩放每层的更新量"
                         "（inv_l=固定 1/核心层数；learnable=每轮一个可学习幅度门，"
                         "零初始化→训练前等价原样）")
    ap.add_argument("--identity-penalty", type=float, default=0.0,
                    help="CM-78 恒等惩罚系数：训练时加 β·mean(cos(第i轮,第i+1轮)) "
                         "→ 显式逼第二轮不能与第一轮一样（0=关）")
    ap.add_argument("--loop-token-gate", action="store_true",
                    help="CM-79 第二轮 token 级门控：gate=sigmoid(w·rms(h1)+b) "
                         "逐 token 缩放第二轮更新量 h=h1+gate·(h2−h1)；"
                         "b=-4 起→训练前≈恒等（12-19 自研，归因诊断二指向）")
    ap.add_argument("--loop-choices", default="",
                    help="CM-11 elastic-loop：多档位列表如 1,2,3,4 "
                         "（训练时每步从这些档随机抽 → 一份权重多档模型）")
    ap.add_argument("--asym-decode-loops", type=int, default=0,
                    help="CM-15 asym-prefill-decode：推理期 decode 步用几轮"
                         "（0=关；2 表示 prefill 2 轮 decode 1 轮）")
    ap.add_argument("--early-exit-conf", type=float, default=0.0,
                    help="CM-16 early-exit-loop：推理期第一轮 top-1 概率 > 该阈值"
                         "的 token 直接用 h1 早退（0=关；如 0.9）；需配 --aux-first-pass 训")
    ap.add_argument("--noise-ensemble", type=float, default=0.0,
                    help="CM-18 noisy-ensemble-loop：训练时每轮输入加 N(0,σ²)（σ=该值，"
                         "如 0.05）+ 推理时多轮 logits 平均（0=关）")
    ap.add_argument("--halt-head", action="store_true",
                    help="CM-17 mor-lite：逐 token halt 头（per-token NLL 监督 BCE；"
                         "推理 hidden=g*h1+(1-g)*h2，难 token 才走第二轮）")
    ap.add_argument("--halt-weight", type=float, default=0.05,
                    help="CM-17 halt BCE 损失权重（默认 0.05）")
    ap.add_argument("--layer-mask", action="store_true",
                    help="CM-19 learned-perm-lite：第二轮起每层可学习开关"
                         "g=sigmoid(mask_logits)（init -4≈恒等起点）")
    ap.add_argument("--mla-latent-dim", type=int, default=0,
                    help="CM-37 mla-latent-kv：KV 低秩潜空间维度（0=关；"
                         "Qwen3 底座下 256 = 8× KV 压缩）")
    ap.add_argument("--loop-summary-tokens", type=int, default=0,
                    help="CM-38 loop-summary-feedback：每轮 loop 结束压成 m 个"
                         " summary token 供下一轮读（0=关）")
    ap.add_argument("--fast-weights-rank", type=int, default=0,
                    help="CM-39 fast-weights（M5 mock）：会话级低秩联想记忆 rank"
                         "（0=关）")
    ap.add_argument("--fast-weights-vdim", type=int, default=64,
                    help="CM-39 fast-weights 的 value 低秩维度（默认 64）")
    ap.add_argument("--fast-weights-decay", type=float, default=0.95,
                    help="CM-39 fast-weights 遗忘衰减 λ（默认 0.95）")
    ap.add_argument("--fast-weights-gate-init", type=float, default=-4.0,
                    help="CM-39 fast-weights gate 初值（默认 -4；记忆线实验用 -2）")
    ap.add_argument("--fast-weights-out-scale", type=float, default=1.0,
                    help="CM-39 fast-weights 输出增益（默认 1；记忆线实验放大以验证可学性）")
    ap.add_argument("--memory-slots", type=int, default=0,
                    help="CM-40 memory-layer（M6）：每轴稀疏记忆槽数 n（总 n² product "
                         "slots，0=关；如 256 → 65536 槽）")
    ap.add_argument("--memory-vdim", type=int, default=64,
                    help="CM-40 记忆槽 value 维度（默认 64）")
    ap.add_argument("--memory-topk", type=int, default=8,
                    help="CM-40 每轴 top-k（选出 k² 个 product slots，默认 8）")
    ap.add_argument("--memory-layers", type=str, default="7,11",
                    help="CM-40 挂载记忆层的物理层索引（逗号分隔，默认 7,11）")
    ap.add_argument("--pool-embed-stride", type=int, default=0,
                    help="CM-41 pooled-embedding（M7）：输入 embedding 因果块首池化步长"
                         "（0=关；S=2 轻剂量下界探针）")
    args = ap.parse_args()
    lr = None
    if args.loop_range:
        s, e = args.loop_range.split(":")
        lr = [int(s), int(e)]
    names = list(LOOP_BASES) + list(PRUNE_BASES) if args.all else (args.variant or [])
    if not names:
        raise SystemExit("--variant 或 --all")
    for v in names:
        if v in LOOP_BASES:
            hc = None
            if args.hetero_counts:
                hc = [int(x) for x in args.hetero_counts.split(",") if x.strip()]
            elif args.hetero_conv or args.hetero_attn:
                sub = LOOP_BASES[v][0]
                cfg = json.loads((HF / sub / "config.json").read_text(encoding="utf-8"))
                lt = cfg.get("layer_types") or []
                if lt:
                    hc = [args.hetero_conv if t == "conv" else args.hetero_attn
                          for t in lt]
            _ki = ([int(x) for x in args.kept_indices.split(",") if x.strip()]
                   if args.kept_indices else None)
            _lc = ([int(x) for x in args.loop_choices.split(",") if x.strip()]
                   if args.loop_choices else None)
            build_loop(v, args.loops, lr, args.dwa, args.kv_share,
                       plan_mode=args.plan_mode, hetero_counts=hc, tag=args.tag,
                       loop_input_inject=args.loop_inject, kept_indices=_ki,
                       zero_init_dup=args.zero_init_dup,
                       loop_input_inject_mode=args.inject_mode,
                       loop_gate=args.loop_gate,
                       loop_round_pos=args.loop_round_pos,
                       loop_round_pos_offset=args.loop_round_pos_offset,
                       sandwich_norm=args.sandwich_norm,
                       loop_depth_emb=args.loop_depth_emb,
                       depth_prior=args.depth_prior,
                       truncate_bp=args.truncate_bp,
                       loop_round_scale=args.loop_round_scale,
                       identity_penalty=args.identity_penalty,
                       loop_token_gate=args.loop_token_gate,
                       loop_choices=_lc,
                       asym_decode_loops=args.asym_decode_loops,
                       early_exit_conf=args.early_exit_conf,
                       noise_ensemble=args.noise_ensemble,
                       halt_head=args.halt_head,
                       halt_weight=args.halt_weight,
                       layer_mask=args.layer_mask,
                       mla_latent_dim=args.mla_latent_dim,
                       loop_summary_tokens=args.loop_summary_tokens,
                       fast_weights_rank=args.fast_weights_rank,
                       fast_weights_vdim=args.fast_weights_vdim,
                       fast_weights_decay=args.fast_weights_decay,
                       fast_weights_gate_init=args.fast_weights_gate_init,
                       fast_weights_out_scale=args.fast_weights_out_scale,
                       memory_slots=args.memory_slots,
                       memory_vdim=args.memory_vdim,
                       memory_topk=args.memory_topk,
                       memory_layers=args.memory_layers,
                       pool_embed_stride=args.pool_embed_stride)
        elif v in PRUNE_BASES:
            build_prune(v, args.keep)
        else:
            raise SystemExit(f"未知变体 {v}")


if __name__ == "__main__":
    main()