"""Planix-Lab 层相似度扫描（发育式后装第一步，零训练零风险；六路精读 12-11）。

原理（AdaDSF 2607.21291 思路）：
  在校准集上逐层算 cos(h_in, h_out)——
  mean cos ≈ 1（>0.95）⇒ 该层对本输入近似恒等 ⇒ 可跳/可压候选；
  0.8–0.95 ⇒ 弱贡献；<0.8 ⇒ 关键层。
loop 变体额外算「跨迭代相似度」（同物理层 loop1 输出 vs loop2 输出）：
  高 ⇒ 后轮冗余（KV 共享 / 减档的直接依据）；低 ⇒ 后轮在干新活。

用法:
  python layer_scan.py --variant convloop [--cpu] [--docs 16] [--seqlen 256]
  python layer_scan.py --std-model lfm2.5-350m
产出: tmp/planixlab/eval_results/scan_<name>.json + 控制台表格
"""
import os

os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")

import argparse
import json
import statistics
import sys
from pathlib import Path

import torch
import torch.nn.functional as F

try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass

LAB = Path(r"D:\◆\Planability\tmp\planixlab")
TMP_KD = Path(r"D:\◆\Planability\tmp\kd")
sys.path.insert(0, str(Path(__file__).resolve().parent))

import eval_bench as eb  # noqa: E402


def load_calib(docs: int, seqlen: int, skip_phase: int = 31):
    """校准集：public_corpus 固定相位稀疏采样（与 eval_bench 的留出相位不用同一个）。"""
    texts = []
    with (TMP_KD / "public_corpus.jsonl").open("r", encoding="utf-8") as f:
        for i, line in enumerate(f):
            if len(texts) >= docs:
                break
            if i % skip_phase != 0:
                continue
            try:
                r = json.loads(line)
            except ValueError:
                continue
            parts = [m.get("content") for m in r.get("messages") or []
                     if isinstance(m.get("content"), str)]
            if parts and sum(len(p) for p in parts) > seqlen:
                texts.append("\n".join(parts))
    return texts


