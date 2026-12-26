# -*- coding: utf-8 -*-
"""Planix-Lab 统一测评入口（2026-12-17 搭好）。

把「建变体 → 评能力/语言/效率 → 有效容量三列 → 长上下文 needle → 排行榜」
收成一条命令链；底层仍复用既有评测器（不另起口径）：

  - 核心：eval_bench.py v2.2（IFEval-33 / MMLU-5shot / MMLU-0shot / PPL-BPB /
    latency / 协议指纹 / 原始输出落盘）
  - 容量：capacity_probe.py（权重有效秩 / 激活有效维 / DDL）
  - 长上下文：needle_variant.py（8k→256k 通用变体版）
  - 对比：compare_results.py（两两 McNemar + bootstrap CI，协议指纹校验）

用法:
  python lab_bench.py list                       # 变体/底座清单 + 已有结果
  python lab_bench.py run --variant convloop     # 核心 + 容量（默认 stages）
  python lab_bench.py run --variant convloop --stages core,capacity,needle \
      --lengths 8k,16k
  python lab_bench.py run --all --stages core --skip-latency --limit 4   # 冒烟
  python lab_bench.py report                     # 生成 LAB_LEADERBOARD.md

产物: tmp/planixlab/eval_results/<name>.json（核心）
      .../capacity-<name>.json、.../needle-<name>.json
      .../LAB_LEADERBOARD.md
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

LAB = Path(__file__).resolve().parent
ROOT = LAB.parent.parent.parent
PLAB = ROOT / "tmp" / "planixlab"
RES = PLAB / "eval_results"
HF = ROOT / "tmp" / "hfshells"
# 变体/底座名只允许安全字符，且必须命中磁盘上的已发现条目才允许进入评测
SAFE_NAME = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$")

sys.path.insert(0, str(LAB))
import eval_bench as eb_mod          # noqa: E402
import capacity_probe as cap_mod     # noqa: E402
import needle_variant as ndl_mod     # noqa: E402
import family_bench as fam_mod       # noqa: E402
import prefill_probe as prf_mod      # noqa: E402


def _dir_weight_mb(p: Path):
    total = 0
    try:
        for f in p.rglob("*"):
            if f.is_file() and f.suffix.lower() in (".safetensors", ".bin",
                                                    ".pt", ".pth"):
                total += f.stat().st_size
    except OSError:
        return None
    return round(total / 1e6, 1)


def discover_variants():
    out = {}
    if not PLAB.exists():
        return out
    for d in sorted(PLAB.iterdir()):
        if not d.is_dir() or d.name == "eval_results":
            continue
        if not SAFE_NAME.fullmatch(d.name):
            continue
        name = d.name
        meta_p = d / "planix_config.json"
        prune_p = d / "prune_info.json"
        cfg_p = d / "config.json"
        if meta_p.exists():
            try:
                m = json.loads(meta_p.read_text(encoding="utf-8"))
            except Exception:  # noqa: BLE001
                m = {}
            info = {"kind": "loop", "base": m.get("base"),
                    "loops": m.get("num_loops"), "range": m.get("loop_range"),
                    "dwa": m.get("dwa"), "kv_share": m.get("kv_share")}
        elif prune_p.exists():
            try:
                m = json.loads(prune_p.read_text(encoding="utf-8"))
            except Exception:  # noqa: BLE001
                m = {}
            info = {"kind": "prune", "base": m.get("base"),
                    "kept": len(m.get("kept_indices", [])) or m.get("kept_indices")}
        elif cfg_p.exists():
            try:
                c = json.loads(cfg_p.read_text(encoding="utf-8"))
            except Exception:  # noqa: BLE001
                c = {}
            info = {"kind": "hf", "base": c.get("model_type"),
                    "layers": c.get("num_hidden_layers")}
        else:
            continue
        info.update({
            "dir": str(d.relative_to(ROOT)),
            "weight_mb": _dir_weight_mb(d),
            "has_core": (RES / f"{name}.json").exists(),
            "has_capacity": (RES / f"capacity-{name}.json").exists(),
            "has_needle": (RES / f"needle-{name}.json").exists(),
        })
        out[name] = info
    return out


def discover_std():
    out = {}
    if not HF.exists():
        return out
    for d in sorted(HF.iterdir()):
        if not d.is_dir() or not (d / "config.json").exists():
            continue
        if not SAFE_NAME.fullmatch(d.name):
            continue
        nm = f"std-{d.name}"
        out[d.name] = {"dir": str(d.relative_to(ROOT)),
                       "weight_mb": _dir_weight_mb(d),
                       "has_core": (RES / f"{nm}.json").exists(),
                       "has_capacity": (RES / f"capacity-{nm}.json").exists(),
                       "has_needle": (RES / f"needle-{nm}.json").exists()}
    return out


def _call_stage(module, argv, label):
    """进程内调用各评测器 main()（临时替换 sys.argv，不经 shell 拼命令）。"""
    print(f"[lab_bench] === {label} ===", flush=True)
    old = sys.argv
    sys.argv = [label] + [str(x) for x in argv]
    try:
        module.main()
        rc = 0
    except SystemExit as e:
        rc = 0 if e.code in (0, None) else (e.code if isinstance(e.code, int) else 1)
    except Exception:  # noqa: BLE001
        import traceback
        traceback.print_exc()
        rc = 1
    finally:
        sys.argv = old
        try:
            import torch
            if torch.cuda.is_available():
                torch.cuda.empty_cache()
        except Exception:  # noqa: BLE001
            pass
    return rc


def cmd_list(_args):
    vs = discover_variants()
    print("== 变体（tmp/planixlab/）==")
    if not vs:
        print("  （无——变体目录需 build_variants.py 重建）")
    for n, v in vs.items():
        extra = ""
        if v["kind"] == "loop":
            extra = (f"loops={v.get('loops')} range={v.get('range')} "
                     f"dwa={v.get('dwa')} kv_share={v.get('kv_share')}")
        elif v["kind"] == "prune":
            extra = f"kept={v.get('kept')}"
        print(f"  {n:20s} kind={v['kind']:5s} base={str(v.get('base')):28s} "
              f"{v['weight_mb'] or '?':>7}MB  {extra}")
        print(f"  {'':20s} 结果: core={'Y' if v['has_core'] else '-'} "
              f"capacity={'Y' if v['has_capacity'] else '-'} "
              f"needle={'Y' if v['has_needle'] else '-'}")
    print("== 底座（tmp/hfshells/）==")
    for n, v in discover_std().items():
        print(f"  std-{n:24s} {v['weight_mb'] or '?':>7}MB  "
              f"core={'Y' if v['has_core'] else '-'}")


def _trained_state(name):
    """变体训练状态：统一走 variant_loader.trained_state（12-17 门，避免两套逻辑）。"""
    import variant_loader
    return variant_loader.trained_state(name)


def _common_eval_args(args):
    extra = []
    for flag, val in (("--limit", args.limit), ("--repeat", args.repeat),
                      ("--seed", args.seed), ("--ppl-docs", args.ppl_docs)):
        if val is not None:
            extra += [flag, str(val)]
    for flag in ("skip_eval", "skip_latency", "cpu"):
        if getattr(args, flag, False):
            extra.append("--" + flag.replace("_", "-"))
    return extra


def cmd_run(args):
    vs = discover_variants()
    stds = discover_std()
    if args.all:
        names = list(vs)
    elif args.variant:
        names = args.variant
    else:
        names = []
    std = args.std_model or ""
    if not names and not std:
        raise SystemExit("--variant / --all / --std-model 至少一个")
    stages = [s.strip() for s in (args.stages or "core,capacity").split(",")
              if s.strip()]
    rc_all = 0
    for name in names:
        # 白名单：只接受已发现且命名合法的变体
        if not (isinstance(name, str) and SAFE_NAME.fullmatch(name)) or name not in vs:
            print(f"[lab_bench] 拒绝未知变体 {name!r}（先 python build_variants.py ...）")
            continue
        # 12-17 硬闸：未训练变体不跑全量评测（§9.3 护栏：未训练档不构成结论）。
        # 允许 --allow-untrained 做管线验证，但强制降级为小样（--limit 4
        # --skip-latency）并把结果名加 -untrained，避免与正式结果混淆。
        trained = _trained_state(name)
        if trained is None:
            if not getattr(args, "allow_untrained", False):
                print(f"[lab_bench] 拒绝 {name}：变体未训练（无 trained/train_state.json）。"
                      f" 未训练档只允许 --allow-untrained 小样管线验证（--limit 4"
                      f" --skip-latency，结果名 {name}-untrained）；全量 core 需先生成权重："
                      f" planix_train.py --variant {name} --steps N", flush=True)
                rc_all |= 1
                continue
            print(f"[lab_bench] {name} 未训练，--allow-untrained → 强制小样"
                  f"（limit=4 skip-latency），结果名 {name}-untrained", flush=True)
            args = argparse.Namespace(**vars(args))
            args.limit = 4 if args.limit is None else min(args.limit, 4)
            args.skip_latency = True
            args.name = (args.name or name) + "-untrained"
        if trained is not None and not getattr(args, "skip_scan_gate", False):
            # 12-17 门：训练后先过 layer_scan（判第二轮 cos<1.0）才评全量
            scan_p = RES / f"scan_{name}.json"
            if not scan_p.exists():
                print(f"[lab_bench] 拒绝 {name}：训练后缺 layer_scan 结果"
                      f"（scan_{name}.json）。先跑 python layer_scan.py --variant "
                      f"{name}（判训练后第二轮 cos<1.0），或加 --skip-scan-gate",
                      flush=True)
                rc_all |= 1
                continue
            import statistics as _stat
            try:
                sd = json.loads(scan_p.read_text(encoding="utf-8"))
            except Exception:  # noqa: BLE001
                sd = {}
            l2 = [c.get("loop2_cos") for c in (sd.get("cross_loop") or [])
                  if c.get("loop2_cos") is not None]
            if l2:
                med = _stat.median(l2)
                # 12-18 修正：**判据要看「相对训前基线的方向」**——
                # 批2 变体实测：snake 未训练基线 0.9905 / hetero 0.9765（未训练就
                # 接近恒等）→ 绝对阈值 <0.995 会让「什么都没学」的变体过门。
                # 真判据：训后第二轮**不能比训前更恒等**（变恒等 = 学会忽略第二轮）。
                # 12-18 09:30 再修：基线**极低**时「不比基线差」会误杀正信号——
                # ffn_only 训前 0.0056 → 训后 0.1817（第二轮明确在做功，远低于
                # 0.995 恒等线），却被原判据判 REJECT。补一条**做功下限**：
                # 训后 < 0.9 = 明确在做功 → 直接放行（无论基线多少）。
                base = None
                bp = RES / f"scan_{name}-untrained.json"
                bd = _load(bp)
                if bd:
                    bl2 = [c.get("loop2_cos") for c in (bd.get("cross_loop") or [])
                           if c.get("loop2_cos") is not None]
                    if bl2:
                        base = _stat.median(bl2)
                if med >= 0.995 or (base is not None and med > base + 0.001
                                    and med >= 0.9):
                    bt = f"{base:.4f}" if base is not None else "无基线"
                    print(f"[lab_bench] 拒绝 {name}：layer_scan 未达标（训后第二轮 "
                          f"cos 中位数 {med:.4f}；训前基线 {bt}）——仍恒等或比训前更恒等，"
                          f"没学到深度复用。重训或 --skip-scan-gate", flush=True)
                    rc_all |= 1
                    continue
                bt = f"，训前基线 {base:.4f}" if base is not None else "（无训前基线）"
                print(f"[lab_bench] {name}: layer_scan 通过（训后第二轮 cos 中位数 "
                      f"{med:.4f}{bt}）", flush=True)
        if "core" in stages:
            out = RES / f"{getattr(args, 'name', None) or name}.json"
            if out.exists() and not args.force:
                print(f"[lab_bench] {name}: core 已有 {out.name}（--force 重跑）")
            else:
                argv = ["--variant", name] + _common_eval_args(args)
                if args.name:
                    if not SAFE_NAME.fullmatch(args.name):
                        raise SystemExit(f"非法结果名 {args.name!r}")
                    argv += ["--name", args.name]
                rc_all |= _call_stage(eb_mod, argv, f"eval_bench {name}")
        if "capacity" in stages:
            out = RES / f"capacity-{name}.json"
            if out.exists() and not args.force:
                print(f"[lab_bench] {name}: capacity 已有 {out.name}")
            else:
                argv = ["--variant", name]
                if args.cpu:
                    argv += ["--device", "cpu"]
                rc_all |= _call_stage(cap_mod, argv, f"capacity_probe {name}")
        if "prefill" in stages:
            out = RES / f"prefill-{name}.json"
            if out.exists() and not args.force:
                print(f"[lab_bench] {name}: prefill 已有 {out.name}")
            else:
                argv = ["--variant", name, "--lengths", args.prefill_lengths]
                if args.cpu:
                    argv += ["--device", "cpu"]
                rc_all |= _call_stage(prf_mod, argv, f"prefill_probe {name}")
        if "needle" in stages:
            out = RES / f"needle-{name}.json"
            if out.exists() and not args.force:
                print(f"[lab_bench] {name}: needle 已有 {out.name}")
            else:
                argv = ["--variant", name, "--lengths", args.lengths,
                        "--suite", "needle"]
                if args.cpu:
                    argv += ["--device", "cpu"]
                rc_all |= _call_stage(ndl_mod, argv, f"needle_variant {name}")
        if "agg" in stages:
            out = RES / f"lcagg-{name}.json"
            if out.exists() and not args.force:
                print(f"[lab_bench] {name}: agg 已有 {out.name}")
            else:
                argv = ["--variant", name, "--lengths", args.lengths,
                        "--suite", "agg", "--out", str(out)]
                if args.cpu:
                    argv += ["--device", "cpu"]
                rc_all |= _call_stage(ndl_mod, argv, f"agg13 {name}")
        if "families" in stages:
            out = RES / f"families-{name}.json"
            if out.exists() and not args.force:
                print(f"[lab_bench] {name}: families 已有 {out.name}")
            else:
                argv = ["--variant", name, "--out", str(out)]
                if args.cpu:
                    argv += ["--device", "cpu"]
                rc_all |= _call_stage(fam_mod, argv, f"family_bench {name}")
    if std:
        if not (isinstance(std, str) and SAFE_NAME.fullmatch(std)) or std not in stds:
            raise SystemExit(f"未知底座 {std!r}（可选: {sorted(stds)}）")
        nm = args.name or f"std-{std}"
        if not SAFE_NAME.fullmatch(nm):
            raise SystemExit(f"非法结果名 {nm!r}")
        if "core" in stages:
            out = RES / f"{nm}.json"
            if out.exists() and not args.force:
                print(f"[lab_bench] {nm}: core 已有 {out.name}")
            else:
                argv = ["--std-model", std] + _common_eval_args(args)
                rc_all |= _call_stage(eb_mod, argv, f"eval_bench {nm}")
        if "capacity" in stages:
            out = RES / f"capacity-{nm}.json"
            if out.exists() and not args.force:
                print(f"[lab_bench] {nm}: capacity 已有 {out.name}")
            else:
                argv = ["--std-model", std]
                if args.cpu:
                    argv += ["--device", "cpu"]
                rc_all |= _call_stage(cap_mod, argv, f"capacity_probe {nm}")
        if "needle" in stages:
            out = RES / f"needle-{nm}.json"
            if out.exists() and not args.force:
                print(f"[lab_bench] {nm}: needle 已有 {out.name}")
            else:
                argv = ["--std-model", std, "--lengths", args.lengths,
                        "--suite", "needle"]
                if args.cpu:
                    argv += ["--device", "cpu"]
                rc_all |= _call_stage(ndl_mod, argv, f"needle_variant {nm}")
        if "agg" in stages:
            out = RES / f"lcagg-{nm}.json"
            if out.exists() and not args.force:
                print(f"[lab_bench] {nm}: agg 已有 {out.name}")
            else:
                argv = ["--std-model", std, "--lengths", args.lengths,
                        "--suite", "agg", "--out", str(out)]
                if args.cpu:
                    argv += ["--device", "cpu"]
                rc_all |= _call_stage(ndl_mod, argv, f"agg13 {nm}")
        if "families" in stages:
            out = RES / f"families-{nm}.json"
            if out.exists() and not args.force:
                print(f"[lab_bench] {nm}: families 已有 {out.name}")
            else:
                argv = ["--std-model", std, "--out", str(out)]
                if args.cpu:
                    argv += ["--device", "cpu"]
                rc_all |= _call_stage(fam_mod, argv, f"family_bench {nm}")
    raise SystemExit(rc_all)


def _load(p: Path):
    try:
        return json.loads(p.read_text(encoding="utf-8"))
    except Exception:  # noqa: BLE001
        return None


def _fmt(x, nd=2):
    if x is None:
        return "-"
    if isinstance(x, float):
        return f"{x:.{nd}f}"
    return str(x)


def cmd_report(args):
    vs = discover_variants()
    names = list(vs)
    extra = [x.strip() for x in (args.names or "").split(",") if x.strip()]
    for x in extra:
        if x not in names:
            names.append(x)
    for p in sorted(RES.glob("std-*.json")):
        if p.stem not in names:
            names.append(p.stem)
    rows = []
    for n in names:
        d = _load(RES / f"{n}.json")
        if not d or "ifeval" not in d:
            continue
        cap = _load(RES / f"capacity-{n}.json") or {}
        ndl = _load(RES / f"needle-{n}.json") or {}
        agg = _load(RES / f"lcagg-{n}.json") or {}
        fam = _load(RES / f"families-{n}.json") or {}
        meta = d.get("meta") or {}
        proto = meta.get("protocol") or {}
        lat = d.get("latency") or {}
        ppl = d.get("ppl") or {}
        wm = cap.get("weight_effective_rank") or {}
        am = cap.get("activation_effective_dim") or {}
        nsum = ndl.get("summary") or {}
        n_by_suite = nsum.get("by_suite") or {}
        needle_part = n_by_suite.get("needle") or nsum
        needle_s = (f"{needle_part.get('passed')}/{needle_part.get('total')}"
                    if needle_part.get("total") else None)
        asum = agg.get("summary") or {}
        agg_s = (f"{asum.get('passed')}/{asum.get('total')}"
                 if asum.get("total") else None)
        fsum = fam.get("summary") or {}
        prf = _load(RES / f"prefill-{n}.json") or {}
        _prows = [r for r in (prf.get("rows") or []) if r.get("ok")]
        _pbest = max(_prows, key=lambda r: r.get("tokens", 0), default=None)
        byl = fsum.get("by_family") or {}
        fam_s = (" · ".join(str(byl.get(k, "-"))
                           for k in ("retrieval", "state", "generation"))
                 if byl else None)
        rows.append({
            "name": n,
            "type": (vs.get(n) or {}).get("kind",
                                          "std" if n.startswith("std-") else "?"),
            # 12-17：trained 列（Y/N/-）——未训练行要一眼可辨，防误读成变体结论
            "trained": ("-" if n.startswith("std-") or n not in vs
                        else ("Y" if _trained_state(n) else "N")),
            "ifeval": (d.get("ifeval") or {}).get("prompt_strict_acc"),
            "mmlu": (d.get("mmlu") or {}).get("acc"),
            "mmlu0": (d.get("mmlu_0shot") or {}).get("acc"),
            "ppl": ppl.get("ppl"),
            "bpb": ppl.get("bpb"),
            "tps": lat.get("decode_tps_p50"),
            "kv": lat.get("kv_bytes_per_token"),
            "w_rank": wm.get("stable_rank_mean"),
            "act_dim": am.get("participation_mean"),
            "ddl_mbit": (round(cap['ddl_bits_bf16'] / 1e6, 1)
                         if cap.get("ddl_bits_bf16") else None),
            "needle": needle_s,
            "agg": agg_s,
            "families": fam_s,
            "prefill_tps": (_pbest.get("prefill_tps") if _pbest else None),
            "prefill_at": (_pbest.get("tokens") if _pbest else None),
            "valid": meta.get("valid"),
            "ev": proto.get("eval_version"),
        })
    rows.sort(key=lambda r: (-(r["ifeval"] or 0), r["name"]))
    lines = ["# Planix-Lab 0.5B 变体排行榜（自动生成，勿手改）", "",
             f"结果目录: `{RES.relative_to(ROOT)}` · 评测口径 eval_bench v2.2",
             "", "| 变体 | 类型 | trained | IFEval-strict | MMLU5 | MMLU0 | PPL | BPB | "
             "decode tok/s | prefill tok/s | prefill@tok | KV B/tok | 权重有效秩 | "
             "激活有效维 | DDL(Mbit) | "
             "needle | agg13 | 三族(检/状/生) | valid | eval_ver |",
             "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
    evs = sorted({r["ev"] for r in rows if r.get("ev")})
    if len(evs) > 1:
        lines.insert(3, f"> ⚠️ 混合评测口径 eval_ver={evs}——跨版本不可比较"
                        f"（compare_results 校验协议指纹）")
    for r in rows:
        lines.append(
            f"| {r['name']} | {r['type']} | {r['trained']} | {_fmt(r['ifeval'], 4)} | "
            f"{_fmt(r['mmlu'])} | {_fmt(r['mmlu0'])} | {_fmt(r['ppl'])} | "
            f"{_fmt(r['bpb'])} | {_fmt(r['tps'])} | {_fmt(r['prefill_tps'], 1)} | "
            f"{r['prefill_at'] or '-'} | {_fmt(r['kv'])} | "
            f"{_fmt(r['w_rank'], 1)} | {_fmt(r['act_dim'], 1)} | "
            f"{_fmt(r['ddl_mbit'], 1)} | {r['needle'] or '-'} | "
            f"{r['agg'] or '-'} | {r['families'] or '-'} | "
            f"{r['valid']} | {r['ev']} |")
    if not rows:
        lines.append("| （暂无结果） | - | - | - | - | - | - | - | - | - | - | - | - | - | - | - | - | - |")
    md = "\n".join(lines) + "\n"
    out = RES / "LAB_LEADERBOARD.md"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(md, encoding="utf-8")
    print(md)
    print(f"[done] -> {out}")


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)

    sp = sub.add_parser("list")
    sp.set_defaults(func=cmd_list)

    sp = sub.add_parser("run")
    sp.add_argument("--variant", nargs="+")
    sp.add_argument("--all", action="store_true")
    sp.add_argument("--std-model")
    sp.add_argument("--stages", default="core,capacity",
                    help="逗号分隔: core,capacity,prefill,needle,agg,families")
    sp.add_argument("--lengths", default="8k,16k")
    sp.add_argument("--prefill-lengths", default="1k,4k,8k,16k",
                    help="prefill 探针的 token 档位")
    sp.add_argument("--force", action="store_true")
    sp.add_argument("--cpu", action="store_true")
    sp.add_argument("--limit", type=int)
    sp.add_argument("--repeat", type=int)
    sp.add_argument("--seed", type=int)
    sp.add_argument("--ppl-docs", type=int)
    sp.add_argument("--name")
    sp.add_argument("--skip-eval", action="store_true")
    sp.add_argument("--skip-latency", action="store_true")
    sp.add_argument("--allow-untrained", action="store_true",
                    help="允许未训练变体跑小样管线验证（强制 limit=4 skip-latency，"
                         "结果名加 -untrained）；全量评测需变体已训练")
    sp.add_argument("--skip-scan-gate", action="store_true",
                    help="跳过「训练后须有 layer_scan 结果（scan_<name>.json）」门")
    sp.set_defaults(func=cmd_run)

    sp = sub.add_parser("report")
    sp.add_argument("--names", default="")
    sp.set_defaults(func=cmd_report)

    args = ap.parse_args()
    rc = args.func(args)
    sys.exit(rc if isinstance(rc, int) else 0)


if __name__ == "__main__":
    main()
