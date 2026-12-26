# -*- coding: utf-8 -*-
"""H18①：循环起点（degenerate 检测器）自动产偏好对（零训练 / 纯 CPU）。

背景：H18 SubQ 提出让 degenerate 检测器自动产出 (好回合, 坏回合) 偏好对，
供主线 X5 数据层使用，不依赖人工标注。

数据源（按任务给的顺序探测，取第一个可用的）：
  tmp/kd/teacher.jsonl        —— 不存在（本机教师轨迹在 tools/kd/ 下）
  tools/kd/teacher.jsonl      —— 3084 条单轮教师轨迹 {id,kind,task,prompt,response,reasoning,tokens}
  tools/kd/judge.jsonl        —— 3088 条 judge 评分 {id,score,verdict,...}，按 id 与教师轨迹 join
  （tmp/kd/m3_recipe_v1.jsonl 等 recipe 文件是单轮工具配方、没有 judge 分，
    并入会稀释统计口径，故不使用；judge*.jsonl 只有分数没有正文，作 join 源。）

退化启发式（可复现，全部只看最终 response + judge 分；阈值先于跑分定死）：
  R0 空输出        : response 去空白后为空
  R1 重复行循环    : 长度>=6 的行里同一行出现 >=3 次，且这些重复行字符数占全文 >=25%
  R2 重复句循环    : 长度>=8 的句子里同一句出现 >=3 次，且重复句字符数占全文 >=25%
  R3 十二元回环    : 文本>=40 字，任一 12 字连续子串出现 >=4 次（短单元机械复读）
  R4 低八元多样性  : 文本>=180 字，unique 8-gram / 总 8-gram < 0.35（信息量低）
  R5 长而空        : 文本>=600 字，unique 16-gram / 总 16-gram < 0.30（长度暴涨但信息低）
  R6 judge 低分    : score <= 3.0（被 judge 打低分的回合）
  命中任一 → 该回合判为 degenerate。
  说明：曾试过把同一组规则扫 reasoning 字段，R3 在 reasoning 上基线命中率 86%
  （推理文本天然重复多、阈值不可迁移），会把正常回合误判成退化，故检测只看
  最终 response（真正要喂进偏好训练的输出）。R4/R5 在本语料 0 命中也保留，
  作为对「长度暴涨但信息量低」的守门规则。

偏好对合成：对每个 degenerate 回合 d，按优先级找好回合 g（非退化且 judge>=4.5）：
  ① 同 prompt（同上下文直接对照，最优）
  ② 同 task：prompt 字符 2-gram Jaccard 最近邻
  ③ 同 kind 最近邻   ④ 全库最近邻
  同层内按 (Jaccard 降序, score 降序, id 升序) 取第一，保证可复现。

判据：非空偏好对 >=100 条 且 退化检出率 <40%（避免把正常回合误判成退化）→ PASS。
用法: tmp/kdenv/Scripts/python.exe -u tools/kd/h18_loop_prefs.py
"""
import io
import json
import re
import sys
from collections import Counter, defaultdict
from pathlib import Path

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
ROOT = Path(r"D:\◆\Planability")
OUT = ROOT / "tmp" / "planixlab" / "eval_results" / "h18-loop-prefs.json"

MIN_PAIRS = 100      # 判据下限
MAX_RATE = 0.40      # 判据上限（检出率）
GOOD_SCORE = 4.5     # 好回合的 judge 分下限
LOW_SCORE = 3.0      # R6 低分阈值


def find_first(paths):
    for p in paths:
        if p.exists():
            return p
    return None


