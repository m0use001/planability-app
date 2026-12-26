# -*- coding: utf-8 -*-
"""Planix-Lab 变体加载统一分发（2026-12-17）。

变体目录（tmp/planixlab/<name>/）加载约定：
  - planix_config.json 存在时按 kind 分发：
      * 缺省 / "loop" / "loop_ext" / "plan" → loop 壳
        （planix_loop.load_loop_variant；支持 plan_mode=full/range/snake/
         hetero/ffn_only/attn_only 与 hetero_counts）
      * "hf" / "prune" → 标准 HF 目录（AutoModelForCausalLM）
      * "reorder" → 标准 HF + planix_config.layer_order 层序重排
      * 其他 kind → 在 KINDS 注册表里查自定义 loader（register_loader）
  - 无 planix_config.json 但有 config.json → 标准 HF 目录（prune / hf）
返回 (model, tokenizer, meta)。
"""
from __future__ import annotations

import json
from pathlib import Path

import torch

ROOT = Path(__file__).resolve().parents[3]
PLAB = ROOT / "tmp" / "planixlab"

# 自定义 kind 注册表：loader(vdir, meta) -> (model, tok, meta)
KINDS = {}


def register_loader(kind, fn):
    KINDS[kind] = fn


def _load_hf(vdir, dtype=torch.bfloat16):
    from transformers import AutoModelForCausalLM, AutoTokenizer
    model = AutoModelForCausalLM.from_pretrained(str(vdir), torch_dtype=dtype)
    tok = AutoTokenizer.from_pretrained(str(vdir))
    return model, tok


def _find_layers_holder(model):
    """返回 (holder, attr, layers) 或 None。"""
    for holder_path, attr in ((("model",), "layers"), ((), "layers"),
                              (("transformer",), "h")):
        obj = model
        ok = True
        for part in holder_path:
            obj = getattr(obj, part, None)
            if obj is None:
                ok = False
                break
        if ok and obj is not None and isinstance(getattr(obj, attr, None),
                                                 (torch.nn.ModuleList, list)):
            return obj, attr, getattr(obj, attr)
    return None


def _load_reorder(vdir, meta, dtype=torch.bfloat16):
    model, tok = _load_hf(vdir, dtype)
    order = meta.get("layer_order")
    if not order:
        raise SystemExit("reorder 需要 planix_config.json.layer_order")
    found = _find_layers_holder(model)
    if not found:
        raise SystemExit("reorder: 找不到 layers 容器")
    holder, attr, layers = found
    order = [int(i) for i in order]
    if sorted(order) != list(range(len(layers))):
        raise SystemExit(f"layer_order 必须为 0..{len(layers) - 1} 的排列: {order}")
    new_layers = torch.nn.ModuleList([layers[i] for i in order])
    setattr(holder, attr, new_layers)
    for new_i, layer in enumerate(new_layers):
        for sub_attr in ("self_attn", "conv", "attention"):
            sub = getattr(layer, sub_attr, None)
            if sub is not None and hasattr(sub, "layer_idx"):
                sub.layer_idx = new_i
    cfg = model.config
    lt = getattr(cfg, "layer_types", None)
    if lt and len(lt) == len(order):
        cfg.layer_types = [lt[i] for i in order]
    return model, tok


