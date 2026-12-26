"""多运行对比（12-13 严谨性配套，v2.1 同步）：协议指纹校验 + 标准表 + 配对检验。

用法:
  python compare_results.py A.json B.json            # 两两配对（McNemar 精确检验）
  python compare_results.py A.json B.json C.json     # 只出标准表 + 指纹校验

要点（对照 AA 方法论）：
  - 指纹不一致（eval_version / 数据集 sha / 温度 / 生成上限 / budget / repeat /
    v2.1 起的 prompt_render / option_shuffle / degeneracy_rule / ppl_corpus）
    直接标 COMPATIBLE=NO——跨口径比数是这个流程里最常见的伪结论来源。
    v2.0 与 v2.1 的 IFEval / PPL 不可比（v2.0 基线已被证伪，见 eval_bench 文件头）。
  - 配对检验只在两运行、同 key 逐题对齐时给：b/c = 只有 A 对 / 只有 B 对的题数，
    p = 2*Σ_{i<=min(b,c)} C(n,i) 0.5^n（精确二项，双边）；Δ 用配对 bootstrap CI。
  - item 是否算"对"：重复内均值 >= 0.5（repeat=1 即 0/1，与主指标一致）。
    IFEval 用主口径（空回答与退化输出不计通过）。
"""
import argparse
import json
import math
import random
import sys
from pathlib import Path

FINGERPRINT_KEYS = ("eval_version", "temperature", "repeat", "ifeval_max_tokens",
                    "mmlu_max_tokens", "mmlu0_max_tokens", "tok_budget", "seed",
                    "limit", "prompt_render", "option_shuffle", "degeneracy_rule",
                    "ppl_corpus")
TASKS = ("ifeval", "mmlu", "mmlu_0shot")
TASK_LABEL = {"ifeval": "IFEval", "mmlu": "MMLU-5shot", "mmlu_0shot": "MMLU-0shot"}


def load(p):
    return json.loads(Path(p).read_text(encoding="utf-8"))


def proto(d):
    return (d.get("meta") or {}).get("protocol") or {}


def compat(runs):
    issues = []
    base = proto(runs[0][1])
    if not base:
        issues.append("首个文件无 protocol 指纹（v1 旧结果），不可配对/跨口径")
    for k in FINGERPRINT_KEYS:
        if k == "prompt_render":
            # 跨壳比较时模板内容必然不同（每个壳用自己的对话模板）——这里只要求
            # 渲染模式一致（chat/raw + 思考开关）；模板 sha 与 BOS 仅作信息展示。
            vals = {f"mode={(proto(d).get(k) or {}).get('mode')}"
                    f"/thinking={(proto(d).get(k) or {}).get('thinking')}" for _, d in runs}
            if len(vals) > 1:
                issues.append(f"prompt_render 的渲染模式不一致: {sorted(vals)}")
            continue
        vals = {str(proto(d).get(k)) for _, d in runs}
        if len(vals) > 1:
            issues.append(f"{k} 不一致: {sorted(vals)}")
        elif k == "degeneracy_rule" and base.get(k) is None:
            issues.append(f"{k} 缺失（v2.0 及更早的结果）：IFEval/PPL 与 v2.1+ 不可比")
    ds = {}
    for _, d in runs:
        other = proto(d).get("datasets") or {}
        if ds and other and ds != other:
            issues.append(f"数据集指纹不一致: {ds} vs {other}")
        ds = ds or other
    shas = {(d.get("ppl") or {}).get("docs_sha") for _, d in runs if d.get("ppl")}
    if None in shas:
        issues.append("PPL 结果缺留出集指纹 docs_sha（v2.0 及更早的口径）：PPL/BPB 不可比")
    shas.discard(None)
    if len(shas) > 1:
        issues.append(f"PPL 留出集不一致（docs_sha）: {sorted(shas)}")
    return issues


def item_scores(task_result):
    """details → {key: item 得分均值}；无 details 返回 None（v1）。"""
    if not task_result:
        return None
    det = task_result.get("details")
    if not det:
        return None
    out = {}
    for it in det:
        key = str(it.get("key", it.get("qid")))
        outs = it.get("outcomes") or []
        if not outs:
            out[key] = 0.0
            continue
        out[key] = sum(1.0 for o in outs if o == "correct") / len(outs)
    return out


def mcnemar(a, b, n_boot=2000, seed=0):
    keys = [k for k in a if k in b]
    if not keys:
        return None
    only_a = sum(1 for k in keys if a[k] >= 0.5 and b[k] < 0.5)
    only_b = sum(1 for k in keys if b[k] >= 0.5 and a[k] < 0.5)
    n = only_a + only_b
    deltas = [a[x] - b[x] for x in keys]
    base = {"paired": len(keys), "only_a_correct": only_a, "only_b_correct": only_b,
            "delta": round(sum(deltas) / len(deltas), 4)}
    if n == 0:
        # 没有任何一题结果不同（含自比）：p=1、Δ=0，字段形状与非零情形一致
        # （12-13 实测旧版此处返回缺字段的字典，配对检验直接 KeyError）
        return {**base, "p_exact": 1.0, "delta_ci95": (0.0, 0.0)}
    k = min(only_a, only_b)
    p = min(1.0, 2.0 * sum(math.comb(n, i) for i in range(k + 1)) * 0.5 ** n)
    rng = random.Random(seed)            # 统计重抽样用固定种子，非加密
    boots = []
    for _ in range(n_boot):
        boots.append(sum(rng.choice(deltas) for _ in deltas) / len(deltas))
    boots.sort()
    return {
        **base,
        "p_exact": round(p, 4),
        "delta_ci95": (round(boots[int(n_boot * 0.025)], 4),
                       round(boots[min(n_boot - 1, int(n_boot * 0.975))], 4)),
    }


