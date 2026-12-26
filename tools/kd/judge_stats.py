"""judge 结果统计：weak 率 / 编造与 unparsed 率 / 分 kind 分布。

运行: cd tools/kd && python judge_stats.py [--out judge_stats.json]
读 judge.jsonl（gen_api.py --mode judge 产出），断点续跑可重复执行。
"""
import argparse
import json
from collections import defaultdict
from pathlib import Path

IN_NAME = "judge.jsonl"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="judge_stats.json")
    args = ap.parse_args()

    src = Path(IN_NAME)
    if not src.exists():
        raise SystemExit("judge.jsonl 不存在——先跑 gen_api.py --mode judge")
    stats = defaultdict(lambda: {"n": 0, "strong": 0, "weak": 0, "unparsed": 0,
                                 "score_sum": 0.0})
    total = 0
    for line in src.open("r", encoding="utf-8"):
        try:
            j = json.loads(line)
        except ValueError:
            continue
        kind = j.get("kind", "?")
        s = stats[kind]
        s["n"] += 1
        total += 1
        v = j.get("verdict", "")
        if v == "strong":
            s["strong"] += 1
        elif v == "weak":
            s["weak"] += 1
        else:
            s["unparsed"] += 1
        try:
            s["score_sum"] += float(j.get("score", 0))
        except (TypeError, ValueError):
            pass

    report = {}
    print(f"{'kind':<12} {'n':>6} {'strong%':>8} {'weak%':>7} {'unparsed%':>10} {'均分':>6}")
    for kind, s in sorted(stats.items()):
        n = s["n"] or 1
        row = {
            "n": s["n"],
            "strong_pct": round(s["strong"] / n * 100, 1),
            "weak_pct": round(s["weak"] / n * 100, 1),
            "unparsed_pct": round(s["unparsed"] / n * 100, 1),
            "mean_score": round(s["score_sum"] / n, 2),
        }
        report[kind] = row
        print(f"{kind:<12} {s['n']:>6} {row['strong_pct']:>7.1f}% "
              f"{row['weak_pct']:>6.1f}% {row['unparsed_pct']:>9.1f}% "
              f"{row['mean_score']:>6.2f}")
    weak_total = sum(s["weak"] for s in stats.values())
    print(f"\ntotal={total} weak={weak_total}（这些题送 API 层重答）")
    Path(args.out).write_text(json.dumps(
        {"total": total, "kinds": report, "weak_total": weak_total},
        ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"-> {args.out}")


if __name__ == "__main__":
    main()
