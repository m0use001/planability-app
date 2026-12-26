# -*- coding: utf-8 -*-
"""生成深度敏感任务合成语料（12-19 自研，配合「混合数据重训」候选）。

动机（归因诊断二 round2_help）：当前 chat 语料下第二轮 39% token 正功但伤害
集中在最难 token；深度任务探针又显示循环破坏在算法任务上消失。假说：给
第二轮一个「不重算就赢不了」的梯度源（混合深度敏感任务）可能让循环真正被
使用而不伤底座。

输出 messages 格式 jsonl（与 public_corpus.jsonl 同构），供 planix_train
`--extra-corpus` 混入训练。

任务族与 depth_probe.py 对齐（6 族）+ 加长版（更长序列、更难）：
  copy / reverse / count / parity / lastletter / sort
合成答案用「简短说明 + 答案」自然语言片段，带少量思维步骤（有助模型学到
「需要多步处理」的模式，模拟真实任务）。

用法: python make_depth_corpus.py --out tmp/planixlab/depth_synth.jsonl --n 8000
"""
from __future__ import annotations

import argparse
import json
import random
import string
from pathlib import Path

_WORDS = ["basket", "silver", "window", "garden", "planet", "rocket",
          "thunder", "marble", "canyon", "factor", "bridge", "candle",
          "forest", "harbor", "island", "jacket"]
_NAMES = ["alice", "bob", "carol", "dave", "erin", "frank", "grace", "henry",
          "irene", "jack", "karen", "liam"]


def _one(rng: random.Random) -> dict:
    fam = rng.choice(["copy", "reverse", "count", "parity", "lastletter",
                      "sort", "add2", "sort5"])
    if fam == "copy":
        w = rng.choice(_WORDS)
        q = f"Repeat this word exactly, with no other text: {w}"
        a = f"The word is {w}. Answer: {w}"
    elif fam == "reverse":
        w = rng.choice(_WORDS)
        q = f"Reverse the letters of the word {w}. Answer with the reversed word only."
        a = f"Reversing \"{w}\" letter by letter gives {w[::-1]}. Answer: {w[::-1]}"
    elif fam == "count":
        n = rng.randint(7, 12)
        w = "".join(rng.choice(string.ascii_lowercase) for _ in range(n))
        c = rng.choice(w)
        q = (f"How many times does the letter '{c}' appear in \"{w}\"? "
             f"Answer with a single digit.")
        a = f"Scanning \"{w}\" for '{c}': it appears {w.count(c)} times. Answer: {w.count(c)}"
    elif fam == "parity":
        n = rng.randint(8, 14)
        s = "".join(rng.choice("01") for _ in range(n))
        ones = s.count("1")
        word = "even" if ones % 2 == 0 else "odd"
        q = (f"Count the 1s in the binary string {s}. Is the count even or odd? "
             f"Answer even or odd.")
        a = f"The binary string {s} contains {ones} ones. {ones} is {word}. Answer: {word}"
    elif fam == "lastletter":
        k = rng.randint(3, 5)
        names = rng.sample(_NAMES, k)
        tgt = "".join(x[0] for x in names)
        q = ("Take the first letter of each name and join them into one word: "
             + ", ".join(names))
        a = ("First letters: " + ", ".join(f"{x[0]} ({x})" for x in names)
             + f". Joined: {tgt}. Answer: {tgt}")
    elif fam == "sort":
        nums = rng.sample(range(1, 99), 4)
        tgt = " ".join(map(str, sorted(nums)))
        q = ("Sort these numbers from smallest to largest, separated by spaces: "
             + " ".join(map(str, nums)))
        a = f"Sorted: {tgt}. Answer: {tgt}"
    elif fam == "sort5":
        nums = rng.sample(range(1, 99), 5)
        tgt = " ".join(map(str, sorted(nums)))
        q = ("Sort these five numbers from smallest to largest, separated by "
             "spaces: " + " ".join(map(str, nums)))
        a = f"Sorted: {tgt}. Answer: {tgt}"
    else:  # add2：两步算术
        a1, a2, a3 = (rng.randint(2, 19) for _ in range(3))
        tgt = a1 + a2 * a3
        q = (f"Compute {a1} + {a2} * {a3}. First multiply, then add. "
             f"Answer with the number only.")
        a = f"{a2} * {a3} = {a2*a3}, then {a1} + {a2*a3} = {tgt}. Answer: {tgt}"
    return {"messages": [
        {"role": "user", "content": q},
        {"role": "assistant", "content": a},
    ], "source": "depth_synth"}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument("--n", type=int, default=8000)
    ap.add_argument("--seed", type=int, default=20261219)
    args = ap.parse_args()
    rng = random.Random(args.seed)
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    with out.open("w", encoding="utf-8") as f:
        for _ in range(args.n):
            f.write(json.dumps(_one(rng), ensure_ascii=False) + "\n")
    print(f"[depth_synth] wrote {args.n} docs -> {out}")


if __name__ == "__main__":
    main()
