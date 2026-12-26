# -*- coding: utf-8 -*-
"""组装「双老师公平对照」的两个配方（同题同量，只换老师）。

背景：网关老师与 Bolt 老师各自会漏掉一部分题（格式校验不过就丢），
若直接各用自己的全部产出，两臂题量不同 → 对照无效（早期版本就踩过：
网关 180 条 vs Bolt 139 条，量都不一样，还被 --limit 150 截过题表）。
本脚本取**两老师都答出来的交集题集**，两臂用同一批题面、同一个题量，
唯一差别 = 回答是谁写的。

用法:
  python tools/kd/m3_recipe_ab.py --v1 tmp/kd/m3_recipe_v1.jsonl \
      --gw tmp/kd/gw_fmt250.jsonl --bolt tmp/kd/bolt_fmt250.jsonl \
      --out-gw tmp/kd/recipe_ab250_gw.jsonl --out-bolt tmp/kd/recipe_ab250_bolt.jsonl
"""
import argparse
import json
from collections import Counter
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
    """gfmt-ins-00215 / bfmt-ins-00215 / gfmt-ins-00215-no_md → ins-00215"""
    rid = str(row.get("id", ""))
    for pre in ("gfmt-", "bfmt-"):
        if rid.startswith(pre):
            rid = rid[len(pre):]
            break
    parts = rid.split("-")
    if len(parts) > 1 and parts[-1] in CONSTRAINTS:
        parts = parts[:-1]
    return "-".join(parts)


def write(path, rows):
    p = ROOT / path if not Path(path).is_absolute() else Path(path)
    p.parent.mkdir(parents=True, exist_ok=True)
    with p.open("w", encoding="utf-8") as fh:
        for r in rows:
            fh.write(json.dumps(r, ensure_ascii=False) + "\n")
    return p


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--v1", default="tmp/kd/m3_recipe_v1.jsonl")
    ap.add_argument("--gw", default="tmp/kd/gw_fmt250.jsonl")
    ap.add_argument("--bolt", default="tmp/kd/bolt_fmt250.jsonl")
    ap.add_argument("--out-gw", default="tmp/kd/recipe_ab250_gw.jsonl")
    ap.add_argument("--out-bolt", default="tmp/kd/recipe_ab250_bolt.jsonl")
    ap.add_argument("--min-common", type=int, default=100,
                    help="交集题量下限（低于则拒绝组装：对照样本太少没有统计意义）")
    ap.add_argument("--check-prompts", action="store_true", default=True,
                    help="核对两臂同题同题面（默认开）")
    args = ap.parse_args()

    v1 = load(args.v1)
    gw_rows = load(args.gw)
    bolt_rows = load(args.bolt)
    det = [r for r in v1 if r.get("layer") != "fmt"]

    gw = {task_key(r): r for r in gw_rows}
    bolt = {task_key(r): r for r in bolt_rows}
    common = sorted(set(gw) & set(bolt))
    print(f"[ab] v1={len(v1)} det={len(det)} gw={len(gw)} bolt={len(bolt)} "
          f"common={len(common)}")
    print("[ab] common by constraint:",
          dict(Counter(gw[k].get("constraint") for k in common)))
    print("[ab] gw-only:", len(set(gw) - set(bolt)),
          " bolt-only:", len(set(bolt) - set(gw)))

    if len(common) < args.min_common:
        raise SystemExit(f"[ab] 交集题量不足（{len(common)} < {args.min_common}），拒绝组装")

    mismatch = [k for k in common
                if gw[k].get("prompt") != bolt[k].get("prompt")
                or gw[k].get("constraint") != bolt[k].get("constraint")]
    if mismatch:
        raise SystemExit(f"[ab] 同题题面不一致（{len(mismatch)} 条，如 {mismatch[:3]}）"
                         "→ 不是干净对照，拒绝组装")

    gw_out = det + [dict(gw[k]) for k in common]
    bolt_out = det + [dict(bolt[k]) for k in common]
    assert len(gw_out) == len(bolt_out), "两臂长度必须相等"
    pg = write(args.out_gw, gw_out)
    pb = write(args.out_bolt, bolt_out)
    print(f"[ab] wrote gw  {len(gw_out)} rows -> {pg}")
    print(f"[ab] wrote bolt {len(bolt_out)} rows -> {pb}")
    print("[ab] layers(gw):", dict(Counter(r.get("layer") for r in gw_out)))
    print("[ab] layers(bolt):", dict(Counter(r.get("layer") for r in bolt_out)))


if __name__ == "__main__":
    main()
