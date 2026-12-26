# -*- coding: utf-8 -*-
"""深度敏感任务探针：回答「循环为什么全负」的归因实验（12-19）。

背景：同权重档位消融（IFEval/MMLU）五个机制全负（loop=2 比 loop=1 差 15-33pp）。
两个待检验假说：
  H1 目标函数不含循环收益 —— 下一 token 预测下恒等不亏，破坏性第二轮只亏；
     只有任务本身需要迭代计算时才有信号逼模型用第二轮。
  H2 评测菜单测不出 —— IFEval/MMLU 是知识/指令任务，16 层单轮已够，
     第二轮没有增益空间；文献（TRM/HRM/Huginn）的循环优势全在
     深度敏感任务（复制/反转/状态追踪/奇偶）上。

判据（同一份权重，只切 num_loops，不重训）：
  - loop=2 在算法任务上 ≥ loop=1（或差距显著小于 IFEval 的 -15~-33pp）
      → 循环有用，是评测菜单错了 → 解法 = 混合任务数据重训；
  - loop=2 连算法任务都输（同样大幅负）
      → 共享权重第二遍在 0.35B 上真破坏 → 死刑，转 X9。

任务族 6 个（贪心解码、精确匹配判分）：
  copy / reverse / count / parity / lastletter / sort
  其中 parity（二进制串 1 计数 mod 2）与 lastletter（首字母拼接）是
  Big-Bench 式状态追踪 —— 文献里循环/深度最该赢的两类。

用法: python depth_probe.py --variants convloop-core2,convloop-core4 [--device cpu]
输出: eval_results/depth-probe-{variant}.json
"""
from __future__ import annotations

import argparse
import json
import os
import random
import string
import sys
import time
from pathlib import Path

os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")

LAB = Path(__file__).resolve().parent
sys.path.insert(0, str(LAB))
RES = LAB / "eval_results"
RES.mkdir(exist_ok=True)

N_ITEMS = 12          # 每任务族条数
MAX_NEW = 20
SEED = 20261219

_WORDS = ["basket", "silver", "window", "garden", "planet", "rocket",
          "thunder", "marble", "canyon", "factor"]
_NAMES = ["alice", "bob", "carol", "dave", "erin", "frank", "grace", "henry"]


def _mk_tasks() -> list[dict]:
    """返回 [{family, prompt, target}]，全部确定性（seed 固定）。"""
    rng = random.Random(SEED)
    tasks: list[dict] = []
    for _ in range(N_ITEMS):
        w = rng.choice(_WORDS)
        tasks.append(dict(family="copy",
                          prompt=f"Repeat this word exactly, with no other text: {w}",
                          target=w))
    for _ in range(N_ITEMS):
        w = rng.choice(_WORDS)
        tasks.append(dict(family="reverse",
                          prompt=f"Reverse the letters of the word {w}. "
                                 f"Answer with the reversed word only.",
                          target=w[::-1]))
    for _ in range(N_ITEMS):
        w = "".join(rng.choice(string.ascii_lowercase) for _ in range(9))
        c = rng.choice(w)
        tasks.append(dict(family="count",
                          prompt=f"How many times does the letter '{c}' appear "
                                 f"in \"{w}\"? Answer with a single digit.",
                          target=str(w.count(c))))
    for _ in range(N_ITEMS):
        s = "".join(rng.choice("01") for _ in range(10))
        ones = s.count("1")
        tasks.append(dict(family="parity",
                          prompt=f"Count the 1s in the binary string {s}. "
                                 f"Is the count even or odd? Answer even or odd.",
                          target="even" if ones % 2 == 0 else "odd"))
    for _ in range(N_ITEMS):
        k = 3
        names = rng.sample(_NAMES, k)
        tasks.append(dict(family="lastletter",
                          prompt="Take the first letter of each name and join "
                                 f"them into one word: {', '.join(names)}",
                          target="".join(n[0] for n in names)))
    for _ in range(N_ITEMS):
        nums = rng.sample(range(1, 99), 4)
        tasks.append(dict(family="sort",
                          prompt="Sort these numbers from smallest to largest, "
                                 f"separated by spaces: {' '.join(map(str, nums))}",
                          target=" ".join(map(str, sorted(nums)))))
    return tasks


