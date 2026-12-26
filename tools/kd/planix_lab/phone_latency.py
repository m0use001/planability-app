# -*- coding: utf-8 -*-
"""真机端侧延迟探针（Planability 内置 GenieX server，2026-12-17）。

**为什么要有**：Planix-Lab 的所有延迟数字都来自 RTX 5060（GPU 口径），但**目标平台是
手机 NPU**——X2 记忆宫殿 / X9 超级压缩器的验收口径都是真机（TTFT / decode tok/s /
KV 与内存）。没有真机数字，架构层面的 prefill/解码优化就没有落点。

复用**已存在**的端侧能力（不新装 app、不改日用机数据）：
  - Planability debug 包已在手机（`io.github.m0use001.planability`），内含 GenieX 集成
    （`com.qualcomm.qti:geniex-android`，独立进程 `:localai` 起 OpenAI 兼容 server）
  - server 监听 `127.0.0.1:18181` → `adb forward` 后电脑直连
  - `/v1/chat/completions` 支持 `compute` = npu/gpu/hybrid/cpu → **可 A/B 算力后端**

测量项：
  - **TTFT**（首 chunk 到达时延）= prefill 墙
  - **decode tok/s** = (chunk 数 − 1) / (总时长 − TTFT)（流式每 chunk 一个 token）
  - **长上下文上限**：按 prompt 长度扫描，找到 `Input prompt too long` 边界
  - **PSS 内存**（adb dumpsys meminfo）→ 端侧真实占用（KV 墙的真机数字）

安全约束（Mimosa SSRF 规则）：端点是**固定字面量回环 URL**，不接受外部输入拼接；
请求前校验 scheme=http + 主机在回环白名单；**禁重定向**。

用法:
  python phone_latency.py --models LiquidAI/LFM3-1.7B-GGUF --compute npu
  python phone_latency.py --models LiquidAI/LFM3-1.7B-GGUF --compute npu,cpu
  python phone_latency.py --prompt-scan 1k,4k,8k,16k
产物: tmp/planixlab/eval_results/phone-latency.json
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

LAB = Path(__file__).resolve().parent
ROOT = LAB.parent.parent.parent
OUT_DIR = ROOT / "tmp" / "planixlab" / "eval_results"

SERIAL = os.environ.get("PLANABILITY_SERIAL", "◆")
# 固定字面量回环端点（不接受外部输入拼接）
CHAT_URL = "http://127.0.0.1:18181/v1/chat/completions"
MODELS_URL = "http://127.0.0.1:18181/v1/models"
ALLOWED_HOSTS = {"127.0.0.1", "localhost"}
PKG = "io.github.m0use001.planability"


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """禁重定向：避免端点被劫持后把请求引到别处。"""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise urllib.error.HTTPError(req.full_url, code, "redirect blocked",
                                     headers, fp)


_OPENER = urllib.request.build_opener(_NoRedirect)


def _assert_local(url: str):
    """只允许回环 http 端点（字面量常量）。"""
    p = urllib.parse.urlparse(url)
    if p.scheme != "http":
        raise SystemExit(f"拒绝非 http 端点：{p.scheme}")
    if p.hostname not in ALLOWED_HOSTS:
        raise SystemExit(f"拒绝非回环主机：{p.hostname}")
    return url


def adb(*args, timeout=60):
    return subprocess.run(["adb", "-s", SERIAL, *args], capture_output=True,
                          text=True, timeout=timeout)


def ensure_forward():
    """adb forward tcp:18181 → 手机 18181（幂等）；反向也建一条方便手机内自测。"""
    adb("forward", "tcp:18181", "tcp:18181")
    adb("reverse", "tcp:18181", "tcp:18181")


def pss_mb():
    """真机 PSS 内存（MB）——端侧真实占用。"""
    r = adb("shell", "dumpsys", "meminfo", PKG)
    for line in (r.stdout or "").splitlines():
        if "TOTAL PSS" in line:
            try:
                return round(int(line.split(":")[1].strip().split()[0]) / 1024, 1)
            except Exception:  # noqa: BLE001
                return None
    return None


def make_prompt(n_tokens):
    """确定性长 prompt（中文 filler + 末尾问题），用于长上下文上限扫描。

    12-17 修：原估算 `n_tokens // 12` 把 base 当 12 字（实际 44 字）→ 4096 档
    实际 ~15k 字 → 超 Qwen3-0.6B 的 nCtx=8192 → llama_kv_cache SIGABRT
    （真机 RemoteDisconnected）。中文 ~1 字 ≈ 1 token → 按 len(base) 估算。
    """
    base = ("这是一段用于测量长上下文性能的确定性填充文本。"
            "模型需要从中检索关键信息并回答问题。")
    n = max(1, n_tokens // len(base))
    return base * n + "\n请只回答：测试通过。"


def chat(model, prompt, max_tokens=64, compute=None, stream=True, timeout=300):
    body = {"model": model,
            "messages": [{"role": "user", "content": prompt}],
            "max_tokens": max_tokens,
            # GenieX 把 temperature=0 当「未设置」→ 用 0.01 + top_k=1 走贪心
            "temperature": 0.01, "top_k": 1, "stream": stream}
    if compute:
        body["compute"] = compute
    url = _assert_local(CHAT_URL)
    req = urllib.request.Request(
        url, data=json.dumps(body).encode("utf-8"),
        headers={"Content-Type": "application/json"})
    t0 = time.time()
    first = None
    chunks = 0
    text = ""
    err = None
    try:
        with _OPENER.open(req, timeout=timeout) as r:
            for raw in r:
                s = raw.decode("utf-8", "replace").strip()
                if not s.startswith("data:"):
                    continue
                if "[DONE]" in s:
                    break
                chunks += 1
                if first is None:
                    first = time.time() - t0
                try:
                    d = json.loads(s[5:].strip())
                except Exception:  # noqa: BLE001
                    continue
                for ch in (d.get("choices") or []):
                    text += (ch.get("delta") or {}).get("content") or ""
    except urllib.error.HTTPError as e:
        err = f"HTTP {e.code}: {e.read().decode('utf-8', 'replace')[:200]}"
    except Exception as e:  # noqa: BLE001
        err = f"{type(e).__name__}: {e}"
    total = time.time() - t0
    dec = (total - first) if first else 0.0
    rec = {"ttft_s": round(first, 4) if first else None,
           "total_s": round(total, 4),
           "out_chunks": chunks,
           "decode_tps": round((chunks - 1) / dec, 2) if first and dec > 0.01 else None,
           "text": text[:120]}
    if err:
        rec["error"] = err
    return rec


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--models", default="LiquidAI/LFM3-1.7B-GGUF",
                    help="逗号分隔的 model id（/v1/models 里有的）")
    ap.add_argument("--compute", default="npu",
                    help="逗号分隔：npu,gpu,hybrid,cpu（GenieX 算力后端）")
    ap.add_argument("--max-tokens", type=int, default=64)
    ap.add_argument("--repeat", type=int, default=2)
    ap.add_argument("--prompt-scan", default="",
                    help="长上下文扫描档位，如 1k,4k,8k,16k（prompt token 数）")
    ap.add_argument("--out", default="")
    args = ap.parse_args()

    ensure_forward()
    models = [m.strip() for m in args.models.split(",") if m.strip()]
    computes = [c.strip() for c in args.compute.split(",") if c.strip()]
    scan = []
    for x in args.prompt_scan.split(","):
        x = x.strip().lower()
        if not x:
            continue
        mult = {"k": 1024, "m": 1024 * 1024}.get(x[-1], 1024)
        try:
            scan.append(int(float(x[:-1]) * mult) if x[-1] in "km" else int(x))
        except ValueError:
            pass

    # 端点自检
    try:
        with _OPENER.open(_assert_local(MODELS_URL), timeout=15) as r:
            available = [m["id"] for m in
                         (json.loads(r.read().decode()).get("data") or [])]
    except Exception as e:  # noqa: BLE001
        print(f"[phone] 端点不可达：{type(e).__name__}: {e}")
        print("[phone] 排查：① 手机上 Planability 是否在跑 ② local.engine=1 ③ adb forward")
        raise SystemExit(2)
    print(f"[phone] 端点 OK，已下载模型 {available}", flush=True)

    rows = []
    for model in models:
        if model not in available:
            print(f"[phone] 跳过 {model}：手机未下载（/v1/models 里没有）", flush=True)
            continue
        for compute in computes:
            prompt = make_prompt(256)
            warm = chat(model, prompt, max_tokens=8, compute=compute)
            for i in range(max(1, args.repeat)):
                rec = chat(model, prompt, max_tokens=args.max_tokens, compute=compute)
                rec.update({"model": model, "compute": compute, "repeat": i,
                            "pss_mb": pss_mb()})
                rows.append(rec)
                print(f"[phone] {model} [{compute}] r{i}: ttft={rec['ttft_s']}s "
                      f"decode={rec['decode_tps']} tok/s pss={rec['pss_mb']}MB "
                      f"err={rec.get('error', '')[:60]}", flush=True)
            if warm.get("error"):
                print(f"[phone] 预热即失败 {model}[{compute}]: {warm['error'][:120]}",
                      flush=True)

    # 长上下文上限扫描
    scan_rows = []
    if scan:
        model = models[0]
        compute = computes[0]
        for n in scan:
            r = chat(model, make_prompt(n), max_tokens=16, compute=compute,
                     timeout=600)
            r.update({"model": model, "compute": compute, "prompt_tokens": n})
            scan_rows.append(r)
            print(f"[phone] scan prompt={n:>7} tok: ttft={r['ttft_s']}s "
                  f"err={r.get('error', '')[:80]}", flush=True)
            if r.get("error"):
                break   # 过了上限就别再试了

    res = {"serial": SERIAL,
           "created": time.strftime("%Y-%m-%dT%H:%M:%S"),
           "models_available": available,
           "rows": rows, "scan": scan_rows}
    out = Path(args.out) if args.out else (OUT_DIR / "phone-latency.json")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] -> {out}", flush=True)


if __name__ == "__main__":
    main()
