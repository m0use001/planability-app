"""M1 老师离线推理：Nanbeige4.3-3B（GGUF Q4_K_M）经 llama-server 产 KD 数据。

前置（一次性）：
  1) llama-server --model teacher-q4km.gguf -c 8192 --port 8080
     （llama.cpp b13098+ 原生支持 nanbeige 架构；Vulkan/CPU 构建均可）
  2) cd tools/kd && python make_seeds.py

运行: cd tools/kd && python gen_teacher.py [--limit 50] [--temperature 0.7]
产出: teacher.jsonl —— 每行 {"id","kind","task","prompt","response","tokens"}
幂等: 按 id 跳过已完成的条目，中断可续跑。

安全: 只连环回地址（ALLOW_LOOPBACK 显式放行 127.0.0.1），禁止重定向；
输出文件名字面量 + 本目录校验。
"""
import argparse
import ipaddress
import json
import socket
import threading
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path
from urllib.parse import urlsplit

HOST = "127.0.0.1"
PORT = 8080
URL = f"http://{HOST}:{PORT}/v1/chat/completions"
_URL = URL       # 12-12 双机分片：--port 可指向第二实例（核显）
# 12-12：思考模型（Nanbeige/LFM3 均实测支持 chat_template_kwargs.enable_thinking）
# 关思考后 90-150 token 直答、2s/条（思考开=30-85s）+ 无长 CoT 合规
NO_THINK = False

# 12-12 A/B 实测的限长思考尾注（只在开思考时追加到 user，落盘 prompt 不带）
BRIEF_TAIL = "\n\n（要求：思考不超过300字，想清楚关键点就直接作答。）"

# 本脚本只服务本机 llama-server：显式放行环回（其余私网/链路/保留地址一律拒绝）
ALLOW_LOOPBACK = True

SEEDS_NAME = "seeds.jsonl"
OUT_NAME = "teacher.jsonl"
FAILED_NAME = "teacher_failed.jsonl"  # 永久失败跳过表（毒丸不反复重试，12-10 实踩）


def resolve_local(name: str) -> Path:
    """解析本目录文件并校验：必须落在当前工作目录内（拒绝 ../ 逃逸）。"""
    cwd = Path.cwd().resolve()
    target = (cwd / name).resolve()
    if not target.is_relative_to(cwd):
        raise SystemExit(f"文件必须位于当前工作目录内: {target}")
    return target


def validate_url(url: str, allow_local: bool) -> str:
    """协议/host/解析后 IP 校验：仅 http(s)，非本地时阻断私网/环回/链路本地。"""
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
            req.full_url, code, "redirect blocked by gen_teacher", headers, fp
        )


_opener = urllib.request.build_opener(_NoRedirect())


