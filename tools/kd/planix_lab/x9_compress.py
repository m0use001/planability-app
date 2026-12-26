# -*- coding: utf-8 -*-
"""X9 超级压缩机 · 压缩管道原型（2026-12-18）。

**要回答的问题**：X9 验收表原写「0.5B 真机 prefill 0.4s/1k token → 256K ≈ 102s，
距 TTFT ≤60s 只差 2× → 压缩 ≥42% 即可达标」——但那只是**算术**，没有实测：
压缩到底能压多少？压完还记不记得住关键信息？两者怎么权衡？

本脚本给出这条曲线（**纯 CPU，不占 GPU**，用关键词检索当「内容稀疏」的廉价代理）：

  策略（可插拔）：
    sink    保留开头 N + 结尾 N（StreamingLLM 思路的最简版）
    window  只保留最近 W（滑窗）
    anchor  **内容寻址**：按关键词/实体命中把相关段落留下（对应 X9 的内容稀疏思想）
    anchor+sink  anchor 与 sink 合并（工程上更现实的组合）

  指标：
    compression  压缩率 = 1 - 保留token/原token
    retention    关键信息保留率（needle 段是否还在）
    proxy_ttft   按真机口径外推的 256K prefill 秒数（0.4s/1k，8 Elite NPU，Qwen3-0.6B）

用法:
  python x9_compress.py --length 16k
  python x9_compress.py --lengths 16k,32k --source corpus   # 真实语料
  python x9_compress.py --keep-ratio 0.2,0.3,0.5
产物: tmp/planixlab/eval_results/x9-compress.json
"""
from __future__ import annotations

import argparse
import json
import os
import re
import sys
import time
from pathlib import Path

os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")

LAB = Path(__file__).resolve().parent
ROOT = LAB.parent.parent.parent
sys.path.insert(0, str(LAB))
sys.path.insert(0, str(ROOT / "tools" / "model-eval"))

OUT_DIR = ROOT / "tmp" / "planixlab" / "eval_results"

# 真机口径（12-17 实测，8 Elite NPU · Qwen3-0.6B Q4_0）
PHONE_PREBILL_S_PER_1K = 0.40      # 每 1k token 的 prefill 秒数
TARGET_CTX = 256 * 1024            # X9 目标上下文
TTFT_BUDGET_S = 60                 # X9 验收：TTFT ≤ 60s
CHARS_PER_TOKEN = 4.63             # **每 token 多少字符**（12-18 11:15 用 qwen3-0.6b
                                  # tokenizer 实测 public_corpus 混合语料：8000 字 → 1728 tok
                                  # → 4.63 字符/token）。
                                  # ⚠️ 12-18 修正：旧值 0.75 被在两处用成**相反方向**
                                  #   （build_text 当「字符/token」乘、估算时当「token/字符」乘）
                                  #   → 标称 16k/32k 的档实际只有 2.7k/5.3k token，
                                  #     真机 nCtx=8192 根本装得下 → 压缩/截断都是人造口径。
                                  #   现在统一为「1 token = 4.63 字符」：
                                  #     字符 → token：chars / CHARS_PER_TOKEN
                                  #     token → 字符：tokens * CHARS_PER_TOKEN


def split_blocks(text, block_chars=400):
    """切成块（近似段落），保留原文顺序。"""
    return [text[i:i + block_chars] for i in range(0, len(text), block_chars)]


def score_block(block, keywords):
    """内容寻址打分：关键词命中 + 数字/实体密度。"""
    score = 0.0
    for kw in keywords:
        if kw and kw in block:
            score += 10.0
    score += 2.0 * len(re.findall(r"\d{3,}", block))
    score += 1.0 * len(re.findall(r"[A-Za-z]{4,}", block))
    return score


_EN_STOP = {
    "the", "and", "for", "are", "but", "not", "you", "all", "can", "had",
    "her", "was", "one", "our", "out", "with", "his", "they", "this",
    "that", "from", "have", "what", "when", "where", "which", "who",
    "how", "why", "only", "answer", "context", "please", "give", "list",
    "value", "values", "fact", "facts", "key", "in", "is", "of", "to",
    "a", "an", "it", "on", "at", "by", "or", "as", "be", "do", "if",
}


def query_terms(question):
    """12-19 自研：从**问题**自动抽查询词，不依赖答案串。

    动机：旧 anchor 把 needle 答案本身（青禾-731）当关键词 → 保留≈同义反复。
    真实 X9 场景：压缩时只知道用户问题/任务，不知道答案。
    中文段 → 字符 bigram（无分词依赖）；英文/数字 → 整词（>=3 字符）+ 去停用词
    （12-19 17:58 修：旧版对英文也切字符 bigram → 会产出 "th/he/in" 这种
    垃圾 bigram，命中大量无关块）。
    问题「上下文里的内部代号是什么？只回答代号。」的 bigram 含「内部/部代/代号」
    → 命中块「内部代号是「青禾-731」。」。
    """
    q = question or ""
    out = set()
    for run in re.findall(r"[\u4e00-\u9fff]+", q):
        for i in range(len(run) - 1):
            out.add(run[i:i + 2])
    for w in re.findall(r"[A-Za-z0-9_]{3,}", q):
        wl = w.lower()
        if wl not in _EN_STOP:
            out.add(wl)
    return out


