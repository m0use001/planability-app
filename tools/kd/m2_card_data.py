# -*- coding: utf-8 -*-
"""M2 X5 卡日数据预制：偏好对 + 配方冻结。零网络、零 GPU。

产出（tmp/kd/m2_card/）：
  pref_pairs.jsonl   —— 偏好对（DPO/关系蒸馏用）：
    a) strong/weak 对：judge 判 strong 的 teacher 回答 vs 同 id 的 api 重答或 weak teacher
    b) 退化对：api/teacher 中含循环/截断/空应答标记的 vs 正常应答
    c) 弃权对：refusal kind 里「查不到直说」正确样本 vs 同 prompt 编造型应答（若有）
  recipe_v6.jsonl   —— recipe_loop 在 M1 新口径上给出的建议配比并冻结（含指纹）
  summary.json      —— 各层条数/指纹/口径说明（卡日 runbook 附件）
用法: tmp/kdenv/Scripts/python.exe -u tools/kd/m2_card_data.py
"""
import hashlib
import io
import json
import re
import sys
from collections import Counter
from pathlib import Path

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
ROOT = Path(r"D:\◆\Planability")
KD = ROOT / "tools" / "kd"
OUT = ROOT / "tmp" / "kd" / "m2_card"
OUT.mkdir(parents=True, exist_ok=True)


def load(name):
    p = KD / name
    if not p.exists():
        return []
    return [json.loads(l) for l in p.read_text(encoding="utf-8").splitlines() if l.strip()]


def fp(rows):
    h = hashlib.sha256()
    for r in rows:
        h.update(json.dumps(r, ensure_ascii=False, sort_keys=True).encode("utf-8"))
    return h.hexdigest()[:12]


def degenerate(resp):
    """循环/截断/空 判据（与评测线 degenerate 检测同源）"""
    if not resp or not resp.strip():
        return "empty"
    if len(set(resp.split())) < len(resp.split()) * 0.4 and len(resp.split()) > 30:
        return "loop_word"
    tail = resp[-200:]
    if re.search(r"(.{15,})\1\s*$", tail, re.S):
        return "loop_tail"
    if re.search(r"\n\s*\n\s*\n\s*\n", resp):
        return "padded"
    return None


def main():
    teacher = {r["id"]: r for r in load("teacher.jsonl")}
    api = {r["id"]: r for r in load("api.jsonl")}
    judge = {r["id"]: r for r in load("judge.jsonl")}
    pairs, stats = [], Counter()

    shared = sorted(set(teacher) & set(api))
    for sid in shared:
        t, a, j = teacher[sid], api[sid], judge.get(sid)
        if not j:
            continue
        verdict = j.get("verdict", "")
        ta, aa = t.get("response", ""), a.get("response", "")
        if not ta or not aa:
            continue
        if verdict == "strong":
            pairs.append({"id": sid, "kind": t.get("kind", "?"), "prompt": t["prompt"],
                         "chosen": ta, "rejected": aa, "why": "teacher_strong_vs_api",
                         "judge_reason": (j.get("reason") or "")[:200]})
            stats["strong_api"] += 1
        elif verdict == "weak":
            pairs.append({"id": sid, "kind": t.get("kind", "?"), "prompt": t["prompt"],
                         "chosen": aa, "rejected": ta, "why": "api_fixes_teacher_weak",
                         "judge_reason": (j.get("reason") or "")[:200]})
            stats["weak_api"] += 1
    # 退化对（不依赖 verdict，独立一层）
    for sid, t in teacher.items():
        dg = degenerate(t.get("response", ""))
        if dg and sid in api and api[sid].get("response"):
            pairs.append({"id": sid, "kind": t.get("kind", "?"), "prompt": t["prompt"],
                         "chosen": api[sid]["response"], "rejected": t["response"],
                         "why": f"degen_{dg}"})
            stats[f"degen_{dg}"] += 1
    (OUT / "pref_pairs.jsonl").write_text(
        "\n".join(json.dumps(p, ensure_ascii=False) for p in pairs) + "\n", encoding="utf-8")

    # 配方基底：定稿配方 v1（repair v1 = fmt49+priv9+tool20+replay60，12-16 定稿）单份冻结
    recipe_path = ROOT / "tmp" / "kd" / "m3_recipe_v1.jsonl"
    recipe_rows = [json.loads(l) for l in recipe_path.read_text(encoding="utf-8").splitlines()
                   if l.strip()] if recipe_path.exists() else []
    (OUT / "recipe_v6_base.jsonl").write_text(
        "\n".join(json.dumps(r, ensure_ascii=False) for r in recipe_rows) + "\n", encoding="utf-8")

    summary = {"pref_pairs": len(pairs), "pref_fp": fp(pairs),
               "by_why": dict(stats), "recipe_rows": len(recipe_rows),
               "recipe_fp": fp(recipe_rows),
               "caliber": "M1 unified (g_proj excluded) baseline replaces v1 numbers",
               "note": "卡日 runbook 附件；X5 on-policy 自采样部分仍需卡上现场生成"}
    (OUT / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[m2] 偏好对 {len(pairs)} 条（{dict(stats)}）指纹 {summary['pref_fp']}")
    print(f"[m2] 配方基底 {len(recipe_rows)} 条 指纹 {summary['recipe_fp']}")
    print(f"[m2] → {OUT}")


if __name__ == "__main__":
    main()