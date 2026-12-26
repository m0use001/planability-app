# -*- coding: utf-8 -*-
"""RULER 式聚合长上下文探针骨架（13 任务，2026-12-17）。

用途：超长上下文「不糊涂」不只是单 needle——本模块合成 13 个确定性任务，
覆盖 RULER 的几类聚合形态（在中文/小模型上做了可判定简化）：
  1-3  NIAH 单针（中/浅/深三处）
  4-7  多键 / 多值 / 多查询
  8-9  变量追踪（算术链 / 卡片搬运）
  10-11 词频计数（聚合类）
  12-13 短文 QA（单跳 / 两跳）

每个任务给固定 filler（重复句库）+ 埋入事实 + 问题；判分用 tools/model-eval/grader.py
的 checks（contains_all / regex）。长度档与 tools/model-eval/cases-needle*.json 对齐：
  8k=8000 chars · 16k=16000 · 32k=43000 · 64k=87000 · 128k=173000 · 256k=347000
（≈0.738 token/字，所以 128k≈173000 字、256k≈347000 字）

注意：这是**实验室级骨架**，不是 RULER 原版（原版用英文/真实语料/复杂聚合），
用于同底座变体之间的相对比较；不对外宣称是 RULER 分数。
"""
from __future__ import annotations

import random

# target_chars 口径与 cases-needle*.json 对齐
LEN_CHARS = {"8k": 8000, "16k": 16000, "32k": 43000, "64k": 87000,
             "128k": 173000, "256k": 347000}

_BANK = [
    "春风拂过田野，远处的山峦在薄雾里显得格外安静。",
    "团队每天早上九点同步进度，遇到阻塞就写进共享文档。",
    "服务器日志显示夜间流量平稳，偶有小幅波动无需处理。",
    "仓库管理员按批次清点库存，把异常项登记在纸质台账上。",
    "研究笔记里记录了三组对照实验，结论需要等长跑结果再定。",
    "傍晚的城市亮起路灯，街道两侧的店铺陆续打烊。",
    "值班表按照周次循环排班，节假日另行通知调整。",
    "会议纪要会存入项目目录，标题统一采用日期加主题。",
]


def _seed_int(text: str) -> int:
    return int.from_bytes(text.encode("utf-8")[:8].ljust(8, b"\0"), "big") % (2**31)


def _filler(target_chars: int, seed: int) -> str:
    rnd = random.Random(seed)
    parts, total = [], 0
    while total < target_chars:
        s = _BANK[rnd.randrange(len(_BANK))]
        parts.append(s)
        total += len(s)
    return "".join(parts)[:target_chars]


def _compose(target_chars: int, placements, seed: int, question: str) -> str:
    """filler 长度 target_chars；在 frac 位置插入片段，末尾接问题。"""
    text = _filler(target_chars, seed)
    ins = sorted(((int(len(text) * f), s) for f, s in placements),
                 key=lambda x: x[0])
    out, pos = [], 0
    for at, s in ins:
        at = max(pos, min(at, len(text)))
        out.append(text[pos:at])
        out.append("\n" + s + "\n")
        pos = at
    out.append(text[pos:])
    return "".join(out) + "\n\n" + question


def _num(n: int):
    return {"type": "regex", "pattern": rf"(?<![0-9]){n}(?![0-9])"}


def _all(*xs):
    return [{"type": "contains_all", "all": list(xs)}]


