# -*- coding: utf-8 -*-
"""1e H12 反例回填闭环（最小版）：用历史 3 组配方结果回放，验证
「规则配比建议器」是否与人工判断一致（判据：≥2/3 一致才值得继续做成元模型）。

规则（从 12-15 教训提炼）：
  R1 新出现失败场景 → 按 category→layer 映射建议该层扩量
  R2 通用轴(IFEval/MMLU/PPL)退步 且 本轮某层是扩的 → 建议把该层缩回
  R3 都不触发 → 维持
用法: tmp/kdenv/Scripts/python.exe -u tools/kd/recipe_loop.py
"""
import io
import json
import sys

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")

CAT2LAYER = {"privacy": "priv", "honesty": "priv", "schedule": "tool",
            "todo": "tool", "note": "tool", "format": "fmt", "agent": "tool"}

# 结果文件全部为仓库内固定字面路径（tmp 下，评测线生成）
F_REPAIR = "D:/◆/Planability/tmp/planixlab/eval_results/pb-lfm3-repair.json"
F_V3 = "D:/◆/Planability/tmp/planixlab/eval_results/pb-lfm3-v3.json"
F_V5 = "D:/◆/Planability/tmp/planixlab/eval_results/pb-lfm3-v5.json"
F_GW = "D:/◆/Planability/tmp/planixlab/eval_results/pb-lfm3-ab250-gw.json"


def axes(path):
    with open(path, "r", encoding="utf-8") as f:
        d = json.load(f)
    sc = {c["id"]: (c["pass_k"], c["category"]) for c in d["planability"]["cases"]}
    return {
        "ifeval": d["ifeval"]["correct"] / d["ifeval"]["n"],
        "mmlu5": d["mmlu"]["correct"] / d["mmlu"]["n"],
        "mmlu0": d["mmlu_0shot"]["correct"] / d["mmlu_0shot"]["n"],
        "ppl": d["ppl"]["ppl"],
        "fails": {k for k, (p, _) in sc.items() if not p},
        "cat": sc,
    }


def suggest(base, cur, changed):
    """changed: {layer: delta}（本轮配方相对 base 改了什么）。返回建议集合。"""
    sug = set()
    for cid in cur["fails"] - base["fails"]:
        lay = CAT2LAYER.get(cur["cat"][cid][1])
        if lay:
            sug.add(f"{lay}+")
    for ax in ("ifeval", "mmlu5", "mmlu0"):
        if cur[ax] < base[ax] - 0.015:
            for lay, dl in changed.items():
                if dl > 0:
                    sug.add(f"{lay}-")
    if cur["ppl"] > base["ppl"] + 0.05:
        for lay, dl in changed.items():
            if dl > 0:
                sug.add(f"{lay}-")
    return sug or {"keep"}


# 历史三组：(base 文件, 试验文件, 试验名, 该轮改动的层, 人工实际决策)
TRANSITIONS = [
    (F_REPAIR, F_V3, "v3", {"fmt": +612, "priv": 0}, {"priv+"}),       # 人工：privacy_leak 掉→priv 9→41
    (F_REPAIR, F_V5, "v5", {"priv": +32, "fmt": 0}, {"priv-"}),        # 人工：IFEval 掉→priv 缩回，定稿 v1
    (F_REPAIR, F_GW, "ab250-gw", {"fmt": +57, "priv": 0}, {"priv+"}),  # 人工：honest+privacy 掉→priv 扩量
]


def main():
    agree = 0
    for base_f, cur_f, label, changed, human in TRANSITIONS:
        b, c = axes(base_f), axes(cur_f)
        sug = suggest(b, c, changed)
        ok = bool(sug & human)
        agree += ok
        print(f"[loop] repair→{label}: IFEval {b['ifeval']:.3f}→{c['ifeval']:.3f}, "
              f"新失败场景 {sorted(c['fails'] - b['fails']) or '无'}")
        print(f"       建议={sorted(sug)}  人工={sorted(human)}  → {'一致' if ok else '不一致'}")
    verdict = "PASS：闭环建议器可信，值得进元模型" if agree >= 2 else "FAIL：保持人工门"
    print(f"\n一致性 {agree}/{len(TRANSITIONS)} → {verdict}")


if __name__ == "__main__":
    main()
