"""质量门：对比 no-think 老师行 vs 思考版老师行的 judge strong 率。

12-12 用户校准原则：预算内质量优先，若关思考显著降智就回退。
判决来源 judge.jsonl（verdict: strong/weak，score 1-5）。
分组判据：teacher.jsonl 行带 finish_reason 字段 = no-think 新行；
无该字段 = 思考版旧行（重生成已把截断行归档）。

用法: python judge_quality_cmp.py
"""
import json
from pathlib import Path

KD = Path(__file__).resolve().parent


def load(path, key="id"):
    out = {}
    p = Path(path)
    if not p.exists():
        return out
    with p.open("r", encoding="utf-8") as f:
        for line in f:
            try:
                r = json.loads(line)
            except ValueError:
                continue
            out[r[key]] = r
    return out


def main():
    teach = load(KD / "teacher.jsonl")
    judge = load(KD / "judge.jsonl")
    groups = {"no-think": [], "thinking": []}
    for rid, r in teach.items():
        g = "no-think" if "finish_reason" in r else "thinking"
        v = judge.get(rid, {}).get("verdict")
        groups[g].append((v, judge.get(rid, {}).get("score")))
    for g, rows in groups.items():
        judged = [x for x in rows if x[0]]
        strong = sum(1 for v, _ in judged if v == "strong")
        scores = sorted(s for _, s in judged if isinstance(s, (int, float)))
        med = scores[len(scores) // 2] if scores else None
        n = len(judged)
        print(f"{g:9s} rows={len(rows):4d} judged={n:4d} "
              f"strong={strong:4d} ({strong*100//max(1,n)}%) med_score={med}")


if __name__ == "__main__":
    main()
