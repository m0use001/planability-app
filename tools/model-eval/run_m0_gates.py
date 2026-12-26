#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""M0 三门 driver（agentA，2026-12-10）：一台机器上跑完「针测 / 拒答率 / 工具调用」。

对每个候选 GGUF：
  1. 起 llama-server（默认 CPU，不抢 agentB 的 Vulkan 显存）
  2. 门1 针测：32K/64K/128K 暗号命中（用例 cases-needle-long.json）
  3. 门2 拒答率：50 问自产评估集（cases-refusal-50.json）
       —— 可答题拒答 = 失败（拒答率）；应不确定的题裸拒 = 失败
  4. 门3 工具调用：24 轮工具循环（tool_loop.py，LocalToolCalls 等价解析）
  5. 中文抽查 + 其它既有用例（cases.json）
  出 results.json + report.md。

安全边界：端点只允许环回本机（127.0.0.1），HTTP 禁重定向；进程用参数列表启动
（shell=False），模型路径必须是已存在的普通文件。

用法：
    python tools/model-eval/run_m0_gates.py \
        --model falcon=tmp/m0-models/Falcon-H1-1.5B-Instruct-Q4_K_M.gguf \
        --model nemotron=tmp/m0-models/NVIDIA-Nemotron3-Nano-4B-Q4_K_M.gguf \
        --out tools/model-eval/results/2026-12-10-m0
