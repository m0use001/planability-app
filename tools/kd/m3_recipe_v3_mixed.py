# -*- coding: utf-8 -*-
"""组装「按约束选老师」的混合格式层（12-15 夜，Bolt vs 网关 A/B 之后）。

动机：两个老师对不同格式约束的服从率不一样（见 tmp/kd/teacher_constraint_stats.py）。
规则：
  - 某题只有一个老师产出 → 用它（把该老师的覆盖补上）
  - 两个老师都产出 → 看该题所属约束谁服从率高，用强的那个；同率则用 --prefer
  - 产出 id 归一（gfmt-ins-00215 / bfmt-ins-00215-no_md → ins-00215）

用法:
  python tools/kd/m3_recipe_v3_mixed.py --v1 tmp/kd/m3_recipe_v1.jsonl \
      --gw tmp/kd/gw_fmt250.jsonl --bolt tmp/kd/bolt_fmt250.jsonl \
      --out tmp/kd/recipe_ab250_mixed.jsonl
"""
import argparse
import json
from collections import Counter, defaultdict
from pathlib import Path

ROOT = Path(r"D:\◆\Planability")
CONSTRAINTS = {"no_md", "two_para", "short60", "enum3"}


def load(path):
    rows = []
    p = Path(path)
    if not p.is_absolute():
        p = ROOT / p
    if not p.exists():
        return rows
    for line in p.read_text(encoding="utf-8").splitlines():
        if line.strip():
            rows.append(json.loads(line))
    return rows


def task_key(row):
    """gfmt-ins-00215 / bfmt-ins-00215-no_md → ins-00215"""
    rid = str(row.get("id", ""))
    for pre in ("gfmt-", "bfmt-"):
        if rid.startswith(pre):
            rid = rid[len(pre):]
            break
    parts = rid.split("-")
    if len(parts) > 1 and parts[-1] in CONSTRAINTS:
        parts = parts[:-1]
    return "-".join(parts)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--v1", default="tmp/kd/m3_recipe_v1.jsonl")
    ap.add_argument("--gw", default="tmp/kd/gw_fmt250.jsonl")
    ap.add_argument("--bolt", default="tmp/kd/bolt_fmt250.jsonl")
    ap.add_argument("--out", default="tmp/kd/recipe_ab250_mixed.jsonl")
    ap.add_argument("--min-fmt", type=int, default=150,
                    help="格式层有效样本下限（低于则拒绝组装）")
    ap.add_argument("--prefer", choices=["bolt", "gw"], default="bolt",
                    help="同约束同率时的默认偏好")
    args = ap.parse_args()

    v1 = load(args.v1)
    gw = load(args.gw)
    bolt = load(args.bolt)
    det = [r for r in v1 if r.get("layer") != "fmt"]

    by_gw = defaultdict(list)
    by_bolt = defaultdict(list)
    for r in gw:
        by_gw[task_key(r)].append(r)
    for r in bolt:
        by_bolt[task_key(r)].append(r)

    # 每约束的「产出题数」（分母用两老师并集的题数，避免偏差）
    constraint_of = {}
    all_keys = set(by_gw) | set(by_bolt)
    for k in all_keys:
        row = (by_gw.get(k) or by_bolt.get(k))[0]
        constraint_of[k] = row.get("constraint", "?")
    total_per_c = Counter(constraint_of.values())
    gw_per_c = Counter(constraint_of[k] for k in by_gw if k in constraint_of)
    bolt_per_c = Counter(constraint_of[k] for k in by_bolt if k in constraint_of)
    print("[v3] 每约束产出率（分母=两老师并集题数）:")
    for c in sorted(total_per_c):
        n = total_per_c[c]
        print(f"     {c:10} 题数={n:4} gw={gw_per_c.get(c,0):4} bolt={bolt_per_c.get(c,0):4}"
              f"  gw率={gw_per_c.get(c,0)/n:.0%} bolt率={bolt_per_c.get(c,0)/n:.0%}")

    picked = []
    mix_stat = Counter()
    for k in sorted(all_keys):
        g = (by_gw.get(k) or [None])[0]
        b = (by_bolt.get(k) or [None])[0]
        c = constraint_of[k]
        if g and b:
            gr = gw_per_c.get(c, 0) / max(1, total_per_c[c])
            br = bolt_per_c.get(c, 0) / max(1, total_per_c[c])
            if abs(gr - br) < 1e-9:
                chosen = b if args.prefer == "bolt" else g
                mix_stat[f"both->tie->{args.prefer}"] += 1
            elif br > gr:
                chosen = b
                mix_stat["both->bolt-stronger"] += 1
            else:
                chosen = g
                mix_stat["both->gw-stronger"] += 1
        elif b:
            chosen = b
            mix_stat["bolt-only"] += 1
        elif g:
            chosen = g
            mix_stat["gw-only"] += 1
        else:
            continue
        row = dict(chosen)
        row["layer"] = "mixed-fmt"
        row["src"] = f"mixed-teacher:{chosen.get('src', '?')}"
        picked.append(row)

    print(f"[v3] v1={len(v1)} det={len(det)} gw={len(gw)} bolt={len(bolt)} "
          f"picked={len(picked)}")
    print("[v3] mix:", dict(mix_stat))
    print("[v3] picked constraints:", dict(Counter(r.get("constraint") for r in picked)))
    if len(picked) < args.min_fmt:
        raise SystemExit(f"[v3] 混合格式层样本不足（{len(picked)} < {args.min_fmt}），拒绝组装")
    out = det + picked
    p = ROOT / args.out if not Path(args.out).is_absolute() else Path(args.out)
    p.parent.mkdir(parents=True, exist_ok=True)
    with p.open("w", encoding="utf-8") as fh:
        for r in out:
            fh.write(json.dumps(r, ensure_ascii=False) + "\n")
    print(f"[v3] wrote {len(out)} rows -> {p}")
    print("[v3] layers:", dict(Counter(r.get("layer") for r in out)))


if __name__ == "__main__":
    main()
