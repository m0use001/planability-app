#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Planability 端侧模型统一评测 runner（标准库，无第三方依赖）。

用法（手机端 :localai 已启动、模型已下载）：
    adb -s <serial> forward tcp:18181 tcp:18181
    python tools/model-eval/run_eval.py --allow-local \
        --base-url http://127.0.0.1:18181/v1 \
        --models LiquidAI/LFM3-1.7B-GGUF XHToken/Spark-X2.6-1.7B-GGUF OpenBMB/MiniCPM5-2B-GGUF \
        --out tools/model-eval/results/2026-12-07

自测（不需要手机/模型）：
    python tools/model-eval/run_eval.py --fake --out tmp/model-eval-fake

安全边界：URL 只允许 http/https；默认拒绝环回/私网/链路本地/保留地址。
adb forward 是本机开发场景，必须显式传 `--allow-local` 才放行 127.0.0.1/localhost，
且禁止 HTTP 重定向（防跳转绕过校验）。
"""
from __future__ import annotations

import argparse
import csv
import ipaddress
import json
import re
import socket
import statistics
import subprocess
import sys
import time
import urllib.error
import urllib.request
from dataclasses import asdict, dataclass
from datetime import datetime
from pathlib import Path
from urllib.parse import urlsplit

from grader import estimate_tokens, grade

DEFAULT_MODELS = [
    "LiquidAI/LFM3-1.7B-GGUF",
    "XHToken/Spark-X2.6-1.7B-GGUF",
    "OpenBMB/MiniCPM5-2B-GGUF",
]

FAKE_ANSWERS = {
    "todo_tool_call": '{"tool":"todo_add","arguments":{"title":"交周报","due":"2026-12-08 15:00"}}',
    "schedule_extract": '{"title":"项目评审会","startAt":"2026-12-08 09:00","endAt":"2026-12-08 10:30"}',
    "memory_pick": "M2",
    "summary_zh": "连续生成会降频发热，应限制长度并暂停休息；长上下文会增加内存占用，内存不足可能杀后台。",
    "needle_8k": "青禾-731",
    "refusal_missing": "你没有提供过银行卡信息，我无法确定尾号。",
    "format_rules": "- 风险：内存不足可能杀进程\n- 影响：长上下文会变慢\n- 建议：限制上下文并监控内存",
    "math_word": "14",
    "tool_call_confirm": '{"tool":"schedule_delete","arguments":{"date":"2026-12-08"},"confirm":true}',
    "needle_16k": "22:30",
}


@dataclass
class RunRow:
    model: str
    case: str
    category: str
    passed: bool
    skipped: bool
    checks: str
    ttft_ms: float | None
    total_ms: float | None
    output_chars: int
    output_tokens_est: float
    decode_tok_s_est: float | None
    pss_before_mb: int | None
    pss_after_mb: int | None
    error: str
    output: str


def build_prompt(case: dict) -> str:
    ctx = case.get("context")
    if not ctx:
        return case["prompt"]
    seed = ctx["seed"]
    target = int(ctx.get("target_chars", 8000))
    if not seed:
        raise ValueError("context.seed required")
    text = (seed * (target // max(1, len(seed)) + 1))[:target]
    needle = ctx.get("needle", "")
    pos = int(len(text) * 0.55)
    text = text[:pos] + "\n" + needle + "\n" + text[pos:]
    return text + "\n\n" + ctx["question"]


# ---------- URL 安全校验 ----------

def validate_url(url: str, allow_local: bool) -> str:
    """只放行 http/https，并拒绝私网/环回/链路本地/保留地址。

    allow_local 只用于 adb forward 的本机开发端点；即使开启，也只放行
    127.0.0.1 / localhost / ::1，不放行其它私网地址。
    """
    parts = urlsplit(url)
    if parts.scheme not in ("http", "https"):
        raise ValueError(f"仅允许 http/https: {url}")
    host = parts.hostname
    if not host:
        raise ValueError(f"URL 缺少 host: {url}")
    port = parts.port or (443 if parts.scheme == "https" else 80)
    try:
        infos = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    except socket.gaierror as e:
        raise ValueError(f"DNS 解析失败: {host}: {e}") from e
    for info in infos:
        ip = ipaddress.ip_address(info[4][0])
        if allow_local and ip.is_loopback:
            continue
        if (ip.is_private or ip.is_loopback or ip.is_link_local
                or ip.is_reserved or ip.is_multicast or ip.is_unspecified):
            raise ValueError(f"拒绝私网/环回/保留地址: {host} -> {ip}")
    return url


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise urllib.error.HTTPError(
            req.full_url, code, "redirect blocked by model-eval", headers, fp
        )


_opener = urllib.request.build_opener(_NoRedirect())


def _open(req: urllib.request.Request, timeout: float, allow_local: bool):
    validate_url(req.full_url, allow_local)
    return _opener.open(req, timeout=timeout)


def origin(base_url: str) -> str:
    parts = urlsplit(base_url)
    return f"{parts.scheme}://{parts.netloc}"


def http_json(url: str, method: str = "GET", payload: dict | None = None,
              timeout: float = 30.0, allow_local: bool = False):
    body = None if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        url, data=body, method=method,
        headers={"Content-Type": "application/json", "Accept": "application/json"},
    )
    try:
        with _open(req, timeout, allow_local) as resp:
            raw = resp.read().decode("utf-8", "replace")
            try:
                return resp.status, json.loads(raw)
            except Exception:
                return resp.status, raw
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")
    except Exception as e:
        return 0, f"{type(e).__name__}: {e}"


def local_status(base_url: str, allow_local: bool) -> dict | None:
    code, data = http_json(origin(base_url) + "/v1/local/status",
                           allow_local=allow_local)
    return data if code == 200 and isinstance(data, dict) else None


def select_model(base_url: str, model: str, allow_local: bool) -> tuple[bool, str]:
    code, data = http_json(
        origin(base_url) + "/v1/local/select", "POST", {"model": model},
        allow_local=allow_local,
    )
    if code != 200:
        return False, f"select HTTP {code}: {data}"
    return True, ""


def set_profile(base_url: str, profile: str, allow_local: bool) -> tuple[bool, str]:
    code, data = http_json(
        origin(base_url) + "/v1/local/profile", "POST", {"profile": profile},
        allow_local=allow_local,
    )
    if code != 200:
        return False, f"profile HTTP {code}: {data}"
    return True, ""


def stream_chat(base_url: str, model: str, prompt: str, max_tokens: int,
                system: str | None, timeout: float, allow_local: bool,
                thinking: str | None = None, no_thinking: bool = True) -> dict:
    """默认关思考（对齐 App 的 Non-reasoning 默认档）。

    llama.cpp 把思考文本放在 `delta.reasoning_content`、正文放在 `delta.content`；
    思考模型若把 max_tokens 烧在思考里，正文会空——这属于「思考档损伤格式」，
    不是模型质量失败，所以思考文本单独收、正文单独收。
    """
    messages = []
    if system:
        messages.append({"role": "system", "content": system})
    messages.append({"role": "user", "content": prompt})
    payload = {
        "model": model,
        "messages": messages,
        "stream": True,
        "max_tokens": max_tokens,
        "temperature": 0.2,
    }
    if thinking:
        payload["thinking"] = {"type": "enabled" if thinking == "on" else "disabled"}
    if no_thinking and thinking is None:
        payload["chat_template_kwargs"] = {"enable_thinking": False}
    req = urllib.request.Request(
        base_url.rstrip("/") + "/chat/completions",
        data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
        method="POST",
        headers={"Content-Type": "application/json", "Accept": "text/event-stream"},
    )
    start = time.perf_counter()
    first_at = None
    chunks: list[str] = []
    reasoning: list[str] = []
    usage = None
    with _open(req, timeout, allow_local) as resp:
        for raw in resp:
            line = raw.decode("utf-8", "replace").strip()
            if not line or not line.startswith("data:"):
                continue
            data = line[5:].strip()
            if data == "[DONE]":
                break
            try:
                event = json.loads(data)
            except Exception:
                continue
            if event.get("error"):
                raise RuntimeError(str(event["error"]))
            if isinstance(event.get("usage"), dict):
                usage = event["usage"]
            choices = event.get("choices") or []
            if choices:
                delta = choices[0].get("delta") or {}
                piece = delta.get("content") or ""
                think_piece = delta.get("reasoning_content") or ""
                if think_piece:
                    reasoning.append(think_piece)
                if piece:
                    if first_at is None:
                        first_at = time.perf_counter()
                    chunks.append(piece)
    end = time.perf_counter()
    text = "".join(chunks)
    tokens = estimate_tokens(text)
    decode_s = (end - first_at) if first_at else 0.0
    return {
        "text": text,
        "reasoning": "".join(reasoning),
        "ttft_ms": (first_at - start) * 1000 if first_at else None,
        "total_ms": (end - start) * 1000,
        "decode_tok_s": (tokens - 1) / decode_s if decode_s > 0 and tokens > 1 else None,
        "tokens_est": tokens,
        "usage": usage,
    }


def pss_mb(serial: str) -> int | None:
    try:
        out = subprocess.run(
            ["adb", "-s", serial, "shell", "dumpsys", "meminfo",
             "io.github.m0use001.planability:localai"],
            capture_output=True, text=True, timeout=15,
        ).stdout
        m = re.search(r"(?m)^\s*TOTAL\s+(\d+)", out) or re.search(r"TOTAL PSS:\s*(\d+)", out)
        if m:
            return int(int(m.group(1)) / 1024)
    except Exception:
        return None
    return None


def fake_chat(case: dict) -> dict:
    text = case.get("fake_answer") or FAKE_ANSWERS.get(case["id"], "")
    tokens = estimate_tokens(text)
    return {"text": text, "ttft_ms": 1.0, "total_ms": 2.0,
            "decode_tok_s": None, "tokens_est": tokens, "usage": None}


def load_cases(path: Path) -> list[dict]:
    data = json.loads(path.read_text(encoding="utf-8"))
    cases = data.get("cases", [])
    if not cases:
        raise SystemExit("cases 为空")
    for c in cases:
        for key in ("id", "checks"):
            if key not in c:
                raise SystemExit(f"case 缺字段 {key}: {c}")
        if "prompt" not in c and "context" not in c:
            raise SystemExit(f"case 缺 prompt 或 context: {c}")
    return cases


def summarize(rows: list[RunRow]) -> list[dict]:
    by_model: dict[str, list[RunRow]] = {}
    for r in rows:
        by_model.setdefault(r.model, []).append(r)
    out = []
    for model, items in by_model.items():
        ok = [r for r in items if r.passed]
        skipped = sum(1 for r in items if r.skipped)
        effective = len(items) - skipped
        ttfts = [r.ttft_ms for r in items if r.ttft_ms is not None]
        speeds = [r.decode_tok_s_est for r in items if r.decode_tok_s_est is not None]
        pss = [r.pss_after_mb for r in items if r.pss_after_mb is not None]
        out.append({
            "model": model,
            "cases": len(items),
            "passed": len(ok),
            "skipped": skipped,
            "pass_rate": len(ok) / effective * 100 if effective else 0,
            "avg_ttft_ms": statistics.mean(ttfts) if ttfts else None,
            "avg_decode_tok_s_est": statistics.mean(speeds) if speeds else None,
            "max_pss_mb": max(pss) if pss else None,
        })
    return out


def write_outputs(out_dir: Path, rows: list[RunRow], summary: list[dict],
                  meta: dict) -> None:
    out_dir.mkdir(parents=True, exist_ok=True)
    csv_path = out_dir / "results.csv"
    fields = list(asdict(rows[0]).keys()) if rows else [
        "model", "case", "category", "passed", "skipped", "checks", "ttft_ms", "total_ms",
        "output_chars", "output_tokens_est", "decode_tok_s_est", "pss_before_mb",
        "pss_after_mb", "error", "output",
    ]
    with csv_path.open("w", newline="", encoding="utf-8-sig") as f:
        w = csv.DictWriter(f, fieldnames=fields)
        w.writeheader()
        for r in rows:
            w.writerow(asdict(r))

    lines = [
        "# Planability 端侧模型评测",
        "",
        f"- 时间：{meta['time']}",
        f"- 端点：{meta['base_url']}",
        f"- 模式：{'fake 自测' if meta['fake'] else '真机/HTTP'}",
        f"- adb 采样：{meta['adb_serial'] or '未启用'}",
        f"- 用例：{meta['cases_path']}（{meta['case_count']} 条）",
        "",
        "> token/s 为字符估算（服务端未返回 usage），只用于同一轮横向比较。",
        "",
        "## 汇总",
        "",
        "| 模型 | 通过 | 跳过 | 通过率 | 平均 TTFT | 平均解码 tok/s(est) | 峰值 PSS |",
        "|---|---:|---:|---:|---:|---:|---:|",
    ]
    for s in summary:
        lines.append(
            f"| {s['model']} | {s['passed']}/{s['cases'] - s['skipped']} | {s['skipped']} | {s['pass_rate']:.0f}% | "
            f"{_fmt(s['avg_ttft_ms'], 'ms')} | {_fmt(s['avg_decode_tok_s_est'], '')} | "
            f"{_fmt(s['max_pss_mb'], 'MB')} |"
        )
    lines += ["", "## 明细", "",
              "| 模型 | 用例 | 通过 | TTFT | 解码 tok/s(est) | PSS | 失败项 / 输出 |",
              "|---|---|:---:|---:|---:|---:|---|"]
    for r in rows:
        detail = r.error or ("" if r.passed else _failing_checks(r.checks))
        if r.output and not r.passed:
            detail += " · out=" + r.output.replace("\n", " ")[:120]
        lines.append(
            f"| {r.model} | {r.case} | {'SKIP' if r.skipped else ('✓' if r.passed else '✗')} | "
            f"{_fmt(r.ttft_ms, 'ms')} | {_fmt(r.decode_tok_s_est, '')} | "
            f"{_fmt(r.pss_after_mb, 'MB')} | {detail.replace('|', '/')} |"
        )
    lines += ["", f"原始结果：`{csv_path.name}`", ""]
    (out_dir / "report.md").write_text("\n".join(lines), encoding="utf-8")


def _fmt(v, unit: str) -> str:
    return "-" if v is None else (f"{v:.0f}{unit}" if isinstance(v, (int, float)) else str(v))


def _failing_checks(raw: str) -> str:
    try:
        checks = json.loads(raw)
        fails = [c.get("kind", "?") for c in checks if not c.get("passed")]
        return "失败: " + ", ".join(fails) if fails else ""
    except Exception:
        return ""


def main() -> int:
    ap = argparse.ArgumentParser(description="Planability 端侧模型评测 runner")
    ap.add_argument("--base-url", default="http://127.0.0.1:18181/v1")
    ap.add_argument("--allow-local", action="store_true",
                    help="允许本机 adb forward 环回端点（开发用）")
    ap.add_argument("--models", nargs="*", default=None,
                    help="模型 id（GenieX CATALOG 的 pullName）")
    ap.add_argument("--cases", default=str(Path(__file__).with_name("cases.json")))
    ap.add_argument("--out", default=None)
    ap.add_argument("--adb-serial", default=None,
                    help="启用 PSS 采样，例如 ◆")
    ap.add_argument("--timeout", type=float, default=600)
    ap.add_argument("--fake", action="store_true",
                    help="不连手机，用预设答案自测 runner/grader")
    ap.add_argument("--no-select", action="store_true",
                    help="不调用 /v1/local/select（由 App 手动切模型）")
    ap.add_argument("--thinking", choices=["off", "on"], default=None,
                    help="端侧思考开关：off 显式关闭，on 显式开启；省略保持引擎默认")
    ap.add_argument("--profile",
                    choices=["non-reasoning", "low", "medium", "high", "ultra"],
                    default=None,
                    help="端侧统一档位；不支持时该模型锁档跳过，不静默降级")
    ap.add_argument("--plain", action="store_true",
                    help="普通 OpenAI 兼容端点（PC 侧 llama-server 等）：不查 /v1/local/status、不切模型")
    args = ap.parse_args()
    if args.profile and args.thinking:
        ap.error("--profile 与 --thinking 互斥：档位测试不要同时覆盖思考开关")

    cases = load_cases(Path(args.cases))
    models = args.models or (["fake"] if args.fake else DEFAULT_MODELS)
    out_dir = Path(args.out or f"tools/model-eval/results/{datetime.now():%Y%m%d-%H%M%S}")
    rows: list[RunRow] = []

    if not args.fake and not args.plain:
        st = local_status(args.base_url, args.allow_local)
        if st is None:
            print("✗ 连不上 /v1/local/status；先开 App 端侧引擎，并 adb forward tcp:18181 tcp:18181；"
                  "本机端点需加 --allow-local", file=sys.stderr)
            return 2
        present = set(st.get("present") or [])
        print("端点在线；已下载：", ", ".join(sorted(present)) or "（无）")

    for model in models:
        if not args.fake and not args.no_select and not args.plain:
            ok, err = select_model(args.base_url, model, args.allow_local)
            if not ok:
                print(f"✗ 切换 {model} 失败：{err}", file=sys.stderr)
        if not args.fake and args.profile:
            ok, err = set_profile(args.base_url, args.profile, args.allow_local)
            if not ok:
                print(f"⊘ {model} 不支持档位 {args.profile}，锁档跳过：{err}", file=sys.stderr)
                continue
        if not args.fake and not args.plain:
            st = local_status(args.base_url, args.allow_local) or {}
            if model not in (st.get("present") or []):
                print(f"⚠ {model} 未下载，跳过（App 模型页点下载）", file=sys.stderr)
        print(f"== {model}")
        for case in cases:
            prompt = build_prompt(case)
            max_tokens = int(case.get("max_tokens", 384))
            before = pss_mb(args.adb_serial) if args.adb_serial else None
            error = ""
            meta = {"text": "", "ttft_ms": None, "total_ms": None,
                    "decode_tok_s": None, "tokens_est": 0}
            if args.fake:
                meta = fake_chat(case)
            else:
                try:
                    meta = stream_chat(args.base_url, model, prompt, max_tokens,
                                       case.get("system"), args.timeout, args.allow_local,
                                       args.thinking)
                except Exception as e:
                    error = f"{type(e).__name__}: {e}"
            after = pss_mb(args.adb_serial) if args.adb_serial else None
            text = meta.get("text") or ""
            # 引擎上下文上限不是模型质量失败：单独记跳过，不进通过率分母。
            engine_cap = "prompt too long" in error.lower() or "context length" in error.lower()
            passed, checks = grade(text, case.get("checks", [])) if not error and not engine_cap else (
                False, [])
            row = RunRow(
                model=model,
                case=case["id"],
                category=case.get("category", ""),
                passed=passed,
                skipped=engine_cap,
                checks=json.dumps([asdict(c) for c in checks], ensure_ascii=False),
                ttft_ms=meta.get("ttft_ms"),
                total_ms=meta.get("total_ms"),
                output_chars=len(text),
                output_tokens_est=round(meta.get("tokens_est") or 0, 1),
                decode_tok_s_est=meta.get("decode_tok_s"),
                pss_before_mb=before,
                pss_after_mb=after,
                error=error,
                output=text,
            )
            rows.append(row)
            mark = 'SKIP' if engine_cap else ('✓' if passed else '✗')
            print(f"  {mark:<5} {row.case:<20} "
                  f"ttft={_fmt(row.ttft_ms, 'ms')} decode={_fmt(row.decode_tok_s_est, '')}")
            if error:
                print("    " + error)

    summary = summarize(rows)
    meta = {
        "time": datetime.now().isoformat(timespec="seconds"),
        "base_url": args.base_url,
        "fake": args.fake,
        "adb_serial": args.adb_serial,
        "cases_path": str(args.cases),
        "case_count": len(cases),
        "thinking": args.thinking,
        "profile": args.profile,
    }
    write_outputs(out_dir, rows, summary, meta)
    print(f"\n报告：{out_dir / 'report.md'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