def fmt_task(name, r):
    if not r:
        return f"| {name} | — | — | — | — | — | — |"
    acc = r.get("acc", r.get("prompt_strict_acc"))
    ci = r.get("ci95") or ("?", "?")
    net = r.get("net", "?")
    ref = r.get("refusal_or_abstain_rate", "?")
    tr = r.get("truncated", "?")
    la = (r.get("len_adj") or {}).get("acc", "?")
    vb = r.get("verbosity") or {}
    med = vb.get("median_tokens", "?")
    deg = r.get("degenerate_rate", "?")
    if "prompt_strict_acc_official" in r:
        extra = (f" 官方口径={r['prompt_strict_acc_official']}"
                 f"（退化碰瓷 {r.get('passes_among_degenerate')} 条）"
                 f" loose={r['prompt_loose_acc']} 空回答={r.get('empty_responses')}")
    elif "pred_dist" in r:
        extra = f" 机会={r.get('chance')} 预测分布={r['pred_dist']}"
    else:
        extra = ""
    return (f"| {name} | {acc} ({ci[0]}–{ci[1]}) | {net} | {ref} | {deg} | {tr} "
            f"| {la} | {med}{extra} |")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("files", nargs="+")
    args = ap.parse_args()
    runs = [(Path(f).stem, load(f)) for f in args.files]
    if len(runs) < 1:
        raise SystemExit("至少一个结果文件")

    print("## 协议指纹")
    issues = compat(runs)
    if issues:
        for i in issues:
            print(f"- ⚠ {i}")
        print("- 结论：COMPATIBLE=NO —— 以下数值不可作为同口径对比结论使用")
    else:
        print("- OK：协议一致（版本/温度/上限/budget/repeat/渲染/重排/退化规则/PPL 留出集/数据集）")

    print("\n## 标准表（acc=主口径：空回答与退化输出不计通过）")
    print("| 运行/任务 | acc (95% CI) | net | 弃权率 | 退化率 | 截断 | len_adj | 中位tokens |")
    print("|---|---|---|---|---|---|---|---|---|")
    for name, d in runs:
        for task in TASKS:
            if d.get(task):
                print(fmt_task(f"{name} · {TASK_LABEL[task]}", d[task]))
        lat = d.get("latency") or {}
        print(f"| {name} · 延迟 | decode {lat.get('decode_tps_p50', '?')} tok/s "
              f"(min {lat.get('decode_tps_min', '?')}) | ttft "
              f"{lat.get('first_token_p50_ms', '?')} ms | | | | | |")
        ppl = d.get("ppl")
        if ppl:
            src = " ".join(f"{k.split('/')[-1][:18]}={v['ppl']}" for k, v in
                           (ppl.get("by_source") or {}).items())
            print(f"| {name} · PPL/BPB | {ppl.get('ppl')} / {ppl.get('bpb')} "
                  f"({ppl.get('docs')} 篇, 留出集 {ppl.get('docs_sha')}) | {src} | | | | | |")
        elif "ppl" in d:
            print(f"| {name} · PPL/BPB | —（http 后端不提供） | | | | | | |")
        if d.get("meta", {}).get("valid") is False:
            print(f"| {name} · 有效性 | ❌ INVALID {d['meta'].get('invalid_reasons')} | | | | | | |")

    if len(runs) == 2 and not issues:
        print("\n## 配对检验（McNemar 精确二项；item 级对齐）")
        a_name, a = runs[0]
        b_name, b = runs[1]
        for task in TASKS:
            sa = item_scores(a.get(task))
            sb = item_scores(b.get(task))
            if sa is None or sb is None:
                continue
            m = mcnemar(sa, sb)
            if not m:
                print(f"- {TASK_LABEL[task]}: 无可对齐题，跳过")
                continue
            print(f"- {TASK_LABEL[task]}: n={m['paired']} 题；只有 {a_name} 对 "
                  f"{m['only_a_correct']}，只有 {b_name} 对 {m['only_b_correct']}；"
                  f"Δ={m['delta']:+.3f} (CI {m['delta_ci95'][0]:+.3f}~"
                  f"{m['delta_ci95'][1]:+.3f})；McNemar p={m['p_exact']}"
                  + ("  ← 显著(p<0.05)" if m["p_exact"] < 0.05 else "  ← 不显著"))
            if m["paired"] < 40:
                print(f"  （n={m['paired']} 偏小，最小可检出差异有限；判读请结合 CI）")


if __name__ == "__main__":
    for stream in (sys.stdout, sys.stderr):     # 终端是 GBK，统一按 UTF-8 输出
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(encoding="utf-8", errors="replace")
    main()
