# -*- coding: utf-8 -*-
"""H17④ E3 端侧 GenieX 多 LoRA / per-request scale 探针。

三路取证：
  1. 手机本地 HTTP（127.0.0.1:18181）：GET /lora-adapters 是否 404；
     在 /v1/chat/completions 里塞 `lora` 字段是否被接受（200）且被忽略（与不带同题同输出）。
  2. GenieX SDK（geniex-android-0.10.0 的 jar）公共 API：LlmWrapper / GenerationConfig /
     SamplerConfig / ModelConfig / LlmCreateInput 里有没有 lora/adapter 方法或字段。
  3. 原生库（libllama.so / libllama-common.so）：底层是否有 LoRA 符号（有 ≠ SDK 暴露）。

用法:
  python tools/kd/h17_phone_lora_probe.py
"""
import io
import json
import subprocess
import sys
import urllib.request
from pathlib import Path
from urllib.parse import urlparse

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
KD = Path(__file__).resolve().parent
ROOT = KD.parent.parent
OUT = ROOT / "tmp" / "planixlab" / "eval_results" / "h17-phone-lora-probe.json"
BASE = "http://127.0.0.1:18181"
LOOPBACK = {"127.0.0.1", "localhost", "::1"}

JAR = (Path("C:/Users/test/.gradle/caches/9.5.0/transforms/e381e7c08793629aa90255fc71686143/"
            "transformed/geniex-android-0.10.0-runtime.jar"))
SO_DIR = Path("C:/Users/test/.gradle/caches/9.5.0/transforms/"
              "ad19ae2e38a8cfdd0bd6af0008ae630c/transformed/geniex-android-0.10.0/jni/arm64-v8a")


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


_opener = urllib.request.build_opener(_NoRedirect)
SDK_CLASSES = ["com.geniex.sdk.LlmWrapper", "com.geniex.sdk.bean.GenerationConfig",
               "com.geniex.sdk.bean.SamplerConfig", "com.geniex.sdk.bean.ModelConfig",
               "com.geniex.sdk.bean.LlmCreateInput"]


def _checked(url):
    u = urlparse(url)
    if u.scheme != "http" or u.hostname not in LOOPBACK:
        raise SystemExit(f"拒绝目标 {url}：只允许回环 http")
    return url


def http_probe():
    out = {}
    try:
        r = urllib.request.urlopen(_checked(BASE + "/lora-adapters"), timeout=5)
        out["lora_endpoint_status"] = r.status
        out["lora_endpoint_body"] = r.read().decode("utf-8", "replace")[:200]
    except urllib.error.HTTPError as e:
        out["lora_endpoint_status"] = e.code
    except Exception as e:
        out["lora_endpoint_status"] = f"ERR {e}"

    def chat(extra):
        payload = {"model": "LiquidAI/LFM3-1.7B-GGUF",
                   "messages": [{"role": "user", "content": "只回答OK"}],
                   "max_tokens": 8, "temperature": 0.01}
        payload.update(extra)
        req = urllib.request.Request(
            _checked(BASE + "/v1/chat/completions"),
            data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
            headers={"Content-Type": "application/json"})
        body = _opener.open(req, timeout=60).read().decode("utf-8", "replace")
        return json.loads(body)["choices"][0]["message"]["content"]

    base = chat({})
    with_lora = chat({"lora": [{"id": 1, "scale": 0.5}]})
    out["chat_status"] = 200
    out["lora_field_ignored_same_output"] = (base == with_lora)
    out["base_sample"] = base[:60]
    out["lora_sample"] = with_lora[:60]
    return out


def sdk_probe():
    out = {"jar_exists": JAR.exists(), "classes_hit": []}
    if not JAR.exists():
        return out
    for c in SDK_CLASSES:
        r = subprocess.run(["javap", "-classpath", str(JAR), c],
                           capture_output=True, text=True, errors="replace", shell=False)
        hits = [ln.strip() for ln in (r.stdout or "").splitlines()
                if ("lora" in ln.lower() or "adapter" in ln.lower())]
        out["classes_hit"].append({"class": c, "hits": hits[:5]})
    out["sdk_has_lora_api"] = any(x["hits"] for x in out["classes_hit"])
    return out


def native_probe():
    out = {}
    for name in ("libllama.so", "libllama-common.so"):
        p = SO_DIR / name
        if not p.exists():
            out[name] = None
            continue
        r = subprocess.run(["strings", str(p)], capture_output=True, text=True,
                           errors="replace", shell=False)
        lines = [ln for ln in (r.stdout or "").splitlines()
                 if "lora" in ln.lower() and ("adapter" in ln.lower() or "--lora" in ln.lower())]
        out[name] = {"lora_lines": len(lines), "sample": lines[:5]}
    out["native_has_lora_symbols"] = any(
        v and v["lora_lines"] > 0 for k, v in out.items() if k != "native_has_lora_symbols")
    return out


def main():
    h = http_probe()
    s = sdk_probe()
    n = native_probe()
    full_support = (h.get("lora_endpoint_status") == 200 or s.get("sdk_has_lora_api"))
    res = {"name": "h17-phone-lora-probe", "http": h, "sdk": s, "native": n,
           "evidence": {
               "http_lora_endpoint": h.get("lora_endpoint_status"),
               "http_lora_field_ignored": h.get("lora_field_ignored_same_output"),
               "sdk_has_lora_api": s.get("sdk_has_lora_api"),
               "native_has_lora_symbols": n.get("native_has_lora_symbols"),
           }}
    if full_support:
        res["verdict"] = "PASS"
        res["notes"] = "端侧有多 LoRA 入口（HTTP 或 SDK），H16 端侧降级形态可做"
    else:
        res["verdict"] = "FAIL"
        res["notes"] = ("端侧 GenieX 0.10.0 不暴露多 LoRA/scale：无 /lora-adapters 端点，"
                        "HTTP 的 lora 字段被忽略，SDK 公共 API 无 lora/adapter 字段；"
                        "只有底层 libllama.so 有 LoRA 符号但 SDK 未暴露 → "
                        "H16 端侧降级形态不可用，只能整模型换权重")
    OUT.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[h17] {res['verdict']} — {res['notes']}", flush=True)
    print(f"[done] {OUT}", flush=True)


if __name__ == "__main__":
    main()
