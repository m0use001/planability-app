# -*- coding: utf-8 -*-
"""Planix-Lab 有效容量三列探针（T6 护栏落地，2026-12-17）。

变体对比不能只看名义参数量——按六路思想 F 路 / 验证纪律，结果表必带有效容量三列：
  1) 权重有效秩（weight effective rank）
       - stable rank = ||W||_F^2 / ||W||_2^2（对采样线性层取均值，低秩=很稳）
       - entropy rank = exp(H(p)), p_i=σ_i/Σσ（svd_lowrank 取 top-32 奇异值）
  2) 激活有效维（activation effective dim）
       - 固定 3 条校准文本前向，抓采样层 hidden，协方差特征值的 participation ratio
         PR=(Σλ)^2/Σλ^2 与 entropy effective dim exp(H(p))
  3) 描述长度 DDL（近似）
       - ddl_bits_bf16 = 参数量 × 16 bit（bf16 存储上界）
       - disk_bytes = 变体/底座目录里权重文件字节数（实际落盘）

附：KV 字节/ token（eval_bench 公式口径 + 只看 attention 层的准确口径）、参数量。

用法:
  python capacity_probe.py --variant convloop
  python capacity_probe.py --std-model lfm2.5-350m
  python capacity_probe.py --variant convloop --device cpu --max-mats 12 --max-layers 3
产出: tmp/planixlab/eval_results/capacity-<name>.json
"""
from __future__ import annotations

import argparse
import io
import json
import math
import os
import sys
import time
from pathlib import Path

os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")

try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:  # noqa: BLE001
    sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8",
                                  errors="replace")

LAB = Path(__file__).resolve().parent
ROOT = LAB.parent.parent.parent
sys.path.insert(0, str(LAB))

import torch  # noqa: E402
import eval_bench as eb  # noqa: E402

OUT_DIR = ROOT / "tmp" / "planixlab" / "eval_results"
HF = ROOT / "tmp" / "hfshells"

CAL_PROMPTS = [
    "请用一句话说明项目计划的优先级应该怎么排。",
    "Summarize the key idea of a hybrid recurrent-attention architecture in one sentence.",
    "把下面的要点整理成三条待办：周三评审、周五部署、周末复盘。",
]


def get_layers(model):
    """拿 backbone 的层列表（loop 壳 → 底座；标准 HF → model.model.layers）。"""
    tried = []
    cands = []
    base = getattr(model, "base", None)
    if base is not None and getattr(base, "model", None) is not None:
        cands.append(lambda: base.model.layers)
    cands += [lambda: model.model.layers, lambda: model.layers,
              lambda: model.transformer.h]
    for fn in cands:
        try:
            layers = fn()
            if layers is not None and len(layers) > 0:
                return list(layers)
        except Exception as e:  # noqa: BLE001
            tried.append(str(e))
    return []


def _cfg_dims(model):
    """从 config（或 loop 壳的 base_config）取 KV 账所需字段。"""
    cfg = model.config
    base = getattr(cfg, "base_config", None) or {}
    lt = getattr(cfg, "layer_types", None) or base.get("layer_types")
    n_layers = getattr(cfg, "num_hidden_layers", 0) or base.get("num_hidden_layers", 0)
    n_kv = (getattr(cfg, "num_key_value_heads", None)
            or base.get("num_key_value_heads"))
    head_dim = getattr(cfg, "head_dim", None) or base.get("head_dim")
    hidden = getattr(cfg, "hidden_size", None) or base.get("hidden_size")
    n_heads = (getattr(cfg, "num_attention_heads", None)
               or base.get("num_attention_heads"))
    if head_dim is None and hidden and n_heads:
        head_dim = hidden // n_heads
    return {"n_layers": n_layers, "n_kv": n_kv, "head_dim": head_dim,
            "layer_types": lt, "kv_share": bool(getattr(cfg, "kv_share", False))}