def load_jsonl(path):
    rows = []
    with path.open(encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            try:
                rows.append(json.loads(line))
            except ValueError:
                continue  # 坏行跳过，不让整批失败
    return rows


def loop_rules(text):
    """R0-R5：只看正文的循环/退化启发式，返回命中的规则名列表。"""
    t = text or ""
    if not t.strip():
        return ["R0空输出"]
    out = []
    # R1 重复行
    lines = [l.strip() for l in t.split("\n") if len(l.strip()) >= 6]
    c = Counter(lines)
    if c and c.most_common(1)[0][1] >= 3:
        rep = sum(v * len(k) for k, v in c.items() if v >= 3)
        if rep >= 0.25 * len(t):
            out.append("R1重复行")
    # R2 重复句
    sents = [s for s in re.split(r"[。！？!?\n]", t) if len(s.strip()) >= 8]
    cs = Counter(sents)
    if cs and cs.most_common(1)[0][1] >= 3:
        rep = sum(v * len(k) for k, v in cs.items() if v >= 3)
        if rep >= 0.25 * len(t):
            out.append("R2重复句")
    # R3 十二元回环
    if len(t) >= 40:
        c12 = Counter(t[i:i + 12] for i in range(len(t) - 11))
        if c12.most_common(1)[0][1] >= 4:
            out.append("R3十二元回环")
    # R4 低八元多样性
    if len(t) >= 180:
        g = [t[i:i + 8] for i in range(len(t) - 7)]
        if len(set(g)) / len(g) < 0.35:
            out.append("R4低八元多样")
    # R5 长而空
    if len(t) >= 600:
        g = [t[i:i + 16] for i in range(len(t) - 15)]
        if len(set(g)) / len(g) < 0.30:
            out.append("R5长而空")
    return out


def grams(text):
    t = re.sub(r"\s+", "", text or "")
    return set(t[i:i + 2] for i in range(len(t) - 1))


def jaccard(a, b):
    if not a or not b:
        return 0.0
    return len(a & b) / len(a | b)


def main():
    tpath = find_first([ROOT / "tmp" / "kd" / "teacher.jsonl",
                        ROOT / "tools" / "kd" / "teacher.jsonl"])
    jpath = find_first([ROOT / "tmp" / "kd" / "judge.jsonl",
                        ROOT / "tools" / "kd" / "judge.jsonl"])
    if tpath is None:
        raise SystemExit("找不到教师轨迹文件（tmp/kd/teacher.jsonl 或 tools/kd/teacher.jsonl）")
    if jpath is None:
        raise SystemExit("找不到 judge 评分文件（tmp/kd/judge.jsonl 或 tools/kd/judge.jsonl）")
    teacher = load_jsonl(tpath)
    if not teacher:
        raise SystemExit(f"{tpath} 为空或全部坏行")
    judge = {}
    for r in load_jsonl(jpath):
        judge[r.get("id")] = r
    print(f"[h18①] 教师轨迹 {len(teacher)} 条（{tpath.relative_to(ROOT)}），"
          f"judge 评分 {len(judge)} 条（{jpath.relative_to(ROOT)}）")

    # ---- 逐回合判退化 ----
    degen_rows, rule_hits = [], Counter()
    for r in teacher:
        score = (judge.get(r.get("id")) or {}).get("score")
        rules = loop_rules(r.get("response", ""))
        if score is not None and score <= LOW_SCORE:
            rules.append("R6judge低分")
        r["_score"] = score
        r["_rules"] = rules
        if rules:
            degen_rows.append(r)
            rule_hits.update(rules)

    total = len(teacher)
    rate = len(degen_rows) / total

    # ---- 好回合池：非退化 且 judge>=4.5 ----
    good = [r for r in teacher if not r["_rules"] and (r["_score"] or 0) >= GOOD_SCORE]
    if not good:
        raise SystemExit("没有任何「非退化且 judge>=4.5」的好回合，无法合成偏好对")
    good_pg = {r["id"]: grams(r.get("prompt", "")) for r in good}

    # ---- 为每个退化回合找好回合（四层优先级，层内可复现排序） ----
    def tier_of(d, g):
        if d.get("prompt") == g.get("prompt"):
            return 0
        if d.get("task") == g.get("task"):
            return 1
        if d.get("kind") == g.get("kind"):
            return 2
        return 3

    d_pg = {r["id"]: grams(r.get("prompt", "")) for r in degen_rows}
    pairs, orphan = [], []
    for d in degen_rows:
        best = None  # (tier, -jaccard, -score, id, g)
        for g in good:
            if g["id"] == d["id"]:
                continue
            key = (tier_of(d, g),
                   -jaccard(d_pg[d["id"]], good_pg[g["id"]]),
                   -(g["_score"] or 0), g["id"])
            if best is None or key < best[0]:
                best = (key, g)
        if best is None:
            orphan.append(d["id"])
            continue
        g = best[1]
        pairs.append({
            "chosen": g["id"], "rejected": d["id"],
            "task": d.get("task"), "kind": d.get("kind"),
            "tier": best[0][0],
            "chosen_score": g["_score"], "rejected_score": d["_score"],
            "rejected_rules": d["_rules"],
            "prompt_head": (d.get("prompt") or "")[:80],
            "chosen_head": (g.get("response") or "")[:120],
            "rejected_head": (d.get("response") or "")[:120],
        })

    # ---- 统计 ----
    by_task = defaultdict(lambda: {"turns": 0, "degen": 0, "pairs": 0})
    for r in teacher:
        by_task[r.get("task") or "?"]["turns"] += 1
    for r in degen_rows:
        by_task[r.get("task") or "?"]["degen"] += 1
    for p in pairs:
        by_task[p["task"] or "?"]["pairs"] += 1

    # 3 条样例：尽量取不同 task
    samples, seen_task = [], set()
    for p in pairs:
        if p["task"] not in seen_task:
            samples.append(p)
            seen_task.add(p["task"])
        if len(samples) >= 3:
            break
    if len(samples) < 3:
        samples = pairs[:3]

    ok_pairs = sum(1 for p in pairs if p["chosen"] and p["rejected"])
    print(f"[h18①] 退化检出 : {len(degen_rows)}/{total} = {rate:.1%}  "
          f"规则命中 {dict(rule_hits)}")
    print(f"[h18①] 偏好对   : {ok_pairs} 条（同 prompt 层 "
          f"{sum(1 for p in pairs if p['tier'] == 0)}，孤儿 {len(orphan)}）")
    print(f"[h18①] 按 task  : " + "  ".join(
        f"{k}={v['degen']}/{v['turns']}(对{v['pairs']})"
        for k, v in sorted(by_task.items())))

    if ok_pairs >= MIN_PAIRS and rate < MAX_RATE:
        verdict = "PASS"
        why = (f"自动产出 {ok_pairs} 条非空偏好对（>=100），退化检出率 {rate:.1%} "
               f"(<40%)，未把正常回合大面积误判")
    else:
        reasons = []
        if ok_pairs < MIN_PAIRS:
            reasons.append(f"偏好对只有 {ok_pairs} 条（<100）")
        if rate >= MAX_RATE:
            reasons.append(f"检出率 {rate:.1%} (>=40%)，启发式把正常回合误判成退化")
        verdict = "FAIL：" + "；".join(reasons)
        why = verdict
    print(f"[h18①] 判据：{verdict}")

    res = {
        "name": "h18-loop-prefs",
        "verdict": verdict.split("：")[0],
        "evidence": {
            "data_source": {"teacher": str(tpath.relative_to(ROOT)),
                            "judge": str(jpath.relative_to(ROOT)),
                            "teacher_rows": total, "judge_rows": len(judge)},
            "degen_count": len(degen_rows),
            "degen_rate": round(rate, 4),
            "rule_hits": dict(rule_hits),
            "pair_count": ok_pairs,
            "pair_orphans": len(orphan),
            "pairs_by_task": {k: v["pairs"] for k, v in sorted(by_task.items())},
            "degen_by_task": {k: {"degen": v["degen"], "turns": v["turns"]}
                              for k, v in sorted(by_task.items())},
            "rules": ["R0空输出", "R1重复行>=3次且占比>=25%", "R2重复句>=3次且占比>=25%",
                      "R3十二字子串>=4次", "R4>=180字且8-gram多样<0.35",
                      "R5>=600字且16-gram多样<0.30", "R6judge分数<=3.0"],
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
        print(f"[失败] h18-loop-prefs 未完成：{type(ex).__name__}: {ex}")
        sys.exit(1)