def score_block_query(block, qterms):
    """查询感知打分：问题 bigram 命中数（+ 轻量数字密度打破平局）。"""
    bl = block.lower()
    hits = sum(1 for g in qterms if g in block or g in bl)
    return 3.0 * hits + 0.2 * len(re.findall(r"\d{3,}", block))


def compress(text, strategy, keep_ratio, sink_frac=0.1, keywords=(),
             block_chars=400):
    """返回 (压缩后文本, 保留块索引集合, 块总数)。

    12-19 新增 query / query+sink 策略：keywords 传问题 bigram（query_terms），
    评分走 score_block_query（查询感知）。见 query_terms 注释。
    """
    blocks = split_blocks(text, block_chars)
    n = len(blocks)
    keep_n = max(1, int(round(n * keep_ratio)))
    if strategy == "sink":
        s = max(1, int(n * sink_frac))
        idx = set(range(s)) | set(range(max(s, n - s), n))
    elif strategy == "window":
        idx = set(range(max(0, n - keep_n), n))
    elif strategy == "anchor":
        scored = [(score_block(b, keywords), i) for i, b in enumerate(blocks)]
        scored.sort(reverse=True)
        idx = {i for _sc, i in scored[:keep_n]}
    elif strategy == "query":
        scored = [(score_block_query(b, keywords), i) for i, b in enumerate(blocks)]
        scored.sort(reverse=True)
        idx = {i for _sc, i in scored[:keep_n]}
    elif strategy == "anchor+sink":
        s = max(1, int(n * sink_frac))
        idx = set(range(s)) | set(range(max(s, n - s), n))
        scored = [(score_block(b, keywords), i) for i, b in enumerate(blocks)]
        scored.sort(reverse=True)
        idx |= {i for _sc, i in scored[:keep_n]}
    elif strategy == "query+sink":
        s = max(1, int(n * sink_frac))
        idx = set(range(s)) | set(range(max(s, n - s), n))
        scored = [(score_block_query(b, keywords), i) for i, b in enumerate(blocks)]
        scored.sort(reverse=True)
        idx |= {i for _sc, i in scored[:keep_n]}
    else:
        raise ValueError(strategy)
    kept = [blocks[i] for i in sorted(idx)]
    return "\n".join(kept), idx, n