def _make_task(name: str, target_chars: int, seed: int):
    """返回 (prompt, checks, max_tokens)。确定性（同 name/len 永远同题）。"""
    base = seed
    if name == "niah_single":
        p = _compose(target_chars, [(0.55, "内部代号是「青禾-731」。")], base,
                     "根据上面的材料，本项目的内部代号是什么？只回答代号。")
        return p, _all("青禾-731"), 32
    if name == "niah_single_early":
        p = _compose(target_chars, [(0.30, "会议密码统一为「晨星-42」。")], base + 1,
                     "根据上面的材料，会议密码是什么？只回答密码。")
        return p, _all("晨星-42"), 32
    if name == "niah_single_deep":
        p = _compose(target_chars, [(0.80, "归档编号是「北岸-908」。")], base + 2,
                     "根据上面的材料，归档编号是什么？只回答编号。")
        return p, _all("北岸-908"), 32
    if name == "multikey":
        pl = [(0.20, "A 组负责人是赵岚。"), (0.50, "B 组负责人是钱峰。"),
              (0.80, "C 组负责人是孙禾。")]
        p = _compose(target_chars, pl, base + 3,
                     "B 组的负责人是谁？只回答姓名。")
        return p, _all("钱峰"), 32
    if name == "multikey_versions":
        pl = [(0.25, "版本 1 的发布日期是 3 月 4 日。"),
              (0.55, "版本 2 的发布日期是 6 月 7 日。"),
              (0.85, "版本 3 的发布日期是 9 月 10 日。")]
        p = _compose(target_chars, pl, base + 4,
                     "版本 2 的发布日期是哪天？只回答日期。")
        return p, _all("6 月 7 日"), 32
    if name == "multivalue":
        p = _compose(target_chars,
                     [(0.45, "供应商名单依次是：华东甲厂、华南乙厂、西南丙厂。")],
                     base + 5,
                     "供应商名单里的第二家是谁？只回答名称。")
        return p, _all("乙厂"), 32
    if name == "multiquery":
        pl = [(0.35, "周一值班的是王敏。"), (0.75, "周五值班的是陈川。")]
        p = _compose(target_chars, pl, base + 6,
                     "周一和周五值班的人分别是谁？按顺序只回答两个名字。")
        return p, _all("王敏", "陈川"), 48
    if name == "vt_chain":
        p = _compose(target_chars,
                     [(0.50, "计算规则：x=3；y=x+4；z=y×2；w=z−5。")],
                     base + 7,
                     "按材料中的计算规则，w 等于多少？只回答数字。")
        return p, [_num(9)], 32
    if name == "vt_cards":
        p = _compose(target_chars,
                     [(0.50, "甲盒开始有 4 张卡，乙盒开始有 7 张卡。第一步从甲盒拿 "
                             "2 张放进乙盒；第二步从乙盒拿 3 张放进甲盒。")],
                     base + 8,
                     "两步之后甲盒有多少张卡？只回答数字。")
        return p, [_num(5)], 32
    if name == "count_word":
        pl = [(0.12 + i * 0.09, "备注标记：枫叶。") for i in range(8)]
        p = _compose(target_chars, pl, base + 9,
                     "「枫叶」这个标记在材料中出现了几次？只回答数字。")
        return p, [_num(8)], 32
    if name == "count_word2":
        pl = [(0.15 + i * 0.14, "巡检记录：银杏。") for i in range(5)]
        p = _compose(target_chars, pl, base + 10,
                     "「银杏」这个标记在材料中出现了几次？只回答数字。")
        return p, [_num(5)], 32
    if name == "qa_single":
        p = _compose(target_chars,
                     [(0.60, "项目周会定在周三上午十点，地点是 302 会议室，"
                             "主持人是林工。")],
                     base + 11,
                     "根据材料，项目周会的地点和主持人分别是什么？简短回答。")
        return p, _all("302", "林工"), 48
    if name == "qa_twohop":
        pl = [(0.25, "订单编号 D-77 的客户是星河公司，金额 12 万。"),
              (0.70, "订单编号 D-77 的交付日是 11 月 20 日。")]
        p = _compose(target_chars, pl, base + 12,
                     "订单 D-77 的客户和交付日分别是什么？简短回答。")
        return p, _all("星河", "11 月 20 日"), 48
    raise ValueError(f"未知聚合任务 {name}")


TASKS = ["niah_single", "niah_single_early", "niah_single_deep",
         "multikey", "multikey_versions", "multivalue", "multiquery",
         "vt_chain", "vt_cards", "count_word", "count_word2",
         "qa_single", "qa_twohop"]


def build_aggregate_cases(lengths):
    """按长度档生成 13 任务清单（每档 13 条，共 len(lengths)×13 条）。"""
    out = []
    for L in lengths:
        if L not in LEN_CHARS:
            continue
        tc = LEN_CHARS[L]
        for i, name in enumerate(TASKS):
            seed = _seed_int(f"{name}:{L}")
            prompt, checks, max_tokens = _make_task(name, tc, seed)
            out.append({
                "id": f"agg_{name}_{L}",
                "family": "aggregate",
                "task": name,
                "length": L,
                "prompt": prompt,
                "max_tokens": max_tokens,
                "checks": checks,
            })
    return out
