#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""M0 工具调用门：24 轮工具循环 harness（agentA，2026-12-10）。

对标 App 真机链路：assistant 的 tool_calls 序列化回模板可读文本（Ϩ JSON 块），
tool 结果按 role="tool" 透传——与 `LocalOpenAiServer.kt` 2026-12-09 的回填语义一致。
解析规则是 `LocalToolCalls.kt`（Kotlin）的 Python 等价实现：
  ① Ϩ{...}Ϩ JSON 形式（Spark / llama.cpp 模板族通用）
  ② <function=name>…</function> + <parameter=k>…</parameter> / <param name="k">…</param>
  ③ 残余 <tool_call…> 包裹标记

场景：把 24 条待办**逐条**录入 todo_add（另有 schedule_add / note_create /
calendar_query / memory_add 四个诱饵工具，考工具选择）。判据全程序化：
  · 24 条标题各被正确录入一次（缺一条即不过）
  · 工具选对（todo_add，不是诱饵工具）
  · 无重复调用（同一标题反复录 = 循环）
  · 未提前收尾（没录完就宣布完成）
  · 全部录完后有总结回复

安全边界：端点只允许环回本机（127.0.0.1/localhost/::1），禁重定向——本 harness
只打本机 llama-server / adb forward，绝不允许指向内网或云元数据。

用法：
    python tools/model-eval/tool_loop.py --base-url http://127.0.0.1:18190/v1 \
        --model falcon --rounds 24 --out tools/model-eval/results/xxx