def scan(model, tok, texts, seqlen: int):
    bb = model.base.model if hasattr(model, "base") else getattr(model, "model", model)
    layers = bb.layers
    n_phys = len(layers)
    # 执行计划：loop 变体按 build_plan，标准模型按原序
    # 12-18：拆分计划（ffn_only/attn_only）需要**子模块级** hook——
    # 那两种模式下 decoder layer 的 forward 根本不执行（_forward_part 直接调
    # self_attn/conv/feed_forward），挂在 layer 上的 hook 一次都触发不了
    # → 实测执行位=0、cross_loop 空 → 门不适用。
    steps = None
    if hasattr(model, "config") and hasattr(model.config, "build_steps"):
        steps = model.config.build_steps(n_phys, model.config.num_loops)
        plan = [(ph, lg) for ph, lg, _pt in steps]
    elif hasattr(model, "config") and hasattr(model.config, "build_plan"):
        plan = model.config.build_plan(n_phys, model.config.num_loops)
    else:
        plan = [(i, i) for i in range(n_phys)]
    split_mode = bool(steps) and any(pt != "full" for _ph, _lg, pt in steps)
    base_cfg = getattr(model.base, "config", None) or model.config
    ltypes = getattr(base_cfg, "layer_types", None) or \
        ["full_attention"] * n_phys
    is_loop = hasattr(model, "config") and hasattr(model.config, "build_plan")

    # hook：按调用序记录每层 cos
    seq_calls = []          # 每次 forward 的执行序 cos 列表
    tok_calls = []          # 每次 forward 的 token 间余弦列表（坍缩诊断）
    delta_calls = []        # 每次 forward 的不动点残差列表（CM-72）
    cur = []
    cur_delta = []
    # 12-18 CM-66 坍缩诊断：**token 间**平均余弦（不同 token 的 hidden 彼此多像）。
    # 跨轮 cos→1 只说明「第二轮≈第一轮」，无法区分两种机制：
    #   ① 恒等不动点（状态没变，但 token 之间仍有区分）→ 需要换监督/初始化
    #   ② 状态坍缩（所有 token 表示趋同）→ Huginn 论文明确点名「归一化/注入不合适
    #      → token 间隐藏相关快速趋近 1」，解法是 sandwich norm（CM-67）
    # 这个指标决定我们下一步修哪里，所以必须单独测出来。
    cur_tok = []

    def _token_cos(h):
        """token 间平均余弦（去掉对角线）。h: [B,T,H] → float"""
        if not isinstance(h, torch.Tensor) or h.dim() != 3:
            return None
        if h.shape[0] != 1 or h.shape[1] < 8:
            return None
        v = F.normalize(h[0].detach().float(), dim=-1)
        n = v.shape[0]
        if n * n - n <= 0:
            return None
        sim = v @ v.t()
        off = (sim.sum() - sim.diag().sum()) / (n * n - n)
        return float(off.item())

    def mk_hook():
        def f(mod, inp, out):
            h_in = inp[0].detach().float()
            h_out = (out[0] if isinstance(out, tuple) else out).detach().float()
            if isinstance(h_out, tuple):
                h_out = h_out[0]
            cos = F.cosine_similarity(
                h_out.reshape(-1, h_out.shape[-1]),
                h_in.reshape(-1, h_in.shape[-1]), dim=-1).mean().item()
            cur.append(cos)
            _tc = _token_cos(h_out)
            if _tc is not None:
                cur_tok.append(_tc)
            # 12-18 CM-72：**不动点残差** ‖h_out − h_in‖（逐元素 RMS）
            # 逐轮 cos 只给方向（是否趋同）；不动点残差给**幅度**——
            # 「这一轮到底推进了多少」。恒等偷懒时残差趋 0；
            # 更新过冲（过思考）时残差偏大。两个信号一起看才完整。
            _d = (h_out - h_in)
            cur_delta.append(float(_d.pow(2).mean().sqrt().item()))
        return f

    if split_mode:
        # 12-18：子模块级 hook。**坑**：forward hook 只收**位置参数**，而
        # self_attn/conv 都是全关键字调用（hidden_states=...）→ inp 为空 tuple
        # → 旧写法 IndexError（异常被 PyTorch 吞掉）→ 记录全丢、执行位=0。
        # 解法：with_kwargs=True 的 pre-hook 抓输入 + post-hook 抓输出配对。
        hooks = []
        pending = {}

        def mk_pre():
            def f(mod, args, kwargs):
                h = args[0] if args else None
                if h is None:
                    for k in ("hidden_states", "inputs_embeds", "hidden_state"):
                        if k in kwargs and isinstance(kwargs[k], torch.Tensor):
                            h = kwargs[k]
                            break
                pending[id(mod)] = h
            return f

        def mk_post():
            def f(mod, args, kwargs, out):
                h_in = pending.pop(id(mod), None)
                if h_in is None or not isinstance(h_in, torch.Tensor):
                    return
                h_out = (out[0] if isinstance(out, tuple) else out)
                if isinstance(h_out, tuple):
                    h_out = h_out[0]
                if not isinstance(h_out, torch.Tensor):
                    return
                h_in = h_in.detach().float()
                h_out = h_out.detach().float()
                cos = F.cosine_similarity(
                    h_out.reshape(-1, h_out.shape[-1]),
                    h_in.reshape(-1, h_in.shape[-1]), dim=-1).mean().item()
                cur.append(cos)
                _tc = _token_cos(h_out)
                if _tc is not None:
                    cur_tok.append(_tc)
                _d = (h_out - h_in)
                cur_delta.append(float(_d.pow(2).mean().sqrt().item()))
            return f

        for lyr in layers:
            for attr in ("self_attn", "conv", "feed_forward"):
                sub = getattr(lyr, attr, None)
                if sub is not None and hasattr(sub, "forward"):
                    hooks.append(sub.register_forward_pre_hook(mk_pre(),
                                                              with_kwargs=True))
                    hooks.append(sub.register_forward_hook(mk_post(),
                                                          with_kwargs=True))
    else:
        hooks = [lyr.register_forward_hook(mk_hook()) for lyr in layers]
    try:
        for t in texts:
            ids = tok(t, return_tensors="pt")["input_ids"][:, :seqlen]
            if ids.shape[1] < 32:
                continue
            cur = []
            cur_tok = []
            cur_delta = []
            with torch.no_grad():
                model(input_ids=ids.to(model.device), use_cache=False)
            seq_calls.append(list(cur))
            tok_calls.append(list(cur_tok))
            delta_calls.append(list(cur_delta))
    finally:
        for h in hooks:
            h.remove()

    # 按执行计划聚合：逻辑执行位 -> cos 列表
    n_exec = len(plan)
    per_exec = [[] for _ in range(n_exec)]
    for seq in seq_calls:
        for i in range(min(n_exec, len(seq))):
            per_exec[i].append(seq[i])
    per_exec_tok = [[] for _ in range(n_exec)]
    for seq in tok_calls:
        for i in range(min(n_exec, len(seq))):
            per_exec_tok[i].append(seq[i])
    per_exec_delta = [[] for _ in range(n_exec)]
    for seq in delta_calls:
        for i in range(min(n_exec, len(seq))):
            per_exec_delta[i].append(seq[i])

    rows = []
    for i, (phys, logical) in enumerate(plan):
        vals = per_exec[i]
        if not vals:
            continue
        row = {
            "exec": i, "phys": phys, "logical": logical,
            "type": ltypes[phys] if phys < len(ltypes) else "?",
            "cos_mean": round(statistics.mean(vals), 4),
            "cos_std": round(statistics.pstdev(vals), 4) if len(vals) > 1 else 0.0,
        }
        dv = per_exec_delta[i]
        if dv:
            # 12-18 CM-72：不动点残差（这一轮的推进幅度）
            row["delta_rms"] = round(statistics.mean(dv), 6)
        tv = per_exec_tok[i]
        if tv:
            # 12-18 CM-66：token 间平均余弦（状态坍缩指标）。>0.9 视为趋同。
            row["token_cos_mean"] = round(statistics.mean(tv), 4)
            row["collapse"] = bool(statistics.mean(tv) > 0.9)
        if split_mode:
            row["part"] = steps[i][2]
        rows.append(row)

    # 跨迭代相似度（loop 变体）：同物理层 loop1 输出 vs loop2 输出
    # 用「每层在两次调用间的 input cos」近似不了输出，这里改用逐执行位 cos 对比不可行；
    # 简化：比较同 phys 两轮次的 cos_mean 差异（若第二轮 cos 极高=后轮在执行恒等变换）
    cross = []
    if is_loop and len(plan) > n_phys:
        # 12-18：拆分计划按 (phys, part) 分组——ffn_only 下同一 phys 有
        # attn+ffn+ffn 三次执行，按 phys 分组会把「attn vs ffn」当两轮比（错）；
        # 按 (phys, part) 分组才对应「同一子块的第一轮 vs 第二轮」。
        by_phys = {}
        for r in rows:
            key = (r["phys"], r.get("part")) if split_mode else r["phys"]
            by_phys.setdefault(key, []).append(r)
        for key, rs in sorted(by_phys.items(), key=lambda kv: (kv[0][0] if isinstance(kv[0], tuple) else kv[0])):
            phys = key[0] if isinstance(key, tuple) else key
            if len(rs) >= 2:
                cross.append({
                    "phys": phys, "type": rs[0]["type"],
                    "part": rs[0].get("part"),
                    "loop1_cos": rs[0]["cos_mean"],
                    "loop2_cos": rs[1]["cos_mean"],
                    "delta": round(rs[1]["cos_mean"] - rs[0]["cos_mean"], 4),
                })
    # 12-18 CM-66：坍缩汇总（token 间余弦 → 1 = 状态坍缩，Huginn 论文点名的失败模式）
    _d_all = [r["delta_rms"] for r in rows if "delta_rms" in r]
    _tc_all = [r["token_cos_mean"] for r in rows if "token_cos_mean" in r]
    collapse_ratio = (round(sum(1 for r in rows if r.get("collapse")) / len(rows), 4)
                      if rows else None)
    return {"rows": rows, "cross_loop": cross, "n_phys": n_phys,
            "n_exec": n_exec, "is_loop": is_loop,
            "token_cos_mean": (round(statistics.mean(_tc_all), 4)
                               if _tc_all else None),
            "delta_rms_mean": (round(statistics.mean(_d_all), 6)
                               if _d_all else None),
            "collapse_ratio": collapse_ratio}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--variant")
    ap.add_argument("--std-model")
    ap.add_argument("--cpu", action="store_true")
    ap.add_argument("--docs", type=int, default=16)
    ap.add_argument("--seqlen", type=int, default=256)
    ap.add_argument("--untrained", action="store_true",
                    help="扫未训练 base 权重（绕过 trained 优先），"
                         "输出 scan_<name>-untrained.json 作训前基线")
    args = ap.parse_args()
    name = args.variant or f"std-{args.std_model}"
    if args.untrained and not args.variant:
        raise SystemExit("--untrained 只对 --variant 有意义")
    model, tok, meta = (eb.load_variant(args.variant,
                                        prefer_trained=not args.untrained)
                        if args.variant else eb.load_std(args.std_model))
    if args.untrained:
        name = f"{name}-untrained"
        meta = {**meta, "untrained_baseline": True}
    dev = "cpu" if (args.cpu or not torch.cuda.is_available()) else "cuda"
    if dev == "cpu":
        model = model.float()
    model.to(dev).eval()

    texts = load_calib(args.docs, args.seqlen)
    print(f"[{name}] 校准集 {len(texts)} 段 x<={args.seqlen} tok", flush=True)
    res = scan(model, tok, texts, args.seqlen)

    print(f"\n{'执行位':>4} {'物理层':>4} {'逻辑层':>4} {'类型':<16} {'cos均':>7} {'std':>6} 判定")
    for r in res["rows"]:
        verdict = "≈恒等(可跳候选)" if r["cos_mean"] > 0.95 else \
            ("弱贡献" if r["cos_mean"] > 0.8 else "关键层")
        print(f"{r['exec']:>4} {r['phys']:>4} {r['logical']:>4} "
              f"{r['type']:<16} {r['cos_mean']:>7.3f} {r['cos_std']:>6.3f} {verdict}")
    if res["cross_loop"]:
        print(f"\n跨迭代（同物理层 loop1 vs loop2 的层内 cos）：")
        print(f"{'物理层':>4} {'类型':<16} {'loop1':>7} {'loop2':>7} {'差':>7}")
        for c in res["cross_loop"]:
            print(f"{c['phys']:>4} {c['type']:<16} {c['loop1_cos']:>7.3f} "
                  f"{c['loop2_cos']:>7.3f} {c['delta']:>+7.3f}")

    out_dir = LAB / "eval_results"
    out_dir.mkdir(exist_ok=True)
    (out_dir / f"scan_{name}.json").write_text(
        json.dumps({"name": name, "meta": meta, **res},
                   ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"\n[done] -> {out_dir / ('scan_' + name + '.json')}", flush=True)


if __name__ == "__main__":
    main()