def load_variant(name, prefer_trained=True):
    """统一变体加载入口（eval_bench / capacity_probe / needle_variant / family_bench 共用）。

    `prefer_trained=False` 强制用未训练的 base 权重（layer_scan 补未训练基线用）。
    """
    vdir = PLAB / name
    if not vdir.exists():
        raise SystemExit(f"找不到变体目录 {vdir}")
    # 12-17：训练产物 `<variant>/trained/` 接回评测链路（planix_train 把
    # planix_config.json 一并写到 trained/）；存在即优先用 trained 权重。
    trained_dir = vdir / "trained"
    if prefer_trained and (trained_dir / "planix_config.json").exists() and \
            (trained_dir / "config.json").exists():
        vdir = trained_dir
    meta_p = vdir / "planix_config.json"
    if meta_p.exists():
        meta = json.loads(meta_p.read_text(encoding="utf-8"))
        kind = meta.get("kind", "loop")
        if kind in ("loop", "loop_ext", "plan"):
            # loop 变体：base/ 子目录（原始布局）或直接权重目录（trained 布局）
            base_dir = vdir / "base" if (vdir / "base").exists() else vdir
            if not (base_dir / "config.json").exists():
                raise SystemExit(f"{name}: loop 变体找不到权重目录（base/ 或 trained/）")
            from planix_loop import load_loop_variant
            from transformers import AutoTokenizer
            model, m2 = load_loop_variant(vdir, dtype=torch.bfloat16,
                                          base_dir=base_dir)
            # 12-18 21:50：**评测档位覆盖**——同一份权重可切到不同 loop 档评测，
            # 用于「循环到底有没有用」的**同权重消融**（loop=1 vs loop=2）。
            # 由环境变量 PLANIX_EVAL_LOOPS 指定（只影响推理档位，不改权重）。
            import os as _os
            _force = _os.environ.get("PLANIX_EVAL_LOOPS", "").strip()
            if _force:
                try:
                    model.config.num_loops = int(_force)
                    print(f"[variant_loader] 评测档位覆盖: num_loops="
                          f"{model.config.num_loops}（权重不变）")
                except ValueError:
                    print(f"[variant_loader] 忽略非法 PLANIX_EVAL_LOOPS={_force!r}")
            tok = AutoTokenizer.from_pretrained(str(base_dir))
            return model, tok, {**meta, **m2, "kind": kind}
        if kind in ("hf", "prune"):
            model, tok = _load_hf(vdir)
            return model, tok, meta
        if kind == "reorder":
            model, tok = _load_reorder(vdir, meta)
            return model, tok, meta
        if kind in KINDS:
            return KINDS[kind](vdir, meta)
        raise SystemExit(f"未知变体 kind={kind}（已注册: {sorted(KINDS)}）")
    if (vdir / "config.json").exists():
        model, tok = _load_hf(vdir)
        meta = {"variant": name, "kind": "hf"}
        pi = vdir / "prune_info.json"
        if pi.exists():
            try:
                meta.update(json.loads(pi.read_text(encoding="utf-8")))
                meta["kind"] = "prune"
            except Exception:  # noqa: BLE001
                pass
        return model, tok, meta
    raise SystemExit(f"找不到变体 {name}（{vdir} 无 planix_config.json / config.json）")


# ---------------- 未训练变体门（12-17，全流程统一） ----------------
def trained_state(name):
    """变体训练状态：<variant>/trained/train_state.json 存在且 steps_done>0 → 返回该
    state，否则 None。**所有评测入口（eval_bench / needle_variant / family_bench /
    lab_bench）统一走这里**，避免各处一套逻辑漂移（12-13 前科：零训练档判循环变体
    退化；12-17 又给 4 个未训练变体跑了全量 core）。"""
    vdir = PLAB / name
    for p in (vdir / "trained" / "train_state.json", vdir / "train_state.json"):
        if p.exists():
            try:
                st = json.loads(p.read_text(encoding="utf-8"))
                if int(st.get("steps_done", 0)) > 0:
                    return st
            except Exception:  # noqa: BLE001
                pass
    return None


def require_trained(name, allow_untrained=False, limit=None,
                    skip_latency=False, result_name=None):
    """未训练变体门（统一口径）。

    返回 (state, limit, skip_latency, result_name)：
      - 已训练：原样返回 (state, limit, skip_latency, result_name)
      - 未训练且 allow_untrained=False：SystemExit（拒绝全量评测）
      - 未训练且 allow_untrained=True：强制小样（limit<=4, skip_latency=True），
        结果名加 `-untrained` 后缀，避免与正式结果混淆
    """
    st = trained_state(name)
    if st is not None:
        return st, limit, skip_latency, result_name
    if not allow_untrained:
        raise SystemExit(
            f"拒绝：变体 {name} 未训练（无 trained/train_state.json）。"
            f"未训练档不构成结论（§9.3），只允许 --allow-untrained 小样管线验证"
            f"（强制 limit=4 skip-latency，结果名加 -untrained）；"
            f"全量评测请先 planix_train.py --variant {name} --steps N")
    limit = 4 if limit is None else min(int(limit), 4)
    skip_latency = True
    result_name = (result_name or name) + "-untrained"
    return st, limit, skip_latency, result_name
