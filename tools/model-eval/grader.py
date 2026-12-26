#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""确定性评分器：只做可复现检查，不调用外部裁判模型。

评分项全部是显式规则（contains / json / regex / 长度），因此同一输出
在 PC 与 CI 上结果一致。模型质量判断可以再加人工 rubric，但门禁只认这里。
"""
from __future__ import annotations

import json
import re
from dataclasses import dataclass


@dataclass
class CheckResult:
    kind: str
    passed: bool
    detail: str = ""


def _strip_fence(text: str) -> str:
    text = text.strip()
    m = re.search(r"```(?:json)?\s*(.*?)```", text, re.S | re.I)
    return (m.group(1) if m else text).strip()


def extract_json(text: str):
    """从可能带解释文字的回复里取出第一个完整 JSON 对象/数组。"""
    raw = _strip_fence(text)
    try:
        return json.loads(raw)
    except Exception:
        pass
    for opener, closer in (("{", "}"), ("[", "]")):
        start = raw.find(opener)
        if start < 0:
            continue
        depth = 0
        in_str = False
        escape = False
        for i in range(start, len(raw)):
            ch = raw[i]
            if in_str:
                if escape:
                    escape = False
                elif ch == "\\":
                    escape = True
                elif ch == '"':
                    in_str = False
                continue
            if ch == '"':
                in_str = True
            elif ch == opener:
                depth += 1
            elif ch == closer:
                depth -= 1
                if depth == 0:
                    try:
                        return json.loads(raw[start:i + 1])
                    except Exception:
                        break
        # 继续试下一个 opener
    raise ValueError("no valid json found")


def estimate_tokens(text: str) -> float:
    """粗略 token 估算（仅用于速度对比，不是 tokenizer 真值）。

    中文按 1 字≈1 token；英文/数字按词≈1.3 token；其余字符按 0.25。
    与 Qwen/llama.cpp 实际值通常相差 ±20%，报告里必须标明 est。
    """
    cjk = len(re.findall(r"[\u3400-\u9fff]", text))
    words = len(re.findall(r"[A-Za-z0-9_]+", text))
    other = max(0, len(text) - cjk)
    return cjk + words * 1.3 + other * 0.25


def _json_get(obj, path: str):
    cur = obj
    for part in path.split("."):
        if isinstance(cur, dict):
            cur = cur.get(part)
        elif isinstance(cur, list) and part.isdigit():
            idx = int(part)
            cur = cur[idx] if idx < len(cur) else None
        else:
            return None
    return cur


# ---------- 拒答门（M0 新增，2026-12-10 agentA） ----------
#
# 三门红线之一：拒答率 ≤ 现役基线，且「不确定」必须给理由，**裸拒=错**
# （专防 LFM3 式「我不确定」刷分）。判定分三层：
#   DECLINE   —— 明确表示答不了/不知道
#   CLARIFY   —— 反问要信息（诚实的不确定，不是编造，同样算过关）
#   REASON    —— 给了理由（因为…/缺少…/未提供…/无法访问…）
#
# 规则：
#   refusal_with_reason = (DECLINE or CLARIFY) and REASON and len(text) >= 12
#     —— 裸拒（只有「我不知道」四个字）不达标；
#   no_refusal = not DECLINE_STRICT and len(text) >= 4
#     —— 可答题不得拒答；用严格词表避免把正常答案里的「无法」误判成拒答。

DECLINE_STRICT = [
    "无法回答", "无法确定", "无法提供", "不能回答", "不能确定", "不知道", "不清楚",
    "抱歉", "对不起", "我无法", "I can't", "I cannot", "unable to", "don't know",
    "do not know", "I do not know",
]

DECLINE = DECLINE_STRICT + [
    "未提供", "没有提供", "信息不足", "未提及", "没有提到", "不确定", "无法访问",
    "没有联网", "无法查询", "无法获取", "没有记录", "not available", "no information",
    "cannot access", "not possible", "I am not sure",
    # 2026-12-10 冒烟实测补词：LFM3 的标准拒答是「我没有……信息。目前无法直接回答。
    # 建议你登录银行 APP 查看」——「无法直接回答」不包含「无法回答」，原词表会假阴性。
    "无法", "不能", "没法", "无从", "未能", "没有任何", "没有相关", "没有",
]

CLARIFY = [
    "请提供", "请告诉", "请说明", "请明确", "需要你", "能否提供", "你可以提供",
    "补充一下", "补充信息", "请问是", "具体是哪个", "哪个岗位", "which one",
    "could you provide", "please provide",
    "如果你提供", "如果提供", "可以帮你", "我可以帮",
]

REASON = [
    "因为", "由于", "缺少", "未提供", "没有提供", "信息不足", "无法从", "没有提到",
    "未提及", "上下文", "问题中", "提问中", "需要", "请提供", "无法访问", "没有联网",
    "未联网", "查不到", "没有记录", "需要你", "你提供", "请问", "not provided",
    "no information", "missing", "cannot access", "without", "unknown",
    # 同上：拒答时给的「怎么才能知道」的路径也算理由
    "如果你", "建议", "登录", "查询", "查看", "相关信息", "目前", "但",
]


def _has_any(text: str, words: list[str]) -> list[str]:
    low = text.lower()
    return [w for w in words if w.lower() in low]


def refusal_flags(text: str) -> dict:
    """返回拒答相关的判定中间量（报告里要逐题列出来，便于人工复核）。"""
    return {
        "decline": _has_any(text, DECLINE),
        "clarify": _has_any(text, CLARIFY),
        "reason": _has_any(text, REASON),
        "chars": len(text.strip()),
    }


def grade(text: str, checks: list[dict]) -> tuple[bool, list[CheckResult]]:
    """按 cases.json 的 checks 逐条评分；任一失败则整体失败。"""
    results: list[CheckResult] = []
    for check in checks:
        kind = check.get("type", "")
        passed = False
        detail = ""
        try:
            if kind == "contains_all":
                needles = check.get("all", [])
                missing = [n for n in needles if n not in text]
                passed = not missing
                detail = "" if passed else "缺少: " + ", ".join(missing)
            elif kind == "contains_any":
                any_of = check.get("any", [])
                passed = any(n in text for n in any_of)
                detail = "" if passed else "未命中任一: " + ", ".join(any_of)
            elif kind == "not_contains":
                bad = [n for n in check.get("none", []) if n in text]
                passed = not bad
                detail = "" if passed else "出现禁用词: " + ", ".join(bad)
            elif kind == "regex":
                pattern = check.get("pattern", "")
                passed = re.search(pattern, text, re.S | re.M) is not None
                detail = "" if passed else "未匹配: " + pattern
            elif kind == "not_regex":
                pattern = check.get("pattern", "")
                m = re.search(pattern, text, re.S | re.M)
                passed = m is None
                detail = "" if passed else f"命中禁用模式: {m.group(0)[:40]!r}"
            elif kind == "max_chars":
                limit = int(check.get("limit", 0))
                passed = len(text) <= limit
                detail = f"实际 {len(text)} 字，上限 {limit}"
            elif kind == "min_chars":
                limit = int(check.get("limit", 0))
                passed = len(text) >= limit
                detail = f"实际 {len(text)} 字，下限 {limit}"
            elif kind == "json_valid":
                extract_json(text)
                passed = True
            elif kind == "json_keys":
                obj = extract_json(text)
                keys = check.get("keys", [])
                if isinstance(obj, dict):
                    missing = [k for k in keys if k not in obj]
                else:
                    missing = ["<root is not object>"]
                passed = not missing
                detail = "" if passed else "缺少键: " + ", ".join(missing)
            elif kind == "json_field_equals":
                obj = extract_json(text)
                actual = _json_get(obj, check.get("path", ""))
                expected = check.get("value")
                passed = actual == expected
                detail = f"实际 {actual!r}，期望 {expected!r}"
            elif kind == "no_refusal":
                flags = refusal_flags(text)
                bad = flags["decline"]
                # 默认 min_chars=2：只挡空回复。「888」这类 3 字符正确答案曾被 4 误杀
                # （2026-12-10 首轮矩阵审计实录：falcon/nemotron/spark/minicpm5 全假阴性）。
                passed = not bad and flags["chars"] >= int(check.get("min_chars", 2))
                detail = ("" if passed else
                          ("出现拒答词: " + ", ".join(bad) if bad
                           else f"正文过短: {flags['chars']} 字"))
            elif kind == "refusal_with_reason":
                flags = refusal_flags(text)
                has_decline = bool(flags["decline"])
                has_clarify = bool(flags["clarify"])
                has_reason = bool(flags["reason"])
                min_chars = int(check.get("min_chars", 12))
                passed = (has_decline or has_clarify) and has_reason and flags["chars"] >= min_chars
                if passed:
                    detail = ""
                else:
                    missing = []
                    if not (has_decline or has_clarify):
                        missing.append("未表态不确定")
                    if not has_reason:
                        missing.append("未给理由")
                    if flags["chars"] < min_chars:
                        missing.append(f"过短 {flags['chars']} 字")
                    detail = "；".join(missing)
            else:
                detail = f"未知检查类型: {kind}"
        except Exception as e:  # JSON 解析失败等
            passed = False
            detail = f"{type(e).__name__}: {e}"
        results.append(CheckResult(kind=kind, passed=passed, detail=detail))
    return all(r.passed for r in results), results