def chat(prompt: str, temperature: float, timeout: float,
         max_tokens: int = 1536) -> tuple[str, str, int, str]:
    """返回 (content, reasoning_content, tokens, finish_reason)。

    Nanbeige 是思考模型（2026-12-09 实测：响应带 reasoning_content）——思考会烧
    token，512 上限时常见「思考完还没写正文」（content 空、completion_tokens=512）。
    默认 1536；调用方对空正文可加倍重试。
    12-12 加 finish_reason：length=被截断（冗长纪律要能筛掉这些行）。
    """
    body = json.dumps({
        "messages": [{"role": "user", "content": prompt}],
        "temperature": temperature,
        "max_tokens": max_tokens,
        "stream": False,
        **({"chat_template_kwargs": {"enable_thinking": False}}
           if globals().get("NO_THINK") else {}),
    }, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        _URL, data=body, headers={"Content-Type": "application/json"}, method="POST"
    )
    validate_url(req.full_url, ALLOW_LOOPBACK)
    with _opener.open(req, timeout=timeout) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    choice = data["choices"][0]
    msg = choice.get("message") or {}
    text = msg.get("content") or ""
    reasoning = msg.get("reasoning_content") or ""
    tokens = (data.get("usage") or {}).get("completion_tokens", 0)
    return text, reasoning, tokens, (choice.get("finish_reason") or "")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--limit", type=int, default=0, help="本轮最多处理条数（0=全部）")
    ap.add_argument("--temperature", type=float, default=0.7)
    ap.add_argument("--timeout", type=float, default=300.0)
    # 双机分片（12-12 核显并入）：按 seeds.jsonl 行号区间 + 独立输出 + 独立端口。
    # 注意：seeds.jsonl 是 4 块拼接（ins/ref/lc/app 各段编号各自从 0 起），
    # 按 id 数字分片会错（ins 只到 1999，实踩）——一律按行号（0 基）。
    ap.add_argument("--row-from", type=int, default=0, help="行号下界（含），0=不限")
    ap.add_argument("--row-to", type=int, default=0, help="行号上界（不含），0=不限")
    ap.add_argument("--out", default="", help="输出文件（默认 teacher.jsonl）")
    ap.add_argument("--port", type=int, default=PORT)
    ap.add_argument("--no-fail-mark", action="store_true",
                    help="不写 teacher_failed（第三台慢机/易掉线用：连接错误别标毒丸，下轮重试）")
    ap.add_argument("--no-think", action="store_true",
                    help="关思考（chat_template_kwargs.enable_thinking=false）："
                         "12-12 拍板——思考链冗长不合格，直答快 15-40 倍")
    ap.add_argument("--workers", type=int, default=1,
                    help="并发请求数（≤服务端 --parallel 槽位）。12-12 实锤：单进程"
                         "顺序跑时 5060 双槽只用一槽，2 worker 吞吐近乎翻倍")
    ap.add_argument("--no-brief-tail", action="store_true",
                    help="回退：开思考时不加限长思考尾注（默认加，2.8× 提速）")
    args = ap.parse_args()

    global _URL, NO_THINK
    _URL = f"http://{HOST}:{args.port}/v1/chat/completions"
    NO_THINK = bool(args.no_think)
    seeds_path = resolve_local(SEEDS_NAME)
    out_path = resolve_local(args.out or OUT_NAME)
    failed_path = resolve_local(FAILED_NAME)

    done_ids = set()
    # 分片 worker 的 done 集合必须含 canonical teacher.jsonl（否则重复产已有行）
    canon = resolve_local(OUT_NAME)
    for p in (out_path, failed_path, canon):   # 失败表也算 done：毒丸永久跳过
        if p.exists():
            with p.open("r", encoding="utf-8") as f:
                for line in f:
                    try:
                        done_ids.add(json.loads(line)["id"])
                    except (ValueError, KeyError):
                        continue
    print(f"seeds={seeds_path.name} done={len(done_ids)} out={out_path.name}")

    def mark_failed(rid: str, err: str):
        with failed_path.open("a", encoding="utf-8") as f:
            f.write(json.dumps({"id": rid, "error": err[:200]},
                               ensure_ascii=False) + "\n")

    # 待做行先收齐（3100 行量级无所谓），再进线程池；写盘只在主线程 = 单一写者
    pending = []
    with seeds_path.open("r", encoding="utf-8") as src:
        for _idx, line in enumerate(src):
            if args.row_from and _idx < args.row_from:
                continue
            if args.row_to and _idx >= args.row_to:
                continue
            seed = json.loads(line)
            if seed["id"] in done_ids:
                continue
            pending.append(seed)
    w = max(1, args.workers)
    print(f"pending={len(pending)} workers={w}")

    def gen_one(seed):
        """瞬时错误（500/超时）重试 3 次再放弃——llama-server 并发槽或
        模型热切时会偶发 500，直接放弃会让整轮生产停摆（12-12 实踩）。
        12-12 提速：开思考时首轮预算直接给 4096——实测 42% 的行思考链烧穿
        1536 无正文、整轮白烧后再走 4096 重试（= 25% GPU 产出浪费）；
        限长生效后首预算收紧 2048（与 A/B 探针 brief 臂同配置——短是预算
        逼的，尾注单独压不住，4096 实测仍烧 12k 字）。落盘 prompt
        仍是种子原文（教学对不带尾注），--no-brief-tail 回退。"""
        cap = 1536 if NO_THINK else 2048
        pr = seed["prompt"]
        if not NO_THINK and not args.no_brief_tail:
            pr += BRIEF_TAIL
        err = None
        for attempt in range(3):
            try:
                text, reasoning, tokens, finish = chat(
                    pr, args.temperature, args.timeout,
                    max_tokens=cap)
                if not text.strip():
                    text, reasoning, tokens, finish = chat(
                        pr, args.temperature, args.timeout,
                        max_tokens=4096)
                return seed, (text, reasoning, tokens, finish), None
            except Exception as e:
                err = e
                time.sleep(5 * (attempt + 1))
        return seed, None, err

    lock = threading.Lock()
    processed = 0
    consec_fail = 0   # 连续失败过多 = 服务问题，退出交给看门狗重启
    with out_path.open("a", encoding="utf-8") as dst:
        ex = ThreadPoolExecutor(max_workers=w)
        futs = [ex.submit(gen_one, s) for s in pending]
        for fut in as_completed(futs):
            seed, ok, err = fut.result()
            if err is not None:
                # 单条 3 次超时=毒丸（12-10 实踩 ins-00418 每轮重启都撞它）
                print(f"[skip] {seed['id']}: {err}（3 次重试均失败）", flush=True)
                with lock:
                    if not args.no_fail_mark:
                        mark_failed(seed["id"], str(err))
                    consec_fail += 1
                    hot = consec_fail >= 5 * w
                if hot:
                    print("[stop] 连续失败过多，疑服务问题，交看门狗", flush=True)
                    break
                continue
            text, reasoning, tokens, finish = ok
            consec_fail = 0
            if not text.strip():
                print(f"[empty] {seed['id']}: 两轮都无正文，跳过（不计入 done，下轮重试）")
                continue
            row = {**seed, "response": text, "reasoning": reasoning,
                   "tokens": tokens, "finish_reason": finish}
            dst.write(json.dumps(row, ensure_ascii=False) + "\n")
            dst.flush()
            done_ids.add(seed["id"])
            processed += 1
            if processed % 10 == 0:
                print(f"[ok] {processed} this run ({seed['id']})")
            if args.limit and processed >= args.limit:
                break
        ex.shutdown(wait=False, cancel_futures=True)
    print(f"done: {processed} new rows -> {out_path.name}")


if __name__ == "__main__":
    main()