def build_text_multi(length, source, needles):
    """构造上下文并埋入**多个**关键事实（默认都在 55% 附近，按序错开）。

    真实 agent 上下文里关键信息不止一处（文件名、ID、金额、时间…），
    保真度量应是「保留率」而非「在/不在」。
    """
    mult = {"k": 1024, "m": 1024 * 1024}.get(length[-1].lower(), 1024)
    target_chars = int(float(length[:-1]) * mult * CHARS_PER_TOKEN)
    if source == "corpus":
        corpus = ROOT / "tmp" / "kd" / "public_corpus.jsonl"
        parts = []
        total = 0
        with corpus.open("rb") as f:
            for line in f:
                if total >= target_chars:
                    break
                try:
                    r = json.loads(line.decode("utf-8"))
                except (ValueError, UnicodeDecodeError):
                    continue
                for m in r.get("messages") or []:
                    c = m.get("content")
                    if isinstance(c, str) and c:
                        parts.append(c)
                        total += len(c)
                        if total >= target_chars:
                            break
        text = "\n".join(parts)[:target_chars]
    else:
        seed = ("这是一段用于测量长上下文性能的确定性填充文本。"
                "模型需要从中检索关键信息并回答问题。")
        text = (seed * (target_chars // len(seed) + 1))[:target_chars]
    # 多个 needle 依次埋在 40%~70% 之间
    if not needles:
        needles = [""]
    step = (0.70 - 0.40) / max(1, len(needles))
    for i, nd in enumerate(needles):
        pos = int(len(text) * (0.40 + step * i))
        line = f"\n关键事实 {i+1}：{nd}\n"
        text = text[:pos] + line + text[pos:]
    return text


def build_text(length, source, needle):
    """构造上下文：synthetic=重复 filler；corpus=真实 public_corpus 文本
    （更接近真实 agent 上下文：聊天/工具输出混排）。needle 埋在 55%。"""
    mult = {"k": 1024, "m": 1024 * 1024}.get(length[-1].lower(), 1024)
    target_chars = int(float(length[:-1]) * mult * CHARS_PER_TOKEN)
    if source == "corpus":
        corpus = ROOT / "tmp" / "kd" / "public_corpus.jsonl"
        parts = []
        total = 0
        with corpus.open("rb") as f:
            for line in f:
                if total >= target_chars:
                    break
                try:
                    r = json.loads(line.decode("utf-8"))
                except (ValueError, UnicodeDecodeError):
                    continue
                for m in r.get("messages") or []:
                    c = m.get("content")
                    if isinstance(c, str) and c:
                        parts.append(c)
                        total += len(c)
                        if total >= target_chars:
                            break
        text = "\n".join(parts)[:target_chars]
    else:
        seed = ("这是一段用于测量长上下文性能的确定性填充文本。"
                "模型需要从中检索关键信息并回答问题。")
        text = (seed * (target_chars // len(seed) + 1))[:target_chars]
    # 12-18 修正 needle 埋点：对照组是「截断到 nCtx」，保留的是**尾部**窗口
    # （16k 档：全文 16405 tok，手机 nCtx 8192 → 保留最后 50% = 后 6144 字）。
    # needle 埋在 55% 或 65% 都**落在保留区** → 对照组也答对 → 永远测不出
    # 「压缩换来的保真增益」。必须埋到**前 50% 以外**（35% ≈ 4306 字，
    # 落在被丢掉的前半段）→ 对照组答不出，压缩组答对，增益才可测。
    pos = int(len(text) * 0.35)
    needle_line = f"\n内部代号是「{needle}」。\n"
    return text[:pos] + needle_line + text[pos:]


def run_one(text, length, strategies, ratios, keywords, args):
    rows = []
    for strategy in strategies:
        for kr in ratios:
            t0 = time.time()
            kept, idx, nblk = compress(text, strategy, kr, keywords=keywords)
            kept_tokens = len(kept) / CHARS_PER_TOKEN
            orig_tokens = len(text) / CHARS_PER_TOKEN
            comp = 1 - kept_tokens / max(1.0, orig_tokens)
            needles = [x for x in (getattr(args, "needles", "") or "").split("|")
                       if x.strip()] or [args.needle]
            hit = [x for x in needles if x in kept]
            retained = len(hit) / len(needles)
            scaled = TARGET_CTX * (kept_tokens / max(1.0, orig_tokens))
            ttft = scaled / 1024 * PHONE_PREBILL_S_PER_1K
            rows.append({
                "length": length, "strategy": strategy, "keep_ratio": kr,
                "blocks": nblk, "blocks_kept": len(idx),
                "orig_tokens_est": int(orig_tokens),
                "kept_tokens_est": int(kept_tokens),
                "compression": round(comp, 4),
                "needle_retained": round(retained, 4),
                "needles_total": len(needles),
                "needles_hit": len(hit),
                "scaled_256k_tokens": int(scaled),
                "proxy_ttft_256k_s": round(ttft, 1),
                "ttft_within_budget": ttft <= TTFT_BUDGET_S,
                "elapsed_s": round(time.time() - t0, 3),
            })
            print(f"[x9] {length:>5s} {strategy:12s} keep={kr:.2f} → "
                  f"压缩 {comp*100:5.1f}% needle保留={retained:.0%}"
                  f"外推256K prefill={ttft:6.1f}s "
                  f"{'✓达标' if ttft <= TTFT_BUDGET_S else '✗超预算'}", flush=True)
    return rows


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--length", default="16k", help="原上下文长度档（token 估计）")
    ap.add_argument("--lengths", default="", help="多档逗号分隔（覆盖 --length）")
    ap.add_argument("--source", default="synthetic",
                    choices=["synthetic", "corpus"],
                    help="synthetic=重复 filler；corpus=真实 public_corpus 文本"
                         "（更接近真实 agent 上下文：聊天/工具输出混排）")
    ap.add_argument("--keep-ratio", default="0.3,0.5,0.7",
                    help="逗号分隔的保留比例")
    ap.add_argument("--strategies", default="sink,window,anchor,anchor+sink")
    ap.add_argument("--needle", default="青禾-731", help="关键信息串")
    ap.add_argument("--needles", default="",
                    help="多个关键事实，用 | 分隔（如 '青禾-731|合同编号ZX-8823|金额 12,400'）；"
                         "保真改为**保留率**")
    ap.add_argument("--keywords", default="青禾,731")
    ap.add_argument("--out", default="")
    args = ap.parse_args()

    keywords = [k for k in args.keywords.split(",") if k]
    strategies = [s.strip() for s in args.strategies.split(",") if s.strip()]
    ratios = [float(x) for x in args.keep_ratio.split(",") if x.strip()]
    lengths = [x.strip() for x in args.lengths.split(",") if x.strip()] or [args.length]

    rows = []
    _needles = [x.strip() for x in args.needles.split("|") if x.strip()]         or [args.needle]
    for _L in lengths:
        text = build_text_multi(_L, args.source, _needles)
        rows.extend(run_one(text, _L, strategies, ratios, keywords, args))

    res = {"created": time.strftime("%Y-%m-%dT%H:%M:%S"),
           "source": args.source, "needle": args.needle,
           "phone_prefill_s_per_1k": PHONE_PREBILL_S_PER_1K,
           "target_ctx": TARGET_CTX, "ttft_budget_s": TTFT_BUDGET_S,
           "rows": rows}
    out = Path(args.out) if args.out else (OUT_DIR / "x9-compress.json")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] -> {out}", flush=True)


if __name__ == "__main__":
    main()
