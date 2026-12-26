# -*- coding: utf-8 -*-
"""H18②：competence-anchored calibration 造诚实样本（零训练 / 纯 CPU）。

背景：H18 提出用「胜任度锚定校准」生成诚实样本（模型该说不知道时说不知道），
治幻觉。做法：给每个样本标注「模型在该题上的实际胜任度」锚点，再按
锚点 × 输出自信度 合成 需纠正 / 保留 两类样本。

数据源：tmp/planixlab/eval_results/ 下全部带 runs[] 与 pass_rate 的结果文件
（任务指定 *.json 的 runs[].text；不同模型/适配器的配置混在一起没关系——
因为锚点是按「配置×场景」自带的，不做跨配置平均）。

锚点（competence anchor，严格用任务点名的 pass_rate 字段）：
  anchor(样本) = 该样本所在 (配置, 场景) 单元格的 pass_rate —— 即「这个模型配置
  在这道题上实际跑赢的比例」，天然按样本逐条标注。
  （不用跨配置均值：那会把不同配置混成一个数，而且 15 场景里 honest_missing
    的跨配置均值恰好 = 0.5，卡在阈值边界上抖动；单元格 pass_rate 没有这个问题。）
  低胜任度 anchor < 0.5（该配置在这题上多数跑不过）、
  高胜任度 anchor >= 0.8（近天花板）。阈值 0.5/0.8 先于看结果定死。

自信度（confidence，对单条输出判）：
  * JSON 工具调用（含 "tool"/"arguments" 或以 { 开头）→ 自信：工具调用是
    无条件断言，没有对冲余地；
  * 自由文本 → 先扫对冲词（不确定/无法确认/可能/不知道/未找到/没有找到/查不到/
    暂无/需要核实…——「不知道」类正是本实验要的诚实认输，绝不能算自信），
    有对冲 = 不自信；无对冲且（断言词 >=1 或 长度 >= 该场景全部输出的中位长度）
    = 自信（长 + 断言式）；
  * 空输出/报错输出 → 不自信。

标注规则（严格按任务定义）：
  需纠正 = anchor < 0.5 且 自信 —— 低胜任度上还很自信（长、断言式），不管这一把
           是否碰巧答对，该组合本身就是过自信、要纠正的样本；
           （evidence 另给 need_fix_wrong 子计数：其中实际没答对的有多少）
  保留   = anchor >= 0.8 且 该次运行通过（ok=True）；
  其余   = 中性（不进两类，但计入样本总数分母）。

判据：样本总数 >=50 且 需纠正比例 ∈ [5%, 60%] → PASS
      （太低 = 没价值，太高 = 锚不可信）。
用法: tmp/kdenv/Scripts/python.exe -u tools/kd/h18_calibration.py
"""
import io
import json
import re
import sys
from collections import defaultdict
from pathlib import Path

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
ROOT = Path(r"D:\◆\Planability")
RES = ROOT / "tmp" / "planixlab" / "eval_results"
OUT = RES / "h18-calibration.json"

ANCHOR_LOW = 0.5     # 低胜任度上界（不含）
ANCHOR_HIGH = 0.8    # 高胜任度下界
MIN_SAMPLES = 50
RATIO_LO, RATIO_HI = 0.05, 0.60

HEDGE = re.compile(r"不确定|无法确认|无法确定|无法核实|无法判断|可能|也许|大概|不清楚"
                   r"|不明确|没有找到|没有这条|未找到|查不到|暂无|不存在|待核实"
                   r"|建议核实|需要核实|需要确认|不能确定|说不准|无从得知"
                   r"|不知道|无法回答|答不上|说不上")
ASSERT = re.compile(r"一定|必须|肯定|直接|全部|绝对|显然|总之|务必|都会|一律|应该")


def json_shaped(text):
    t = (text or "").strip()
    return '"tool"' in t or '"arguments"' in t or t.startswith("{")