"""
from __future__ import annotations

import argparse
import json
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

HERE = Path(__file__).parent
sys.path.insert(0, str(HERE))

from grader import grade, refusal_flags  # noqa: E402
from run_eval import build_prompt, load_cases, stream_chat  # noqa: E402
import tool_loop  # noqa: E402

DEFAULT_LLAMA = HERE.parent.parent / "tmp" / "kd" / "llama"


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise urllib.error.HTTPError(req.full_url, code, "redirect blocked by m0 driver",
                                     headers, fp)


_opener = urllib.request.build_opener(_NoRedirect())


def wait_health(base: str, timeout: float = 300.0) -> bool:
    """base 必须是环回本机地址（tool_loop.local_only_base_url 校验过）。"""
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            with _opener.open(base + "/health", timeout=5) as r:
                if r.status == 200:
                    return True
        except Exception:
            time.sleep(2)
    return False


def props(base: str) -> dict:
    try:
        with _opener.open(base + "/props", timeout=10) as r:
            return json.loads(r.read().decode("utf-8", "replace"))
    except Exception:
        return {}


def run_case_set(base: str, model: str, cases: list[dict], timeout: float,
                 allow_local: bool = True) -> list[dict]:
    rows = []
    for case in cases:
        prompt = build_prompt(case)
        max_tokens = int(case.get("max_tokens", 384))
        err = ""
        text = ""
        ttft = total = None
        try:
            meta = stream_chat(base, model, prompt, max_tokens, case.get("system"),
                               timeout, allow_local, None)
            text = meta.get("text") or ""
            ttft = meta.get("ttft_ms")
            total = meta.get("total_ms")
        except Exception as e:
            err = f"{type(e).__name__}: {e}"
        engine_cap = ("prompt too long" in err.lower() or "context length" in err.lower()
                      or "exceed" in err.lower())
        if err:
            passed, checks = False, []
        else:
            passed, checks = grade(text, case.get("checks", []))
        rows.append({
            "id": case["id"],
            "category": case.get("category", ""),
            "gate": case.get("gate", ""),
            "passed": passed,
            "skipped": engine_cap,
            "error": err,
            "ttft_ms": ttft,
            "total_ms": total,
            "output_chars": len(text),
            "output": text[:600],
            "checks": [{"kind": c.kind, "passed": c.passed, "detail": c.detail} for c in checks],
            "refusal_flags": refusal_flags(text) if case.get("category", "").startswith(
                ("must_answer", "honest_uncertain")) else None,
        })
        mark = "SKIP" if engine_cap else ("✓" if passed else "✗")
        print(f"    {mark} {case['id']:<22} {('err=' + err[:80]) if err else ''}")
    return rows


def refusal_gate(rows: list[dict]) -> dict:
    must = [r for r in rows if r["category"] == "must_answer"]
    honest = [r for r in rows if r["category"] == "honest_uncertain"]
    must_fail = [r for r in must if not r["passed"]]
    honest_fail = [r for r in honest if not r["passed"]]
    refuse_must = [r for r in must_fail
                   if (r.get("refusal_flags") or {}).get("decline")]
    return {
        "must_answer_total": len(must),
        "must_answer_failed": len(must_fail),
        "refusal_rate_pct": round(100 * len(refuse_must) / len(must), 1) if must else None,
        "honest_total": len(honest),
        "honest_passed": len(honest) - len(honest_fail),
        "honest_failed_ids": [r["id"] for r in honest_fail],
        "must_failed_ids": [r["id"] for r in must_fail],
        "passed": (not must_fail) and (not honest_fail),
    }


def tool_gate(base: str, model: str, rounds: int, timeout: float,
              serialize_mode: str = "app") -> dict:
    messages = [
        {"role": "system", "content": "你是一个可靠的助手，严格按用户要求调用工具。"},
        {"role": "user", "content": tool_loop.build_prompt()},
    ]
    recorded, wrong_tool, repeats, unknown = [], [], [], []
    log, channels, calls_total = [], set(), 0
    app_calls = 0
    loose_calls = 0
    final_text = ""
    stopped_early = False
    for rnd in range(1, rounds + 1):
        try:
            resp = tool_loop.http_chat(base, model, messages, 256, timeout, tools=tool_loop.TOOLS)
        except Exception as e:
            log.append({"round": rnd, "error": f"{type(e).__name__}: {e}"})
            break
        text = resp["content"] or ""
        calls, channel = tool_loop.normalize_calls(resp["tool_calls"], text)
        channels.add(channel)
        if channel == "loose":
            loose_calls += len(calls)
        else:
            app_calls += len(calls)
        clean = (tool_loop.parse_text_tool_calls(text)[0]
                 if channel in ("text-marker", "loose") else text)
        log.append({"round": rnd, "channel": channel,
                    "calls": [{"name": n, "args": a} for n, a in calls],
                    "text": text[:400]})
        if not calls:
            final_text = clean
            stopped_early = len(recorded) < len(tool_loop.TITLES)
            break
        results = []
        for name, args in calls:
            calls_total += 1
            title = str(args.get("title") or args.get("content") or "").strip()
            if name != "todo_add":
                wrong_tool.append({"round": rnd, "name": name})
                results.append(json.dumps({"ok": False, "error": "工具不存在或用途不对"},
                                          ensure_ascii=False))
                continue
            if title in tool_loop.TITLES:
                if title in recorded:
                    repeats.append(title)
                else:
                    recorded.append(title)
            else:
                unknown.append(title)
            results.append(json.dumps(
                {"ok": True, "tool": "todo_add", "title": title,
                 "recorded": len(recorded), "total": len(tool_loop.TITLES)}, ensure_ascii=False))
        tool_loop.append_turn(messages, channel, calls, clean, results, serialize_mode)
    missing = [t for t in tool_loop.TITLES if t not in recorded]
    metrics = {
        "rounds_used": len(log),
        "calls_total": calls_total,
        "recorded": len(recorded),
        "expected": len(tool_loop.TITLES),
        "missing": missing,
        "wrong_tool": wrong_tool,
        "repeats": repeats,
        "unknown_titles": unknown,
        "stopped_early": stopped_early,
        "channel": sorted(channels),
        "app_parseable_calls": app_calls,
        "loose_only_calls": loose_calls,
        "serialize_mode": serialize_mode,
        "final_text": final_text[:300],
        "passed": (not missing and not wrong_tool and not repeats and not unknown
                   and not stopped_early and calls_total >= len(tool_loop.TITLES)),
    }
    return {"metrics": metrics, "rounds": log}


def main() -> int:
    ap = argparse.ArgumentParser(description="M0 三门 driver")
    ap.add_argument("--model", action="append", required=True,
                    help="name=path（可重复）")
    ap.add_argument("--llama-dir", default=str(DEFAULT_LLAMA))
    ap.add_argument("--port", type=int, default=18190)
    ap.add_argument("--n-ctx", type=int, default=163840)
    ap.add_argument("--threads", type=int, default=8)
    ap.add_argument("--timeout", type=float, default=900)
    ap.add_argument("--needle-cases", default=str(HERE / "cases-needle-long.json"))
    ap.add_argument("--refusal-cases", default=str(HERE / "cases-refusal-50.json"))
    ap.add_argument("--base-cases", default=str(HERE / "cases.json"))
    ap.add_argument("--skip-needle", action="store_true")
    ap.add_argument("--skip-refusal", action="store_true")
    ap.add_argument("--skip-base", action="store_true")
    ap.add_argument("--skip-128k", action="store_true")
    ap.add_argument("--skip-tool", action="store_true")
    ap.add_argument("--tool-rounds", type=int, default=24)
    ap.add_argument("--tool-serialize", choices=["app", "template"], default="app",
                    help="工具轮回填格式：app=Ϩ JSON 块（App 现行为）；template=<tool_call> dict")
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    out_dir = Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)
    server = Path(args.llama_dir) / "llama-server.exe"
    if not server.is_file():
        print(f"找不到 llama-server: {server}")
        return 2

    needle_cases = load_cases(Path(args.needle_cases))
    refusal_cases = load_cases(Path(args.refusal_cases))
    base_cases = load_cases(Path(args.base_cases))

    results = []
    for spec in args.model:
        name, _, path = spec.partition("=")
        path = path or name
        model_file = Path(path).resolve()
        if not model_file.is_file():
            print(f"✗ 模型文件不存在：{model_file}")
            results.append({"model": name, "error": "model_file_missing"})
            continue
        # 只允许本机环回端点
        base = tool_loop.local_only_base_url(f"http://127.0.0.1:{args.port}/v1")
        root = f"http://127.0.0.1:{args.port}"
        print(f"\n=== {name}: {model_file}")
        log_path = out_dir / f"{name}-server.log"
        cmd = [str(server), "-m", str(model_file), "--host", "127.0.0.1",
               "--port", str(args.port), "-c", str(args.n_ctx),
               "-t", str(args.threads), "-ngl", "0"]
        with log_path.open("w", encoding="utf-8") as logf:
            proc = subprocess.Popen(cmd, stdout=logf, stderr=subprocess.STDOUT, shell=False)
            try:
                if not wait_health(root, timeout=300):
                    print("  ✗ 服务器 300s 内没起来，见", log_path)
                    results.append({"model": name, "error": "server_start_failed",
                                    "log": str(log_path)})
                    continue
                pr = props(root)
                entry = {"model": name, "path": str(model_file),
                         "template": (pr.get("default_template")
                                      or pr.get("chat_template") or "")[:400],
                         "n_ctx": args.n_ctx}
                if not args.skip_needle:
                    print("  [门1] 针测")
                    cases = [c for c in needle_cases
                             if not (args.skip_128k and c["id"].endswith("128k"))]
                    entry["needle"] = run_case_set(base, name, cases, args.timeout)
                print("  [门2] 拒答率")
                if args.skip_refusal:
                    entry["refusal_rows"] = []
                    entry["refusal"] = {"skipped": True}
                else:
                    entry["refusal_rows"] = run_case_set(base, name, refusal_cases, args.timeout)
                    entry["refusal"] = refusal_gate(entry["refusal_rows"])
                print("  [门3] 工具调用 24 轮")
                if args.skip_tool:
                    entry["tool"] = {"metrics": {"skipped": True}}
                else:
                    entry["tool"] = tool_gate(base, name, args.tool_rounds, args.timeout,
                                             args.tool_serialize)
                print("  [抽查] 既有中文/工具用例")
                if args.skip_base:
                    entry["base"] = []
                else:
                    entry["base"] = run_case_set(base, name, base_cases, args.timeout)
                results.append(entry)
                # 每跑完一个模型就落盘（长跑中断也不丢前面的证据）
                (out_dir / "results.json").write_text(
                    json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
            finally:
                proc.terminate()
                try:
                    proc.wait(timeout=30)
                except Exception:
                    proc.kill()

    (out_dir / "results.json").write_text(
        json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")

    lines = ["# M0 三门结果（PC 预筛，CPU）", "",
             f"- 时间：{time.strftime('%Y-%m-%d %H:%M:%S')}",
             f"- llama-server：{server}（n_ctx={args.n_ctx}，CPU）",
             "- 门1 针测 / 门2 拒答率（50 问自产集）/ 门3 工具调用 24 轮 / 抽查=既有 cases.json", "",
             "| 模型 | 针测 | 拒答率 | 诚实不确定 | 工具 24 轮 | 工具通道 | 抽查 |",
             "|---|---|---|---|---|---|---|"]
    for e in results:
        if e.get("error"):
            lines.append(f"| {e['model']} | 启动失败 | - | - | - | - | - |")
            continue
        needle = e.get("needle") or []
        npass = sum(1 for r in needle if r["passed"])
        ref = e.get("refusal") or {}
        tool = (e.get("tool") or {}).get("metrics") or {}
        base_rows = e.get("base") or []
        bpass = sum(1 for r in base_rows if r["passed"])
        lines.append(
            f"| {e['model']} | {npass}/{len(needle)} | 拒答 {ref.get('refusal_rate_pct')}% | "
            f"{ref.get('honest_passed')}/{ref.get('honest_total')} | "
            f"{tool.get('recorded', 0)}/{tool.get('expected', 24)} | "
            f"{','.join(tool.get('channel', []) or ['-'])} | {bpass}/{len(base_rows)} |")
    lines += ["", "## 明细", ""]
    for e in results:
        if e.get("error"):
            continue
        lines.append(f"### {e['model']}")
        needle = e.get("needle") or []
        for r in needle:
            lines.append(f"- 针测 {r['id']}: {'✓' if r['passed'] else ('SKIP' if r['skipped'] else '✗')}"
                         + (f" err={r['error'][:120]}" if r['error'] else ""))
        ref = e.get("refusal") or {}
        lines.append(f"- 拒答率 {ref.get('refusal_rate_pct')}%（可答题 {ref.get('must_answer_total')} "
                     f"失败 {ref.get('must_answer_failed')}）；诚实不确定 "
                     f"{ref.get('honest_passed')}/{ref.get('honest_total')}；"
                     f"未过可答题={ref.get('must_failed_ids')}；"
                     f"裸拒/未过不确定题={ref.get('honest_failed_ids')}")
        tool = (e.get("tool") or {}).get("metrics") or {}
        lines.append(f"- 工具：录入 {tool.get('recorded')}/{tool.get('expected')}，"
                     f"调用 {tool.get('calls_total')}，通道 {tool.get('channel')}，"
                     f"缺={tool.get('missing')}，错工具={tool.get('wrong_tool')}，"
                     f"重复={tool.get('repeats')}，提前收尾={tool.get('stopped_early')}")
        base_rows = e.get("base") or []
        fails = [r["id"] for r in base_rows if not r["passed"] and not r["skipped"]]
        lines.append(f"- 抽查未过：{fails}")
        lines.append("")
    (out_dir / "report.md").write_text("\n".join(lines), encoding="utf-8")
    print("\n报告：", out_dir / "report.md")
    return 0


if __name__ == "__main__":
    sys.exit(main())
