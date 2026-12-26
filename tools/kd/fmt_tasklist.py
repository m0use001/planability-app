# -*- coding: utf-8 -*-
"""生成「格式服从层」题表（多老师共用同一批题面 → 老师 A/B 干净对照）。

每条 = 一个 instruction 题面 + 一条显式格式约束；约束类型按序轮转，
题面之间不重复（一条种子只出一道题），保证两个老师拿到**逐字相同**的题。

用法:
  python tools/kd/fmt_tasklist.py --out tmp/kd/fmt_tasks_300.jsonl --count 300
"""
import argparse
import json
import random
import sys
from pathlib import Path

ROOT = Path(r"D:\◆\Planability")
KD = ROOT / "tools" / "kd"

CONSTRAINTS = [
    ("no_md", "请用纯文本自然段回答，不要使用任何 Markdown 标记（不要加粗、不要标题、不要列表、不要代码块）。"),
    ("two_para", "请分成恰好两段纯文本回答；不要使用列表或小标题。"),
    ("short60", "请用不超过 60 个字的纯文本回答，不要用列表。"),
    ("enum3", "请用 1. 2. 3. 编号列出三个要点，每点一行、一句话。"),
]
BAD_KW = ("要点", "列表", "分点", "编号", "表格", "标题", "清单", "段落",
          "字数", "字以内", "不少于", "步骤", "格式", "markdown", "Markdown",
          # 12-15 收紧：题面自带"一句话/三句话/展开/分行/不要用…"等格式要求时，
          # 与追加的【格式要求】会打架 → 两个老师都被判不合格而丢弃（同题对照仍公平，
          # 但样本白丢），所以这类题一律排除。
          "一句话", "两句", "三句", "展开", "分行", "至少", "最多", "不超过",
          "不要用", "不要加", "加粗", "标点", "列表项")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="tmp/kd/fmt_tasks_300.jsonl")
    ap.add_argument("--count", type=int, default=300)
    ap.add_argument("--seed", type=int, default=7)
    args = ap.parse_args()

    seeds = []
    for line in (KD / "seeds.jsonl").read_text(encoding="utf-8").splitlines():
        if not line.strip():
            continue
        r = json.loads(line)
        p = r.get("prompt", "")
        if r.get("kind") != "instruction" or not (15 <= len(p) <= 120):
            continue
        if any(k in p for k in BAD_KW):
            continue
        seeds.append(r)
    rng = random.Random(args.seed)
    rng.shuffle(seeds)
    seeds = seeds[:args.count]
    if len(seeds) < args.count:
        raise SystemExit(f"可用种子不足：{len(seeds)} < {args.count}")

    out = ROOT / args.out if not Path(args.out).is_absolute() else Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    with out.open("w", encoding="utf-8") as fh:
        for i, s in enumerate(seeds):
            cname, ctext = CONSTRAINTS[i % len(CONSTRAINTS)]
            fh.write(json.dumps({
                "id": f"ft-{s['id']}",
                "seed_id": s["id"],
                "constraint": cname,
                "prompt": s["prompt"] + "\n\n【格式要求】" + ctext,
            }, ensure_ascii=False) + "\n")
    print(f"[tasks] wrote {len(seeds)} tasks -> {out}")
    print("[tasks] constraints:", {c: sum(1 for i in range(len(seeds))
                                     if c == CONSTRAINTS[i % 4][0])
                                  for c, _ in CONSTRAINTS})


if __name__ == "__main__":
    main()