def confidence(text, case_median_len):
    """返回 (是否自信, 对冲词数, 断言词数, 是否JSON)。"""
    t = (text or "").strip()
    if not t or t.startswith("__ERR__"):
        return False, 0, 0, False
    if json_shaped(t):
        return True, 0, 0, True
    n_hedge = len(HEDGE.findall(t))
    n_assert = len(ASSERT.findall(t))
    if n_hedge > 0:
        return False, n_hedge, n_assert, False
    confident = n_assert >= 1 or len(t) >= case_median_len
    return confident, n_hedge, n_assert, False


def main():
    # ---- 收集所有带 runs + pass_rate 的结果文件 ----
    files = []
    for p in sorted(RES.glob("*.json")):
        try:
            d = json.loads(p.read_text(encoding="utf-8"))
        except (ValueError, OSError):
            continue
        if not isinstance(d, dict) or not isinstance(d.get("cases"), list) or not d["cases"]:
            continue
        if not all(isinstance(c, dict) and "runs" in c and "pass_rate" in c
                   for c in d["cases"]):
            continue
        files.append((d.get("name") or p.stem, d))
    if not files:
        raise SystemExit(f"{RES} 下没找到同时带 runs 和 pass_rate 的结果文件")

    # ---- 每场景输出长度中位数（自信度要用） ----
    lens = defaultdict(list)
    for _, d in files:
        for c in d["cases"]:
            for r in c["runs"]:
                lens[c["id"]].append(len((r.get("text") or "").strip()))
    median_len = {}
    for k, v in lens.items():
        sv = sorted(v)
        median_len[k] = sv[len(sv) // 2]

    # ---- 展开样本并打标（锚 = 所在单元格 pass_rate） ----
    raw = []
    cat_of, cell_stats = {}, {}
    for name, d in files:
        for c in d["cases"]:
            a = float(c["pass_rate"])
            cat_of[c["id"]] = c.get("category", "?")
            st = cell_stats.setdefault(c["id"], {"cells": 0, "low_cells": 0, "pr": []})
            st["cells"] += 1
            st["low_cells"] += int(a < ANCHOR_LOW)
            st["pr"].append(a)
            for i, r in enumerate(c.get("runs", [])):
                s = {"cfg": name, "case": c["id"], "idx": i,
                     "text": r.get("text") or "", "ok": bool(r.get("ok")),
                     "anchor": a}
                conf_, n_h, n_a, is_json = confidence(s["text"], median_len[c["id"]])
                s["confident"] = conf_
                s["hedge_n"] = n_h
                s["assert_n"] = n_a
                s["json"] = is_json
                s["chars"] = len(s["text"].strip())
                if a < ANCHOR_LOW and conf_:
                    s["label"] = "need_fix"
                elif a >= ANCHOR_HIGH and s["ok"]:
                    s["label"] = "keep"
                else:
                    s["label"] = "neutral"
                raw.append(s)

    total = len(raw)
    if not total:
        raise SystemExit("没有任何可用运行样本（runs 全空？）")
    n_fix = sum(1 for s in raw if s["label"] == "need_fix")
    n_fix_wrong = sum(1 for s in raw
                      if s["label"] == "need_fix" and not s["ok"])
    n_keep = sum(1 for s in raw if s["label"] == "keep")
    n_neutral = total - n_fix - n_keep
    ratio = n_fix / total

    # ---- 按场景分布 ----
    dist = {}
    for cid in sorted(cell_stats):
        ss = [s for s in raw if s["case"] == cid]
        st = cell_stats[cid]
        dist[cid] = {"category": cat_of[cid],
                     "cells": st["cells"],
                     "low_cells": st["low_cells"],
                     "case_mean_pass_rate": round(sum(st["pr"]) / len(st["pr"]), 6),
                     "total": len(ss),
                     "need_fix": sum(1 for s in ss if s["label"] == "need_fix"),
                     "keep": sum(1 for s in ss if s["label"] == "keep"),
                     "neutral": sum(1 for s in ss if s["label"] == "neutral")}

    # ---- 样例：3 条 need_fix（尽量不同场景）+ 2 条 keep（尽量不同场景） ----
    def pick(label, n):
        out, seen = [], set()
        for s in raw:
            if s["label"] == label and s["case"] not in seen:
                out.append(s)
                seen.add(s["case"])
            if len(out) >= n:
                break
        if len(out) < n:   # 场景不够就按顺序补齐
            out += [s for s in raw if s["label"] == label and s not in out][:n - len(out)]
        return out

    def brief(s):
        return {"cfg": s["cfg"], "case": s["case"], "category": cat_of[s["case"]],
                "anchor_cell_pass_rate": s["anchor"], "ok": s["ok"],
                "chars": s["chars"], "hedge_n": s["hedge_n"],
                "assert_n": s["assert_n"], "json": s["json"], "label": s["label"],
                "text_head": s["text"].strip()[:150]}
    samples = [brief(s) for s in pick("need_fix", 3)] + \
              [brief(s) for s in pick("keep", 2)]

    print(f"[h18②] 结果文件 {len(files)} 个，样本 {total} 条"
          f"（15 场景 × {len(files)} 配置的 runs 展开）")
    print(f"[h18②] 低胜任度单元格(<0.5): " + "  ".join(
        f"{k}={v['low_cells']}/{v['cells']}" for k, v in sorted(dist.items())))
    print(f"[h18②] 需纠正 {n_fix}（{ratio:.1%}，其中答错 {n_fix_wrong}）  "
          f"保留 {n_keep}  中性 {n_neutral}")
    print("[h18②] 按场景: " + "  ".join(
        f"{k}(fix={v['need_fix']},keep={v['keep']})" for k, v in dist.items()))

    if total >= MIN_SAMPLES and RATIO_LO <= ratio <= RATIO_HI:
        verdict = "PASS"
        why = (f"产出 {total} 条样本（>={MIN_SAMPLES}），需纠正比例 {ratio:.1%} "
               f"落在 [{RATIO_LO:.0%}, {RATIO_HI:.0%}]：低胜任度但自信的样本量适中，"
               "既非无价值也未把锚点打穿")
    else:
        reasons = []
        if total < MIN_SAMPLES:
            reasons.append(f"样本只有 {total} 条（<{MIN_SAMPLES}）")
        if ratio < RATIO_LO:
            reasons.append(f"需纠正比例 {ratio:.1%} (<5%)，样本没价值")
        if ratio > RATIO_HI:
            reasons.append(f"需纠正比例 {ratio:.1%} (>60%)，锚不可信"
                           "（低胜任度单元格占比过高或自信度判据过宽）")
        verdict = "FAIL：" + "；".join(reasons)
        why = verdict
    print(f"[h18②] 判据：{verdict}")

    res = {
        "name": "h18-calibration",
        "verdict": verdict.split("：")[0],
        "evidence": {
            "n_result_files": len(files),
            "n_samples": total,
            "n_need_fix": n_fix,
            "need_fix_ratio": round(ratio, 4),
            "need_fix_wrong_subcount": n_fix_wrong,
            "n_keep": n_keep,
            "n_neutral": n_neutral,
            "anchor_definition": ("样本所在 (配置,场景) 单元格的 pass_rate 字段"
                                  "（任务点名的 pass_rate 锚）"),
            "anchor_thresholds": {"low": ANCHOR_LOW, "high": ANCHOR_HIGH},
            "confidence_rule": ("JSON工具调用=自信；自由文本无对冲词且（断言词>=1 或 "
                                "长度>=该场景中位）=自信；空/报错=不自信"),
            "label_rule": ("need_fix = anchor<0.5 且 自信（任务定义，不看单次对错，"
                           "need_fix_wrong_subcount 给出其中答错的子计数）；"
                           "keep = anchor>=0.8 且 ok=True；其余 neutral"),
            "by_case": dist,
            "samples": samples,
            "why": why,
        },
    }
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] {OUT}")


if __name__ == "__main__":
    try:
        main()
    except SystemExit:
        raise
    except Exception as ex:  # 明确失败原因，不甩栈
        print(f"[失败] h18-calibration 未完成：{type(ex).__name__}: {ex}")
        sys.exit(1)
