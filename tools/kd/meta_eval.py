# -*- coding: utf-8 -*-
"""判分元评测：抽样 + 第二评判一致性分析。

  python meta_eval.py sample                      # 分层抽 150 条 -> tools/kd/meta_eval_ids.json
  python meta_eval.py analyze                     # 主判 vs 各第二评判的一致率 / kappa / 相关
只读 judge.jsonl 与 judge_meta_*.jsonl；唯一写入 = 抽样 id 列表。
"""
import collections
import io
import json
import random
import sys
from pathlib import Path

KD = Path(r"D:\◆\Planability\tools\kd")
out = io.TextIOWrapper(sys.stderr.buffer, encoding="utf-8", errors="replace")
N_PER_STRATUM = 19          # 2 个 verdict × 4 个 kind = 8 层，每层 19 条 ≈ 152 条


def load(name):
    rows = {}
    p = KD / name
    if not p.exists():
        return rows
    for line in p.open(encoding="utf-8"):
        try:
            r = json.loads(line)
        except ValueError:
            continue
        rows[r["id"]] = r          # 同 id 多条取最后一条（与下游 join 口径一致）
    return rows


def sample():
    main = load("judge.jsonl")
    kinds_src = {}
    for line in (KD / "teacher.jsonl").open(encoding="utf-8"):
        r = json.loads(line)
        kinds_src[r["id"]] = r.get("kind")
    strat = collections.defaultdict(list)
    for rid, r in main.items():
        v = r.get("verdict")
        if v in ("strong", "weak"):
            strat[(v, kinds_src.get(rid) or "?")].append(rid)
    rng = random.Random(20261213)  # 统计抽样用固定种子，非加密
    picked, table = [], []
    for key in sorted(strat, key=str):
        ids = sorted(strat[key])
        rng.shuffle(ids)
        take = ids[:N_PER_STRATUM]
        picked += take
        table.append((key, len(ids), len(take)))
    (KD / "meta_eval_ids.json").write_text(json.dumps(sorted(picked), ensure_ascii=False),
                                           encoding="utf-8")
    out.write(f"主判 {len(main)} 条，其中 strong/weak 有结论的 {sum(len(v) for v in strat.values())} 条\n")
    for (v, k), n, t in table:
        out.write(f"  {v:<6} {k:<12} 共 {n:5d} 抽 {t}\n")
    out.write(f"抽样合计 {len(picked)} 条 -> {KD / 'meta_eval_ids.json'}\n")


def kappa(pairs):
    n = len(pairs)
    if not n:
        return float("nan")
    po = sum(a == b for a, b in pairs) / n
    pa = sum(a == "strong" for a, _ in pairs) / n
    pb = sum(b == "strong" for _, b in pairs) / n
    pe = pa * pb + (1 - pa) * (1 - pb)
    return (po - pe) / (1 - pe) if pe < 1 else float("nan")


def pearson(xs, ys):
    n = len(xs)
    if n < 3:
        return float("nan")
    mx, my = sum(xs) / n, sum(ys) / n
    sx = sum((x - mx) ** 2 for x in xs) ** 0.5
    sy = sum((y - my) ** 2 for y in ys) ** 0.5
    return sum((x - mx) * (y - my) for x, y in zip(xs, ys)) / (sx * sy) if sx and sy else float("nan")


def analyze():
    main = load("judge.jsonl")
    ids = set(json.loads((KD / "meta_eval_ids.json").read_text(encoding="utf-8")))
    others = {p.name: load(p.name) for p in sorted(KD.glob("judge_meta_*.jsonl"))
              if not p.name.endswith("_failed.jsonl")}
    human = load("judge_meta_human.jsonl")
    if human:
        others["judge_meta_human.jsonl（人工）"] = human
    if not others:
        out.write("还没有第二评判结果（tools/kd/judge_meta_*.jsonl）\n")
        return
    out.write(f"抽样 {len(ids)} 条\n")
    for name, rows in others.items():
        both = [(main[i], rows[i]) for i in sorted(ids)
                if i in main and i in rows and main[i].get("verdict") in ("strong", "weak")
                and rows[i].get("verdict") in ("strong", "weak")]
        miss = sum(1 for i in ids if i in rows and rows[i].get("verdict") not in ("strong", "weak"))
        if not both:
            out.write(f"\n## {name}: 无可比较的成对结果（已判 {sum(1 for i in ids if i in rows)}，"
                      f"其中无结论 {miss}）\n")
            continue
        pairs = [(a["verdict"], b["verdict"]) for a, b in both]
        agree = sum(x == y for x, y in pairs) / len(pairs)
        cm = collections.Counter(pairs)
        xs = [float(a.get("score") or 0) for a, _ in both]
        ys = [float(b.get("score") or 0) for _, b in both]
        out.write(f"\n## 主判 vs {name}\n")
        out.write(f"  成对 {len(both)}（抽样中无结论 {miss}） | 好坏标签一致率 {agree:.1%} | "
                  f"Cohen's kappa {kappa(pairs):.3f} | 分数 Pearson {pearson(xs, ys):.3f}\n")
        out.write(f"  混淆（主判→他判）: strong→strong {cm[('strong', 'strong')]}  "
                  f"strong→weak {cm[('strong', 'weak')]}  weak→strong {cm[('weak', 'strong')]}  "
                  f"weak→weak {cm[('weak', 'weak')]}\n")
        by = collections.defaultdict(lambda: [0, 0])
        for (a, b) in both:
            k = a.get("kind") or "?"
            by[k][1] += 1
            by[k][0] += a["verdict"] == b["verdict"]
        out.write("  分题型一致率: " + "  ".join(f"{k} {c}/{n}" for k, (c, n) in sorted(by.items())) + "\n")
        fm = sum(1 for a, b in both if a["verdict"] == "weak" and b["verdict"] == "strong")
        out.write(f"  → 主判丢掉但他判认为好的: {fm} 条（占他判 strong 的 "
                  f"{fm / max(1, sum(1 for _, b in both if b['verdict'] == 'strong')):.1%}，"
                  f"即可能被白白丢弃的好数据）\n")
    if "--list" in sys.argv:
        out.write("\n## 不一致样本（主判 strong / 他判 weak 或反之），供人工优先复核\n")
        for name, rows in others.items():
            for i in sorted(ids):
                if i in main and i in rows and main[i].get("verdict") in ("strong", "weak") \
                        and rows[i].get("verdict") in ("strong", "weak") \
                        and main[i]["verdict"] != rows[i]["verdict"]:
                    out.write(f"- {i} [{main[i].get('kind')}] 主判={main[i]['verdict']} "
                              f"({main[i].get('score')}) {str(main[i].get('reason'))[:60]}\n"
                              f"    {name}: {rows[i]['verdict']} ({rows[i].get('score')}) "
                              f"{str(rows[i].get('reason'))[:60]}\n")


if __name__ == "__main__":
    {"sample": sample, "analyze": analyze}[sys.argv[1]]()
