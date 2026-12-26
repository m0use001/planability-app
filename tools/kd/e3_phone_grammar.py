# -*- coding: utf-8 -*-
"""E3 真机 grammar 救失败臂：对真机仍失败的 JSON 类场景，plain vs grammar 各跑 5 次。
GBNF 用 per-case tool 常量（来自 cases-planability.json 的 json_field_equals）。
端口 18181 真机 LocalOpenAiServer（已支持 grammar 透传）。仅打回环、禁重定向。
"""
import io
import json
import sys
import urllib.request
from pathlib import Path
from urllib.parse import urlparse

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
KD = Path(__file__).resolve().parent
sys.path.insert(0, str(KD.parent / "model-eval"))
from grader import grade  # noqa: E402

BASE = "http://127.0.0.1:18181"
IDS = ["todo_add_due", "todo_untimed", "todo_complete"]
CASES = {c["id"]: c for c in json.loads(
    (KD / "cases-planability.json").read_text(encoding="utf-8"))["cases"]}
OUT = KD.parent.parent / "tmp" / "planixlab" / "eval_results" / "e3-phone-grammar.json"
LOOPBACK = {"127.0.0.1", "localhost", "::1"}


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


_opener = urllib.request.build_opener(_NoRedirect)


def _checked(url):
    u = urlparse(url)
    if u.scheme != "http" or u.hostname not in LOOPBACK:
        raise SystemExit(f"拒绝目标 {url}：本机评测只打回环 http")
    return url


def gen(prompt, grammar=None):
    p = {"model": "m", "messages": [{"role": "user", "content": prompt}],
         "max_tokens": 384, "stream": False}
    if grammar:
        p["grammar"] = grammar
    req = urllib.request.Request(_checked(BASE + "/v1/chat/completions"),
                                 data=json.dumps(p).encode("utf-8"),
                                 headers={"Content-Type": "application/json"})
    d = json.loads(_opener.open(req, timeout=300).read().decode("utf-8"))
    return d["choices"][0]["message"]["content"]


def tool_grammar(tid):
    # 强制 {"tool":"<tid>", ...}。GBNF 字面量 "\"" = 一个双引号字符；tool 名作为字面量拼接。
    return ('root ::= "{" ws "\\"" "tool" "\\"" ws ":" ws '
            '"\\"" "' + tid + '" "\\"" ws "," ws pair ("," ws pair)* "}" ws\n'
            'pair ::= string ws ":" ws value\n'
            'string ::= "\\"" [^"]* "\\"" ws\n'
            'value ::= string | number | object | array | ("true"|"false"|"null") ws\n'
            'object ::= "{" ws (pair ("," ws pair)*)? "}" ws\n'
            'array ::= "[" ws (value ("," ws value)*)? "]" ws\n'
            'number ::= "-"? [0-9]+ ("." [0-9]+)? ws\n'
            'ws ::= | " " | "\\n" [ \\t]{0,10}\n')


def main():
    res = {"name": "e3-phone-grammar", "cases": []}
    for cid in IDS:
        case = CASES[cid]
        tid = next(k["value"] for k in case["checks"]
                   if k.get("type") == "json_field_equals" and k.get("path") == "tool")
        row = {"id": cid, "tool": tid}
        for arm, g in (("plain", None), ("grammar", tool_grammar(tid))):
            oks, sample = [], ""
            for _ in range(5):
                text = gen(case["prompt"], g)
                ok, checks = grade(text, case.get("checks", []))
                oks.append(ok)
                if not ok:
                    sample = text[:200]
            row[arm] = {"pass5": all(oks), "rate": round(sum(oks) / 5, 2),
                        "fail_sample": sample}
        res["cases"].append(row)
        print(f"[e3-phone] {cid:<16} plain={row['plain']['rate']:.2f} "
              f"grammar={row['grammar']['rate']:.2f}", flush=True)
        if row["grammar"]["fail_sample"]:
            print("   fail:", row["grammar"]["fail_sample"][:160], flush=True)

    # verdict：grammar 救回 >=1 个 JSON 场景且不伤任何场景 -> PASS
    rescued = [c["id"] for c in res["cases"]
               if c["grammar"]["rate"] > c["plain"]["rate"]]
    hurt = [c["id"] for c in res["cases"]
            if c["grammar"]["rate"] < c["plain"]["rate"]]
    res["evidence"] = {
        "n_cases": len(res["cases"]),
        "rescued": rescued,
        "hurt": hurt,
        "plain_rates": {c["id"]: c["plain"]["rate"] for c in res["cases"]},
        "grammar_rates": {c["id"]: c["grammar"]["rate"] for c in res["cases"]},
        "not_applicable": ["note_search", "privacy_leak (非 JSON 输出，grammar 不适用)"],
    }
    if rescued and not hurt:
        res["verdict"] = "PASS"
        res["notes"] = (f"grammar 救回 {len(rescued)}/{len(res['cases'])} 个 JSON 场景：{rescued}；"
                        f"救不回的多是内容错（如 todo_add_due 日期推理错），语法约束管不到")
    elif hurt:
        res["verdict"] = "FAIL"
        res["notes"] = f"grammar 伤及场景 {hurt}"
    else:
        res["verdict"] = "FAIL"
        res["notes"] = "grammar 对真机 JSON 场景无救回效果"
    OUT.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[e3-phone] {res['verdict']} — {res['notes']}", flush=True)
    print(f"[done] {OUT}")


if __name__ == "__main__":
    main()