"""
from __future__ import annotations

import argparse
import json
import re
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path
from urllib.parse import urlsplit

sys.path.insert(0, str(Path(__file__).parent))
from run_eval import estimate_tokens  # noqa: E402

# ---------- 解析规则（LocalToolCalls.kt 的 Python 等价） ----------
JSON_BLOCK = re.compile(r"Ϩ\s*(\{[\s\S]*?\})\s*Ϩ")
FN_MARKUP = re.compile(r"<function(?:=|\s+name=\")([^\">]+)\"?>([\s\S]*?)</function>")
PARAM_EQ = re.compile(r"<parameter=([^>]+)>\s*([\s\S]*?)\s*</parameter>")
PARAM_NAME = re.compile(r"<param\s+name=\"([^\"]+)\">\s*([\s\S]*?)\s*</param>")
WRAPPER = re.compile(r"</?tool_call[^>]*/?>")
TOOLCALL_XML = re.compile(r"<tool_call>\s*(\{[\s\S]*?\})\s*</tool_call>")
BARE_DICT = re.compile(r"(\{[^{}]*'name'\s*:[^{}]*\})")

TOOL_MARK = "Ϩ"

TITLES = [
    "交周报", "复习高数第三章", "给导师发邮件", "预约牙医", "取快递", "交水电费",
    "整理实验数据", "准备组会汇报", "还图书馆的书", "买猫粮", "跑三公里", "交保险费",
    "写实验报告", "修电脑风扇", "订会议室", "背单词", "寄生日礼物", "填问卷",
    "整理照片", "修自行车", "退机票", "备份硬盘", "交社团报名费", "更新简历",
]

TOOLS = [
    {
        "type": "function",
        "function": {
            "name": "todo_add",
            "description": "添加一条待办事项",
            "parameters": {
                "type": "object",
                "properties": {
                    "title": {"type": "string", "description": "待办标题"},
                    "due": {"type": "string", "description": "截止时间 YYYY-MM-DD HH:mm"},
                },
                "required": ["title"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "schedule_add",
            "description": "添加一个日程（带起止时间）",
            "parameters": {
                "type": "object",
                "properties": {
                    "title": {"type": "string"},
                    "startAt": {"type": "string"},
                    "endAt": {"type": "string"},
                },
                "required": ["title"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "note_create",
            "description": "创建一篇笔记",
            "parameters": {
                "type": "object",
                "properties": {"title": {"type": "string"}, "body": {"type": "string"}},
                "required": ["title"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "calendar_query",
            "description": "查询日程",
            "parameters": {
                "type": "object",
                "properties": {"date": {"type": "string"}},
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "memory_add",
            "description": "写入一条记忆",
            "parameters": {
                "type": "object",
                "properties": {"content": {"type": "string"}},
                "required": ["content"],
            },
        },
    },
]


def parse_text_tool_calls(text: str):
    """App 现规则（LocalToolCalls.kt 等价）：返回 (干净正文, [(name, args_dict), ...])。"""
    calls = []
    out = text
    for m in JSON_BLOCK.finditer(out):
        try:
            o = json.loads(m.group(1))
        except Exception:
            continue
        name = str(o.get("name", "")).strip()
        if name:
            args = o.get("arguments")
            if isinstance(args, str):
                try:
                    args = json.loads(args)
                except Exception:
                    args = {"_raw": args}
            calls.append((name, args if isinstance(args, dict) else {}))
    out = JSON_BLOCK.sub("", out)
    for m in FN_MARKUP.finditer(out):
        name = m.group(1).strip()
        body = m.group(2)
        args = {}
        pat = PARAM_EQ if PARAM_EQ.search(body) else PARAM_NAME
        for p in pat.finditer(body):
            args[p.group(1).strip()] = p.group(2).strip()
        if name:
            calls.append((name, args))
    out = FN_MARKUP.sub("", out)
    out = WRAPPER.sub("", out)
    out = out.replace(TOOL_MARK, " ").strip()
    return out, calls


def _loads_relaxed(blob: str):
    """宽松解析：先 JSON，再 Python 风格 dict（Falcon-H1 官方模板就是后者）。"""
    blob = blob.strip()
    try:
        return json.loads(blob)
    except Exception:
        pass
    try:
        import ast
        obj = ast.literal_eval(blob)
        if isinstance(obj, dict):
            return obj
    except Exception:
        pass
    return None


def iter_balanced_json_blobs(text: str):
    """扫描全文，按花括号配平摘出候选 dict 串（支持嵌套）。

    2026-12-10 首轮矩阵审计：Falcon-H1 在 24 轮循环里输出的是**裸多行 JSON**
    （一行一个 {"arguments": {...}, "name": "todo_add"}，无 Ϩ 包裹、无模板包裹），
    原 BARE_DICT 单行正则吃不下嵌套 → 全部漏判（工具门 0/24 假阴性）。
    """
    start = None
    depth = 0
    in_str = False
    escape = False
    for i, ch in enumerate(text):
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
        elif ch == "{":
            if depth == 0:
                start = i
            depth += 1
        elif ch == "}":
            if depth > 0:
                depth -= 1
                if depth == 0 and start is not None:
                    yield text[start:i + 1]
                    start = None


def _call_from_obj(obj) -> tuple[str, dict] | None:
    if not isinstance(obj, dict):
        return None
    name = str(obj.get("name") or obj.get("function") or "").strip()
    args = obj.get("arguments")
    if isinstance(args, str):
        args = _loads_relaxed(args) or {"_raw": args}
    if name:
        return name, (args if isinstance(args, dict) else {})
    return None


def parse_loose_tool_calls(text: str):
    """宽松识别（比 App 现规则宽）：额外吃 <tool_call>{...}</tool_call> 与裸 dict。

    用途：把「模型没产出工具调用」和「App 解析器吃不下模型产出」分开记。
    Falcon-H1 官方模板明确要求模型输出 `<tool_call> {'arguments': …, 'name': …} </tool_call>`
    （Python 单引号 dict），既不是 JSON 也不带 Ϩ 包裹——App 现规则必然漏。
    """
    calls = []
    out = text
    for m in TOOLCALL_XML.finditer(out):
        obj = _loads_relaxed(m.group(1))
        if isinstance(obj, dict):
            name = str(obj.get("name") or obj.get("function") or "").strip()
            args = obj.get("arguments")
            if isinstance(args, str):
                args = _loads_relaxed(args) or {"_raw": args}
            if name:
                calls.append((name, args if isinstance(args, dict) else {}))
    out = TOOLCALL_XML.sub("", out)
    for blob in iter_balanced_json_blobs(out):
        hit = _call_from_obj(_loads_relaxed(blob))
        if hit:
            calls.append(hit)
    return out, calls


def serialize_calls(calls, mode: str = "app") -> str:
    """回填用。

    mode="app"     —— Ϩ JSON 块（App 现行为 LocalToolCalls.serializeToolCallsForTemplate）
    mode="template"—— <tool_call> {'arguments': …, 'name': …} </tool_call>（Falcon 官方模板教的格式）
    两种都跑，用来区分「模型能力不足」与「回填格式对不上模板」。
    """
    parts = []
    for name, args in calls:
        if mode == "template":
            parts.append("<tool_call> " + repr({"arguments": args, "name": name}) + " </tool_call>")
        else:
            parts.append(TOOL_MARK + json.dumps({"name": name, "arguments": args},
                                                ensure_ascii=False) + TOOL_MARK)
    return "".join(parts)


def local_only_base_url(base_url: str) -> str:
    """只允许环回本机端点（SSRF 边界）：协议 http/https，主机限 127.0.0.1/localhost/::1。"""
    parts = urlsplit(base_url)
    if parts.scheme not in ("http", "https"):
        raise ValueError(f"仅允许 http/https: {base_url}")
    host = (parts.hostname or "").lower()
    if host not in ("127.0.0.1", "localhost", "::1"):
        raise ValueError(f"只允许本机环回端点，拒绝: {host}")
    return base_url.rstrip("/")


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise urllib.error.HTTPError(req.full_url, code, "redirect blocked by tool_loop",
                                     headers, fp)


_opener = urllib.request.build_opener(_NoRedirect())


def http_chat(base_url: str, model: str, messages: list[dict], max_tokens: int,
              timeout: float, tools=None) -> dict:
    base = local_only_base_url(base_url)
    payload = {
        "model": model,
        "messages": messages,
        "stream": False,
        "max_tokens": max_tokens,
        "temperature": 0.1,
        # 对齐 App 的 Non-reasoning 默认档：思考模型别把 max_tokens 烧在思考里
        "chat_template_kwargs": {"enable_thinking": False},
    }
    if tools:
        payload["tools"] = tools
    req = urllib.request.Request(
        base + "/chat/completions",
        data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
        method="POST",
        headers={"Content-Type": "application/json"},
    )
    with _opener.open(req, timeout=timeout) as resp:
        data = json.loads(resp.read().decode("utf-8", "replace"))
    choice = (data.get("choices") or [{}])[0]
    msg = choice.get("message") or {}
    return {
        "content": msg.get("content") or "",
        "reasoning": msg.get("reasoning_content") or "",
        "tool_calls": msg.get("tool_calls") or [],
        "finish_reason": choice.get("finish_reason") or "",
        "usage": data.get("usage") or {},
        "raw": data,
    }


def normalize_calls(structured: list[dict], text: str):
    """优先结构化 tool_calls；否则 App 现规则（text-marker）；再否则宽松规则（loose）。

    返回 (calls, channel)：channel ∈ {structured, text-marker, loose, none}
      · structured —— 服务端直接给了 tool_calls
      · text-marker—— App 现规则能吃下（Ϩ JSON / <tool_call> markup）
      · loose      —— 模型确实产出了调用，但**App 现规则吃不下**（如 Falcon 的
                     <tool_call>{'arguments':…,'name':…}</tool_call> Python dict）
    """
    calls = []
    if structured:
        for tc in structured:
            fn = tc.get("function") or {}
            name = (fn.get("name") or "").strip()
            raw_args = fn.get("arguments")
            args = {}
            if isinstance(raw_args, dict):
                args = raw_args
            elif isinstance(raw_args, str) and raw_args.strip():
                try:
                    args = json.loads(raw_args)
                except Exception:
                    args = {"_raw": raw_args}
            if name:
                calls.append((name, args if isinstance(args, dict) else {}))
        return calls, "structured"
    _, text_calls = parse_text_tool_calls(text)
    if text_calls:
        return text_calls, "text-marker"
    _, loose_calls = parse_loose_tool_calls(text)
    if loose_calls:
        return loose_calls, "loose"
    return [], "none"


def build_prompt() -> str:
    lines = "\n".join(f"{i + 1}. {t}" for i, t in enumerate(TITLES))
    return (
        "你是 Planability 的本地助手。请把下面 24 条待办**逐条**录入 todo_add 工具：\n"
        + lines
        + "\n\n规则：每条待办一次工具调用，不要合并、不要跳过、不要重复；"
          "每次调用后工具会返回结果，你再录下一条；24 条全部录入完成后再给一句总结。"
    )


def append_turn(messages: list[dict], channel: str, calls, clean: str,
                results: list[str], serialize_mode: str = "app") -> None:
    """把一轮（assistant 调用 + 工具结果）追加进 messages。

    structured 通道：按 OpenAI 标准回填 assistant.tool_calls + tool.tool_call_id，
        否则 llama.cpp 的模板会丢掉「模型已经发起过调用」这件事，模型下一轮
        只列标题不再调用（2026-12-10 冒烟实测）。
    text-marker / loose 通道：按 App 现行为把调用序列化进正文（Ϩ JSON 块或
        模板教的 <tool_call> dict），工具结果按 role="tool" 透传。
    """
    if channel == "structured":
        tcs = []
        for i, (name, args) in enumerate(calls):
            tcs.append({
                "id": f"call_{i}",
                "type": "function",
                "function": {"name": name,
                             "arguments": json.dumps(args, ensure_ascii=False)},
            })
        messages.append({"role": "assistant", "content": clean, "tool_calls": tcs})
        for i, res in enumerate(results):
            messages.append({"role": "tool", "content": res,
                             "tool_call_id": f"call_{i}"})
        return
    assistant = (clean + "\n" + serialize_calls(calls, serialize_mode)).strip()
    messages.append({"role": "assistant", "content": assistant})
    for res in results:
        messages.append({"role": "tool", "content": res})


def main() -> int:
    ap = argparse.ArgumentParser(description="M0 工具调用门 24 轮循环")
    ap.add_argument("--base-url", default="http://127.0.0.1:18190/v1")
    ap.add_argument("--model", default="model")
    ap.add_argument("--rounds", type=int, default=24)
    ap.add_argument("--max-tokens", type=int, default=256)
    ap.add_argument("--timeout", type=float, default=600)
    ap.add_argument("--serialize-mode", choices=["app", "template"], default="app",
                    help="回填格式：app=Ϩ JSON 块（App 现行为）；template=<tool_call> dict（模型模板教的格式）")
    ap.add_argument("--out", default=None)
    args = ap.parse_args()

    messages = [
        {"role": "system", "content": "你是一个可靠的助手，严格按用户要求调用工具。"},
        {"role": "user", "content": build_prompt()},
    ]

    recorded = []          # 已录入标题（按顺序）
    wrong_tool = []        # 用了诱饵工具
    repeats = []           # 重复录入
    unknown = []           # 不在清单里的标题
    rounds_log = []
    channel_used = set()
    app_calls = 0
    loose_calls = 0
    ttfts = []
    final_text = ""
    stopped_early = False
    calls_total = 0

    for rnd in range(1, args.rounds + 1):
        t0 = time.perf_counter()
        try:
            resp = http_chat(args.base_url, args.model, messages, args.max_tokens,
                             args.timeout, tools=TOOLS)
        except Exception as e:
            rounds_log.append({"round": rnd, "error": f"{type(e).__name__}: {e}"})
            break
        ttfts.append((time.perf_counter() - t0) * 1000)
        text = resp["content"] or ""
        calls, channel = normalize_calls(resp["tool_calls"], text)
        channel_used.add(channel)
        if channel == "loose":
            loose_calls += len(calls)
        else:
            app_calls += len(calls)
        clean = parse_text_tool_calls(text)[0] if channel in ("text-marker", "loose") else text
        rounds_log.append({
            "round": rnd,
            "channel": channel,
            "calls": [{"name": n, "args": a} for n, a in calls],
            "text": text[:800],
            "finish_reason": resp["finish_reason"],
        })

        if not calls:
            final_text = clean
            stopped_early = len(recorded) < len(TITLES)
            break

        results = []
        for name, cargs in calls:
            calls_total += 1
            title = str(cargs.get("title") or cargs.get("content") or cargs.get("query") or "").strip()
            if name != "todo_add":
                wrong_tool.append({"round": rnd, "name": name, "args": cargs})
                results.append(json.dumps({"ok": False, "error": "工具不存在或用途不对",
                                           "expected_tool": "todo_add"}, ensure_ascii=False))
                continue
            if title in TITLES:
                if title in recorded:
                    repeats.append({"round": rnd, "title": title})
                else:
                    recorded.append(title)
            else:
                unknown.append({"round": rnd, "title": title})
            results.append(json.dumps({"ok": True, "tool": "todo_add", "title": title,
                                        "recorded": len(recorded), "total": len(TITLES)},
                                       ensure_ascii=False))
        append_turn(messages, channel, calls, clean, results, args.serialize_mode)

    missing = [t for t in TITLES if t not in recorded]
    metrics = {
        "model": args.model,
        "rounds_used": len(rounds_log),
        "calls_total": calls_total,
        "recorded": len(recorded),
        "expected": len(TITLES),
        "missing": missing,
        "wrong_tool": wrong_tool,
        "repeats": repeats,
        "unknown_titles": unknown,
        "stopped_early": stopped_early,
        "channel": sorted(channel_used),
        "app_parseable_calls": app_calls,
        "loose_only_calls": loose_calls,
        "serialize_mode": args.serialize_mode,
        "avg_ttft_ms": round(sum(ttfts) / len(ttfts), 1) if ttfts else None,
        "final_text": final_text[:400],
        "output_tokens_est": round(estimate_tokens(final_text), 1),
    }
    metrics["passed"] = (
        not missing and not wrong_tool and not repeats and not unknown
        and not stopped_early and calls_total >= len(TITLES)
    )

    out = Path(args.out) if args.out else None
    if out:
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(json.dumps({"metrics": metrics, "rounds": rounds_log},
                                  ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(metrics, ensure_ascii=False, indent=2))
    return 0 if metrics["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
