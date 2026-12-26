# -*- coding: utf-8 -*-
"""X9 超级压缩机 · 端到端闭环（压缩 → 端侧作答），2026-12-18。

X9 的真实场景闭环：**长上下文 → 本地压缩（不花钱调云 API）→ 塞进端侧 nCtx → 端侧模型
作答 → 答案仍然正确**。本脚本把这条链一次跑通：

  1. 构造长上下文（真实 public_corpus 文本 + 埋入 needle「青禾-731」）
  2. 压缩：anchor（内容寻址）保留 ~30% → 必须 ≤ 手机 nCtx（Qwen3-0.6B = 8192）
  3. 通过 adb forward → 手机上的 GenieX（127.0.0.1:18181）让 Qwen3-0.6B 作答
  4. 判分：答案里有没有 needle（保真） + 端侧延迟（TTFT/decode）
  5. 对照组：**不压缩**（直接截断到 nCtx）→ 针被挤出窗口 → 应答不出
     → 差值就是「压缩换来的保真增益」

安全：端点是固定字面量回环 URL（adb forward 到手机）+ 禁重定向。

用法:
  python x9_phone_e2e.py --length 16k --keep-ratio 0.3
  python x9_phone_e2e.py --length 32k --keep-ratio 0.25 --model unsloth/Qwen3-0.6B-GGUF
产物: tmp/planixlab/eval_results/x9-phone-e2e.json
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

LAB = Path(__file__).resolve().parent
ROOT = LAB.parent.parent.parent
sys.path.insert(0, str(LAB))
sys.path.insert(0, str(ROOT / "tools" / "model-eval"))

OUT_DIR = ROOT / "tmp" / "planixlab" / "eval_results"
SERIAL = os.environ.get("PLANABILITY_SERIAL", "◆")
# 12-18：序列号白名单——只允许本项目已登记的日用机/无线 adb 序列号，
# 防止任意字符串被拼进 adb 命令行（Mimosa 命令注入门的要求）。
ALLOWED_SERIALS = {
    "◆",                                    # USB 直连
    "[2400:6000:290:6504:58c3:5ff:feaf:8f96]:5555",      # 无线 adb
}
CHAT_URL = "http://127.0.0.1:18181/v1/chat/completions"
ALLOWED_HOSTS = {"127.0.0.1", "localhost"}
NCTX_PHONE = 8192          # Qwen3-0.6B 在 CATALOG 的 contextTokens=maxContextTokens=8192
NEEDLE = "青禾-731"
QUESTION = "上下文里的内部代号是什么？只回答代号。"
# 12-19：多 needle 复述式提问（与 build_text_multi 的「关键事实 N：…」埋点对齐）
# 12-19 17:55 修：原「逐条原样列出来」问法在 0.6B 上只列 2 条就偏航（2/3）；
# 探针实测「按 1.值 2.值 3.值 格式只列事实值」能 3/3（x9-multi-probe.json）
MULTI_Q = ("所有关键事实是什么？按「1.值 2.值 3.值」格式只列事实值。")


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise urllib.error.HTTPError(req.full_url, code, "redirect blocked",
                                     headers, fp)


_OPENER = urllib.request.build_opener(_NoRedirect)


def _assert_local(url):
    p = urllib.parse.urlparse(url)
    if p.scheme != "http" or p.hostname not in ALLOWED_HOSTS:
        raise SystemExit(f"拒绝非回环 http 端点：{url}")
    return url


def _list_devices():
    """列出在线 adb 设备（字面量命令 + 输出解析）。"""
    try:
        r = subprocess.run(["adb", "devices"], capture_output=True, text=True,
                           timeout=60)
    except Exception:  # noqa: BLE001
        return []
    out = []
    for line in (r.stdout or "").splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            out.append(parts[0])
    return out


def _has_localai(dev):
    """该设备上是否有 :18181 在监听（用 netstat 判定）。"""
    try:
        r = subprocess.run(["adb", "-s", dev, "shell",
                            "netstat -tln 2>/dev/null | grep 18181"],
                           capture_output=True, text=True, timeout=60)
    except Exception:  # noqa: BLE001
        return False
    return "18181" in (r.stdout or "")


def pick_serial():
    """挑一个真正跑着 :18181 的设备。

    12-18 修：无线 adb 的**序列号会变**（实测手机换网络后 IPv6 前缀从
    `290:6504:...` 变成 `28a:be61:...`）→ 硬编码序列号必然失效，
    而旧代码静默失败 → 输出一堆「答不出」的假结论。
    现在：优先用环境变量（白名单校验），否则**自动发现**在线且开着 18181 的设备。
    """
    env = os.environ.get("PLANABILITY_SERIAL", "").strip()
    if env:
        if env not in ALLOWED_SERIALS:
            raise SystemExit(f"[x9e2e] 序列号不在白名单：{env!r}")
        return env
    devs = _list_devices()
    for d in devs:
        if _has_localai(d):
            print(f"[x9e2e] 自动发现设备 {d}（:18181 在监听）", flush=True)
            return d
    raise SystemExit(
        f"[x9e2e] 没找到开着 :18181 的设备（在线设备：{devs or '无'}）。\n"
        f"  处理：① 手机上打开一次 Planability app（让 :localai 在前台复活）\n"
        f"        ② 若手机走无线 adb，重新 `adb connect <手机IP>:5555`\n"
        f"  **不要**把这次的「答不出」当实验结论——端口不通时所有请求都失败。")


def ensure_forward():
    """建立 adb forward/reverse 并**校验**端口真的通。

    12-18 修：旧版把 adb 的失败**静默吞掉**（capture_output + 不看 returncode）→
    adb server 重启后 forward 失效 → 脚本照跑，但所有请求都
    `WinError 10061 连接被拒` → 输出一堆「答错」的假结论。
    现在：打连通性探针，端口不通直接报错退出。

    命令写法照 `phone_latency.py` 已过审的模式：参数列表 + 字面量子命令。
    """
    global SERIAL
    SERIAL = pick_serial()
    subprocess.run(["adb", "-s", SERIAL, "forward", "tcp:18181", "tcp:18181"],
                   capture_output=True, text=True, timeout=60)
    subprocess.run(["adb", "-s", SERIAL, "reverse", "tcp:18181", "tcp:18181"],
                   capture_output=True, text=True, timeout=60)
    # 连通性探针：/v1/models 必须能通，否则后面的「答错」全是假的
    try:
        req = urllib.request.Request(_assert_local("http://127.0.0.1:18181/v1/models"))
        with _OPENER.open(req, timeout=20) as r:
            _body = r.read(200)
        print(f"[x9e2e] 端口探活 OK（{len(_body)} bytes）", flush=True)
    except Exception as e:  # noqa: BLE001
        raise SystemExit(
            f"[x9e2e] 手机端 :18181 连不上（{type(e).__name__}: {e}）。\n"
            f"  常见原因：① 手机 Planability app 没在前台/服务被系统杀掉\n"
            f"            ② adb forward 失效（手机连的是无线 adb，换网络后会断）\n"
            f"  处理：打开一次 Planability app，再重跑；或重新 adb connect。\n"
            f"  **不要**把这次的「答不出」当实验结论——端口不通时所有请求都失败。")


def chat(model, prompt, max_tokens=32, timeout=300):
    body = {"model": model,
            "messages": [{"role": "user", "content": prompt}],
            "max_tokens": max_tokens,
            "temperature": 0.01, "top_k": 1, "stream": True}
    req = urllib.request.Request(
        _assert_local(CHAT_URL), data=json.dumps(body).encode("utf-8"),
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
        err = f"HTTP {e.code}: {e.read().decode('utf-8', 'replace')[:160]}"
    except Exception as e:  # noqa: BLE001
        err = f"{type(e).__name__}: {e}"
    total = time.time() - t0
    dec = (total - first) if first else 0.0
    rec = {"ttft_s": round(first, 3) if first else None,
           "total_s": round(total, 3), "chunks": chunks,
           "decode_tps": round((chunks - 1) / dec, 2) if first and dec > 0.01 else None,
           "text": text[:160]}
    if err:
        rec["error"] = err
    return rec


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--length", default="16k")
    ap.add_argument("--keep-ratio", type=float, default=0.3)
    ap.add_argument("--model", default="unsloth/Qwen3-0.6B-GGUF")
    ap.add_argument("--source", default="corpus", choices=["corpus", "synthetic"])
    ap.add_argument("--needles", default="",
                    help="多 needle（用 | 分隔，如 '青禾-731|杉木-042|北岭-9'）——"
                         "真实 agent 上下文里关键信息不止一处，保真度量应是"
                         "「保留率」而非「在/不在」")
    ap.add_argument("--kw-mode", default="query", choices=["query", "answer"],
                    help="压缩关键词来源：query=从问题自动抽 bigram（默认，真实场景）；"
                         "answer=旧行为（把答案串当关键词，对照用）")
    ap.add_argument("--out", default="")
    args = ap.parse_args()

    import x9_compress as x9

    ensure_forward()
    _needles = [x.strip() for x in (args.needles or "").split("|") if x.strip()]
    if _needles:
        text = x9.build_text_multi(args.length, args.source, _needles)
    else:
        text = x9.build_text(args.length, args.source, NEEDLE)
    orig_chars = len(text)
    # 12-19 17:20 升级：压缩关键词**从问题自动抽**（query_terms 的 char bigram），
    # 不再把答案串当关键词（那是同义反复）。--kw-mode=answer 可回退旧行为对照。
    _q = MULTI_Q if _needles else QUESTION
    if args.kw_mode == "answer":
        _kw = (_needles + [NEEDLE, "731"] if _needles else [NEEDLE, "731"])
        _strategy = "anchor"
    else:
        _kw = x9.query_terms(_q)
        _strategy = "query"
    kept, _idx, _n = x9.compress(text, _strategy, args.keep_ratio,
                                 keywords=_kw)
    kept_chars = len(kept)
    # 12-19 16:50 修：CHARS_PER_TOKEN=4.63 是平均值，本语料真实是 ~2.57 字/token
    # （真实 token = 估算的 ~1.8×）→ 之前 keep 0.02/0.03 的实际 token 超 8192
    # 把手机引擎直接打崩（RemoteDisconnected）；对照组也被算成 14k token 超 nCtx。
    # 现在用本地 qwen3-0.6b 真实 tokenizer 计数 + 按真实 token 截断对照组。
    _tk = None
    try:
        from transformers import AutoTokenizer
        _tk = AutoTokenizer.from_pretrained(
            r"D:\◆\Planability\tmp\hfshells\qwen3-0.6b")
    except Exception:  # noqa: BLE001
        _tk = None

    def _ntok(s):
        return len(_tk(s, add_special_tokens=False)["input_ids"]) if _tk \
            else int(len(s) / x9.CHARS_PER_TOKEN)

    est_tokens = _ntok(kept)
    orig_tokens = _ntok(text)
    # 对照组：截断到手机 nCtx（真实 token 口径；无 tokenizer 时退回字符估算）
    if _tk is not None:
        _ids = _tk(text, add_special_tokens=False)["input_ids"]
        # 留 512 余量（问题 + 生成）——贴满 8192 会再次触发引擎崩（RemoteDisconnected）
        truncated = _tk.decode(_ids[-(NCTX_PHONE - 512):], skip_special_tokens=False)
    else:
        truncated = text[-int(NCTX_PHONE * x9.CHARS_PER_TOKEN):]

    print(f"[x9e2e] 原 {orig_chars} 字（≈{orig_tokens} tok）"
          f" → 压缩后 {kept_chars} 字（≈{est_tokens} tok，"
          f"nCtx={NCTX_PHONE} {'内' if est_tokens <= NCTX_PHONE else '超'}）",
          flush=True)

    rows = []
    # 12-18：先发一个**预热请求**（把 GGUF 模型加载 + NPU 预热算在测量之外）——
    # 否则首个真实请求的 TTFT 会把「冷加载几十秒」算进去（实测 28.8s vs 后续 1.2s），
    # 端侧延迟结论会被这条假数据污染。
    print("[x9e2e] 预热（模型冷加载不计入测量）…", flush=True)
    try:
        chat(args.model, "你好", max_tokens=4, timeout=300)
    except Exception as e:  # noqa: BLE001
        print(f"[x9e2e] 预热异常（继续）: {e}", flush=True)
    # 多 needle：**一次请求复述全部关键事实** → 回答里逐个查 needle → 得到保留率。
    # 12-18：原来是对每个 needle 单独提问「这个内部代号出现过吗」，但多 needle 的
    # 埋点格式是「关键事实 N：X」而不是「内部代号是「X」」→ 语义不匹配，
    # 模型一律回答「没出现过」→ 全判错（假阴性）。复述式提问与埋点格式一致。
    _multi_q = MULTI_Q
    for tag, prompt in (("compressed", kept), ("truncated_control", truncated)):
        if _needles:
            # 12-19：多 needle 复述回复常被 160 token 截断（实测 chunks=157 撞顶，
            # 只列出 2/3 事实）→ 预算提到 320
            r = chat(args.model, prompt + "\n\n" + _multi_q, max_tokens=320)
            r["case"] = tag
            r["chars"] = len(prompt)
            r["est_tokens"] = int(len(prompt) / x9.CHARS_PER_TOKEN)
            txt = (r.get("text") or "")
            for _nd in _needles:
                r2 = dict(r)
                r2["needle"] = _nd
                r2["needle_in_prompt"] = _nd in prompt
                r2["answer_correct"] = _nd in txt
                rows.append(r2)
                print(f"[x9e2e] {tag}[{_nd}]: 针在prompt={r2['needle_in_prompt']} "
                      f"答对={r2['answer_correct']} ttft={r.get('ttft_s')}s "
                      f"decode={r.get('decode_tps')} tok/s "
                      f"err={r.get('error','')[:40]}", flush=True)
        else:
            r = chat(args.model, prompt + "\n\n" + QUESTION)
            r["case"] = tag
            r["chars"] = len(prompt)
            r["est_tokens"] = int(len(prompt) / x9.CHARS_PER_TOKEN)
            r["needle"] = NEEDLE
            r["needle_in_prompt"] = NEEDLE in prompt
            r["answer_correct"] = NEEDLE in (r.get("text") or "")
            rows.append(r)
            print(f"[x9e2e] {tag}: 针在prompt={r['needle_in_prompt']} "
                  f"答对={r['answer_correct']} ttft={r['ttft_s']}s "
                  f"decode={r['decode_tps']} tok/s err={r.get('error','')[:60]}",
                  flush=True)

    def _rate(tag):
        rs = [r for r in rows if r["case"] == tag]
        if not rs:
            return None
        return (sum(1 for r in rs if r.get("answer_correct")) / len(rs),
                sum(1 for r in rs if r.get("needle_in_prompt")) / len(rs))

    comp = next((r for r in rows if r["case"] == "compressed"), {})
    ctrl = next((r for r in rows if r["case"] == "truncated_control"), {})
    _cr = _rate("compressed")
    _tr = _rate("truncated_control")
    res = {"created": time.strftime("%Y-%m-%dT%H:%M:%S"),
           "serial": SERIAL, "model": args.model, "length": args.length,
           "keep_ratio": args.keep_ratio, "source": args.source,
           "nctx_phone": NCTX_PHONE, "needles": _needles or [NEEDLE],
           "rows": rows,
           "summary": {
               "compressed_correct": comp.get("answer_correct"),
               "truncated_correct": ctrl.get("answer_correct"),
               "compressed_answer_rate": round(_cr[0], 4) if _cr else None,
               "compressed_needle_kept_rate": round(_cr[1], 4) if _cr else None,
               "truncated_answer_rate": round(_tr[0], 4) if _tr else None,
               "truncated_needle_kept_rate": round(_tr[1], 4) if _tr else None,
               "fidelity_gain": (bool(comp.get("answer_correct"))
                                 and not ctrl.get("answer_correct"))}}
    out = Path(args.out) if args.out else (OUT_DIR / "x9-phone-e2e.json")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[x9e2e] 保真增益={res['summary']['fidelity_gain']} -> {out}", flush=True)


if __name__ == "__main__":
    main()