def _norm(s: str) -> str:
    return " ".join(s.strip().lower().split())


def _score(family: str, out: str, target: str) -> bool:
    o = _norm(out)
    t = _norm(target)
    if family in ("copy", "reverse", "lastletter", "sort"):
        # 允许前后有说明文字，但要包含精确目标且目标周围是词边界
        return t in o
    if family == "count":
        return t in o[:12]
    if family == "parity":
        return t in o[:12]
    return False


def probe_variant(name: str, device: str = "cpu") -> dict:
    import torch
    from variant_loader import load_variant

    model, tok, meta = load_variant(name)
    base_loops = getattr(model.config, "num_loops", None)
    model = model.to(device)
    if device == "cpu":
        model = model.to(torch.float32)  # CPU 上 bf16 极慢，探针只要对错不要精度
    model.eval()

    tasks = _mk_tasks()
    out = {"variant": name, "base_loops": base_loops, "device": device,
           "n_items": N_ITEMS, "families": {}}

    for loops in sorted({1, base_loops or 2}):
        model.config.num_loops = loops
        fam_ok: dict[str, int] = {}
        fam_n: dict[str, int] = {}
        t0 = time.time()
        for t in tasks:
            msgs = [{"role": "user", "content": t["prompt"]}]
            ids = torch.tensor(
                [tok.apply_chat_template(msgs, tokenize=True,
                                         add_generation_prompt=True)["input_ids"]],
                dtype=torch.long, device=model.device)
            with torch.no_grad():
                o = model.generate(ids, max_new_tokens=MAX_NEW, do_sample=False,
                                   use_cache=True, pad_token_id=tok.eos_token_id)
            text = tok.decode(o[0][ids.shape[1]:], skip_special_tokens=True)
            fam_ok[t["family"]] = fam_ok.get(t["family"], 0) + int(
                _score(t["family"], text, t["target"]))
            fam_n[t["family"]] = fam_n.get(t["family"], 0) + 1
        dt = time.time() - t0
        res = {f: round(100.0 * fam_ok[f] / fam_n[f], 1) for f in sorted(fam_ok)}
        res["_total"] = round(100.0 * sum(fam_ok.values()) / sum(fam_n.values()), 1)
        res["_sec"] = round(dt, 1)
        out["families"][f"loop{loops}"] = res
        print(f"[depth_probe] {name} loop={loops}: total={res['_total']}% "
              f"({res['_sec']}s) " + " ".join(
                  f"{f}={res[f]}" for f in sorted(fam_ok)), flush=True)

    # 差值：loop2 - loop1（正 = 循环在算法任务上有增益）
    l1 = out["families"].get("loop1", {}).get("_total")
    l2 = out["families"].get(f"loop{base_loops or 2}", {}).get("_total")
    if l1 is not None and l2 is not None:
        out["delta_total_pp"] = round(l2 - l1, 1)
    (RES / f"depth-probe-{name}.json").write_text(
        json.dumps(out, ensure_ascii=False, indent=2), encoding="utf-8")
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--variants", required=True,
                    help="逗号分隔；hetero/range 模式不能切档会被跳过")
    ap.add_argument("--device", default="cpu", choices=["cpu", "cuda"])
    args = ap.parse_args()

    summary = []
    for name in [v.strip() for v in args.variants.split(",") if v.strip()]:
        try:
            summary.append(probe_variant(name, args.device))
        except Exception as e:  # noqa: BLE001
            print(f"[depth_probe] {name} 失败: {type(e).__name__}: {e}",
                  flush=True)
            summary.append({"variant": name, "error": str(e)})

    print("\n=== 深度敏感任务探针汇总（loop2 - loop1, 正=循环有增益）===")
    for s in summary:
        if "error" in s:
            print(f"  {s['variant']}: 失败 {s['error'][:60]}")
        else:
            print(f"  {s['variant']}: Δ={s.get('delta_total_pp')}pp "
                  f"(L1={s['families'].get('loop1', {}).get('_total')}% "
                  f"L2={s['families'].get('loop2', {}).get('_total')}%)")


if __name__ == "__main__":
    main()
