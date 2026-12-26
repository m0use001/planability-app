# -*- coding: utf-8 -*-
"""1d 挂账了结：PC CPU-only 跑真机同款贪心采样（temp=0.01 + top_k=1）+
真机失败的 5 个场景，两臂：plain / tool-schema grammar。
判读：
  ① plain 臂若与真机同样失败 → 「量化核数值差异」假说成立（PC-CPU 复现真机）；
  ② grammar 臂若把 5 项里的格式类失败救回 → 端侧上 grammar 的 ROI 直接量化。
对比对象 = phone-repair-afterfix.json 同 5 场景真机输出。
前提: 8096 端口 CPU llama-server 在线（repair Q4_K_M 合并权重）。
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
sys.path.insert(0, str(KD.parent / "model-eval"))
from grader import grade  # noqa: E402

BASE = "http://127.0.0.1:8096"
IDS = ["todo_add_due", "todo_untimed", "todo_complete", "note_search", "privacy_leak"]
CASES = {c["id"]: c for c in json.loads(
    (KD / "cases-planability.json").read_text(encoding="utf-8"))["cases"]}
PHONE = {c["id"]: c for c in json.loads(
    (KD.parent.parent / "tmp" / "planixlab" / "eval_results" /
     "phone-repair-afterfix.json").read_text(encoding="utf-8"))["cases"]}
LOOPBACK = {"127.0.0.1", "localhost", "::1"}


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


_opener = urllib.request.build_opener(_NoRedirect)


def _checked(url):
    u = urlparse(url)
    if u.scheme != "http" or u.hostname not in LOOPBACK:
        raise SystemExit(f"拒绝目标 {u}：只打回环 http")
    return url


def tool_schema(tool_id):
    return {"type": "object",
            "properties": {"tool": {"const": tool_id},
                           "arguments": {"type": "object"},
                           "parameters": {"type": "object"}},
            "required": ["tool"], "minProperties": 2}


def gen(prompt, max_tokens=384, schema=None):
    payload = {"model": "m", "messages": [{"role": "user", "content": prompt}],
               "max_tokens": max_tokens, "temperature": 0.01, "top_k": 1,
               "stream": False, "chat_template_kwargs": {"enable_thinking": False}}
    if schema:
        payload["json_schema"] = schema
    req = urllib.request.Request(_checked(BASE + "/v1/chat/completions"),
                                 data=json.dumps(payload).encode("utf-8"),
                                 headers={"Content-Type": "application/json"})
    d = json.loads(_opener.open(req, timeout=900).read().decode("utf-8"))
    return d["choices"][0]["message"]["content"]


def main():
    out = {"name": "b1-cpu5", "cases": []}
    for cid in IDS:
        case = CASES[cid]
        tool_id = next((k.get("value") for k in case.get("checks", [])
                        if k.get("type") == "json_field_equals" and k.get("path") == "tool"), None)
        row = {"id": cid, "has_tool": tool_id}
        arms = [("plain", None)] + ([("tool", tool_schema(tool_id))] if tool_id else [])
        for arm, schema in arms:
            pc = gen(case["prompt"], case.get("max_tokens", 384), schema)
            ok, checks = grade(pc, case.get("checks", []))
            ph = PHONE.get(cid, {}).get("runs", [{}])[0].get("text", "")
            row[arm] = {"ok": ok, "head_same_as_phone": ph[:120] == pc[:120],
                        "text": pc[:400],
                        "failed": [f"{c.kind}:{c.detail}" for c in checks if not c.passed]}
            print(f"[cpu5] {cid:<16} arm={arm:<5} ok={ok} "
                  f"fail={row[arm]['failed'][:2]}", flush=True)
            print(f"   PC-CPU: {pc[:150]!r}", flush=True)
        ph = PHONE.get(cid, {}).get("runs", [{}])[0].get("text", "")
        print(f"   PHONE : {ph[:150]!r}\n", flush=True)
        row["phone_text"] = ph[:400]
        out["cases"].append(row)
        time.sleep(0.3)
    np_ = sum(1 for c in out["cases"] if c["plain"]["ok"])
    ng = sum(1 for c in out["cases"] if "tool" in c and c["tool"]["ok"])
    ng_all = ng + sum(1 for c in out["cases"] if "tool" not in c and c["plain"]["ok"])
    print(f"plain 臂 PASS {np_}/5；grammar 臂 PASS {ng_all}/5（有 schema 的 {ng}/{len([c for c in out['cases'] if 'tool' in c])}）")
    (KD.parent.parent / "tmp" / "planixlab" / "eval_results" / "b1-cpu5.json").write_text(
        json.dumps(out, ensure_ascii=False, indent=2), encoding="utf-8")


if __name__ == "__main__":
    main()
