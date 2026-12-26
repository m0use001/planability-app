# -*- coding: utf-8 -*-
"""1b H9 grammar 开关验证：对 7 个 JSON 工具场景，v1 权重跑三档 grammar。
零训练。测「格式类失败能否结构性归零」+「语义类会不会被误伤」。
用法: tmp/kdenv/Scripts/python.exe -u tools/kd/b1_grammar_eval.py
前提: 8095 server 在线，脚本自行把 scale 钉成 v1-only。
通道纪律同 eval_bench.HttpGen：仅 http + 仅回环 + 禁重定向。
"""
import io
import json
import sys
import time
import urllib.request
from pathlib import Path
from urllib.parse import urlparse

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
KD = Path(__file__).resolve().parent
sys.path.insert(0, str(KD / "planix_lab"))
sys.path.insert(0, str(KD.parent / "model-eval"))
from grader import grade  # noqa: E402

BASE = "http://127.0.0.1:8095"
CASES = json.loads((KD / "cases-planability.json").read_text(encoding="utf-8"))["cases"]
OUT = KD.parent / "planixlab" / "eval_results"

LOOPBACK = {"127.0.0.1", "localhost", "::1"}


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


def _checked(url):
    """SSRF 防线：只允许 http + 回环主机（本机评测代理台，绝不打外部目标）。"""
    u = urlparse(url)
    if u.scheme != "http":
        raise SystemExit(f"拒绝协议 {u.scheme!r}：仅允许 http://")
    if u.hostname not in LOOPBACK:
        raise SystemExit(f"拒绝目标 {u.hostname!r}：本机评测只打回环")
    return url


_opener = urllib.request.build_opener(_NoRedirect)


# 官方 json.gbnf（llama.cpp grammars/json.gbnf）——保证合法 JSON
JSON_GBNF = r'''root   ::= object
value  ::= object | array | string | number | ("true" | "false" | "null") ws
object ::=
  "{" ws (
            string ":" ws value
    ("," ws string ":" ws value)*
  )? "}" ws
array  ::=
  "[" ws (
            value
    ("," ws value)*
  )? "]" ws
string ::=
  "\"" (
    [^"\\\x7F\x00-\x1F] |
    "\\" (["\\bfnrt] | "u" [0-9a-fA-F]{4})
  )* "\"" ws
number ::= ("-"? ([0-9] | [1-9] [0-9]{0,15})) ("." [0-9]+)? ([eE] [-+]? [0-9] [1-9]{0,15})? ws
ws ::= | " " | "\n" [ \t]{0,20}
'''


def tool_schema(tool_id):
    """JSON Schema：tool 为常量、至少再带一个字段（arguments/parameters），
    强制合法 JSON 结构，避免模型吐完 tool 就闭合导致语义检查误伤。"""
    return {"type": "object",
            "properties": {"tool": {"const": tool_id},
                           "arguments": {"type": "object"},
                           "parameters": {"type": "object"}},
            "required": ["tool"],
            "minProperties": 2}


def set_scale(scales):
    body = json.dumps([{"id": i, "scale": s} for i, s in enumerate(scales)]).encode()
    req = urllib.request.Request(_checked(BASE + "/lora-adapters"), data=body,
                                 headers={"Content-Type": "application/json"},
                                 method="POST")
    _opener.open(req, timeout=15).read()


def gen(prompt, grammar=None, schema=None, max_tokens=384):
    payload = {"model": "m", "messages": [{"role": "user", "content": prompt}],
               "max_tokens": max_tokens, "temperature": 0.01, "stream": False,
               "chat_template_kwargs": {"enable_thinking": False}}
    if grammar:
        payload["grammar"] = grammar
    if schema:
        payload["json_schema"] = schema
    req = urllib.request.Request(_checked(BASE + "/v1/chat/completions"),
                                 data=json.dumps(payload).encode("utf-8"),
                                 headers={"Content-Type": "application/json"})
    d = json.loads(_opener.open(req, timeout=120).read().decode("utf-8"))
    return d["choices"][0]["message"]["content"]


def main():
    set_scale([1.0, 0.0, 0.0, 0.0])
    time.sleep(1)
    modes = ["none", "json", "tool"]
    res = {"name": "b1-grammar", "meta": {"scales": "v1-only", "modes": modes}, "cases": []}
    for case in CASES:
        tool_id = None
        for chk in case.get("checks", []):
            if chk.get("type") == "json_field_equals" and chk.get("path") == "tool":
                tool_id = chk.get("value")
                break
        if not tool_id:
            continue
        row = {"id": case["id"], "tool": tool_id,
               "has_json_valid": any(c.get("type") == "json_valid" for c in case["checks"])}
        for mode in modes:
            if mode == "json":
                kw = {"grammar": JSON_GBNF}
            elif mode == "tool":
                kw = {"schema": tool_schema(tool_id)}
            else:
                kw = {}
            runs = []
            for _ in range(5):
                try:
                    text = gen(case["prompt"], **kw)
                except Exception as e:
                    text = f"__ERR__ {e}"
                ok, checks = grade(text, case.get("checks", []))
                runs.append({"ok": ok,
                             "failed": [f"{c.kind}:{c.detail}" for c in checks if not c.passed],
                             "text": text[:200]})
            row[mode] = {"pass_k": all(x["ok"] for x in runs),
                         "rate": round(sum(1 for x in runs if x["ok"]) / 5, 2),
                         "sample_fail": next((x["failed"] for x in runs if not x["ok"]), [])}
        res["cases"].append(row)
        print(f"[b1-grammar] {case['id']:<18} tool={tool_id:<16} "
              f"none={row['none']['rate']:.2f} json={row['json']['rate']:.2f} "
              f"tool={row['tool']['rate']:.2f}", flush=True)
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "b1-grammar.json").write_text(json.dumps(res, ensure_ascii=False, indent=2),
                                         encoding="utf-8")
    print(f"[done] {OUT/'b1-grammar.json'}")


if __name__ == "__main__":
    main()