def kv_metrics(model):
    """返回 (公式口径 KV B/tok, 仅 attention 层准确口径 KV B/tok)。"""
    d = _cfg_dims(model)
    legacy = eb.kv_bytes_per_token(model)
    lt = d["layer_types"]
    if lt:
        n_attn = sum(1 for t in lt if "attention" in str(t))
    else:
        n_attn = d["n_layers"]
    if d["kv_share"]:
        n_attn = max(1, n_attn // 2)
    attn = None
    if n_attn and d["n_kv"] and d["head_dim"]:
        attn = n_attn * d["n_kv"] * d["head_dim"] * 2 * 2
    return legacy, attn


def weight_metrics(model, max_mats=24, seed=0):
    """权重有效秩（stable rank + entropy rank）对线性权重采样。"""
    mats = []
    for n, p in model.named_parameters():
        if p.ndim != 2:
            continue
        nm = n.lower()
        if any(x in nm for x in ("embed", "lm_head", "wte", "wpe", "tok_emb",
                                 "dwa", "rotary", "inv_freq")):
            continue
        if min(p.shape) < 64:
            continue
        mats.append((n, p))
    total_mats = len(mats)
    if total_mats > max_mats:
        idx = sorted({round(i * (total_mats - 1) / (max_mats - 1))
                      for i in range(max_mats)})
        mats = [mats[i] for i in idx]
    stables, ents, by_kind = [], [], {}
    for n, p in mats:
        try:
            W = p.detach().float().cpu()
            fro2 = float((W * W).sum())
            if fro2 <= 0:
                continue
            g = torch.Generator().manual_seed(seed)
            v = torch.randn(W.shape[1], generator=g)
            v = v / (v.norm() + 1e-12)
            for _ in range(12):
                u = W @ v
                u = u / (u.norm() + 1e-12)
                v = W.t() @ u
                v = v / (v.norm() + 1e-12)
            s1 = float((W @ v).norm())
            sr = fro2 / (s1 * s1 + 1e-12)
            er = float("nan")
            k = min(32, min(W.shape) - 1)
            if k >= 4:
                try:
                    _U, S, _V = torch.svd_lowrank(W, q=k, niter=2)
                    S = S.clamp_min(0)
                    ssum = float(S.sum())
                    if ssum > 0:
                        pr = S / ssum
                        H = float(-(pr * pr.clamp_min(1e-12).log()).sum())
                        er = float(math.exp(H))
                except Exception:  # noqa: BLE001
                    pass
            stables.append(sr)
            if er == er:
                ents.append(er)
            kind = n.split(".")[-1] if "." in n else n
            by_kind.setdefault(kind, []).append(sr)
        except Exception as e:  # noqa: BLE001
            print(f"[capacity] skip {n}: {e}", flush=True)

    def _mean(xs):
        return round(sum(xs) / len(xs), 3) if xs else None

    return {
        "n_mats_total": total_mats,
        "n_mats_sampled": len(stables),
        "stable_rank_mean": _mean(stables),
        "entropy_rank_mean": _mean(ents),
        "by_kind_stable_rank": {k: _mean(v) for k, v in sorted(by_kind.items())},
    }


def activation_metrics(model, tok, device, max_layers=4, seqlen=64):
    """激活有效维：抓采样层的 hidden 协方差谱（PR + entropy dim）。"""
    layers = get_layers(model)
    if not layers:
        return {"error": "未找到 backbone.layers"}
    n = len(layers)
    take = sorted({i for i in (max(0, n // 4), max(0, n // 2),
                               max(0, (3 * n) // 4), max(0, n - 1))})
    if len(take) > max_layers:
        step = max(1, len(take) // max_layers)
        take = take[::step][:max_layers]
    acts = {i: [] for i in take}
    handles = []

    def mk(i):
        def hook(_mod, _inp, out):
            o = out[0] if isinstance(out, tuple) else out
            if isinstance(o, torch.Tensor) and o.ndim == 3:
                acts[i].append(o.detach().float().cpu())
        return hook

    for i in take:
        handles.append(layers[i].register_forward_hook(mk(i)))
    try:
        with torch.no_grad():
            for t in CAL_PROMPTS:
                ids = tok(t, return_tensors="pt", truncation=True,
                          max_length=seqlen).input_ids.to(device)
                model(input_ids=ids, use_cache=False)
    except Exception as e:  # noqa: BLE001
        return {"error": f"forward 失败: {e}"}
    finally:
        for h in handles:
            try:
                h.remove()
            except Exception:  # noqa: BLE001
                pass

    per_layer = {}
    prs, ents = [], []
    for i, chunks in acts.items():
        if not chunks:
            continue
        try:
            X = torch.cat([c.reshape(-1, c.shape[-1]) for c in chunks], 0)
            X = X - X.mean(0, keepdim=True)
            m = X.shape[0]
            if m < 8:
                continue
            cov = (X.t() @ X) / max(m - 1, 1)
            ev = torch.linalg.eigvalsh(cov).clamp_min(0)
            s = float(ev.sum())
            if s <= 0:
                continue
            p = ev / s
            pr = float(s * s / float((ev * ev).sum()))
            H = float(-(p * p.clamp_min(1e-12).log()).sum())
            ent = float(math.exp(H))
            prs.append(pr)
            ents.append(ent)
            per_layer[f"layer_{i}"] = {"participation": round(pr, 1),
                                       "entropy_dim": round(ent, 1),
                                       "tokens": int(m)}
        except Exception as e:  # noqa: BLE001
            per_layer[f"layer_{i}"] = {"error": str(e)}

    def _mean(xs):
        return round(sum(xs) / len(xs), 1) if xs else None

    return {
        "layers_sampled": take,
        "precision": "fp32 (batch=cpu)",
        "n_prompts": len(CAL_PROMPTS),
        "seqlen_max": seqlen,
        "participation_mean": _mean(prs),
        "entropy_dim_mean": _mean(ents),
        "per_layer": per_layer,
    }


def disk_bytes(p: Path):
    total = 0
    if not p.exists():
        return None
    for f in p.rglob("*"):
        if f.is_file() and f.suffix.lower() in (".safetensors", ".bin", ".pt",
                                                ".pth", ".gguf"):
            total += f.stat().st_size
    return total


def main():
    ap = argparse.ArgumentParser()
    g = ap.add_mutually_exclusive_group(required=True)
    g.add_argument("--variant")
    g.add_argument("--std-model")
    ap.add_argument("--name", default="")
    ap.add_argument("--device", choices=["auto", "cpu", "cuda"], default="auto")
    ap.add_argument("--max-mats", type=int, default=24)
    ap.add_argument("--max-layers", type=int, default=4)
    ap.add_argument("--seqlen", type=int, default=64)
    ap.add_argument("--out", default="")
    args = ap.parse_args()

    t0 = time.time()
    if args.variant:
        model, tok, meta = eb.load_variant(args.variant)
        name = args.name or args.variant
        src_dir = ROOT / "tmp" / "planixlab" / args.variant
    else:
        model, tok, meta = eb.load_std(args.std_model)
        name = args.name or f"std-{args.std_model}"
        src_dir = HF / args.std_model

    dev = ("cpu" if args.device == "cpu" or
           (args.device == "auto" and not torch.cuda.is_available()) else "cuda")
    if dev == "cpu":
        model = model.float()
    model.to(dev).eval()

    params = sum(p.numel() for p in model.parameters())
    legacy_kv, attn_kv = kv_metrics(model)
    print(f"[capacity] {name} dev={dev} params={params/1e6:.1f}M", flush=True)

    wm = weight_metrics(model, max_mats=args.max_mats)
    print(f"[capacity] weight: stable_rank={wm['stable_rank_mean']} "
          f"entropy_rank={wm['entropy_rank_mean']} mats={wm['n_mats_sampled']}", flush=True)
    am = activation_metrics(model, tok, dev, max_layers=args.max_layers,
                            seqlen=args.seqlen)
    print(f"[capacity] activation: PR={am.get('participation_mean')} "
          f"ent_dim={am.get('entropy_dim_mean')}", flush=True)

    res = {
        "name": name,
        "meta": {**meta, "device": dev,
                 "created": time.strftime("%Y-%m-%dT%H:%M:%S"),
                 "probe": "capacity_probe v1 (2026-12-17)"},
        "params": params,
        "ddl_bits_bf16": params * 16,
        "disk_weight_bytes": disk_bytes(src_dir),
        "kv_bytes_per_token_formula": legacy_kv,
        "kv_bytes_per_token_attn": attn_kv,
        "weight_effective_rank": wm,
        "activation_effective_dim": am,
        "elapsed_s": round(time.time() - t0, 1),
    }
    out = Path(args.out) if args.out else (OUT_DIR / f"capacity-{name}.json")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] -> {out}", flush=True)


if __name__ == "__main__":
    main()
