"""M1 API 层产线：Routability 网关（127.0.0.1:8090）批量产数据 + judge 筛选。

规范真源: D:/◆/Routability/API.md（计划 §3.6 全收）
纪律: 并发串行匀速 / 429 按 Retry-After 退避 2→4→…→60s / quota·credential 429
      换模型 / prompt ≤10 万 token / 禁用名单硬编码 / 断点续跑按 id。

模式:
  python gen_api.py --mode judge   # 对 teacher.jsonl 师生对打分 -> judge.jsonl
  python gen_api.py --mode teach [--hard] [--limit N]   # 弱题/种子送主力通道 -> api.jsonl

通道策略（§3.6）:
  judge   = minimax-m3.1-flash（NV 组，无日额度，成功率 100%；与产数据通道不同避免自评偏置）
  teach   = stepfun-ai/step-5-preview；--hard 或长文本分流见下
  hard    = moonshotai/kimi-k3.1-pro（p50 41s 慢，只打精选难题）
  long    = thinkingmachines/inkling-2-small（1M 窗口；prompt > 80k chars 自动分流）
  禁用（烧 CodeBuddy 兜底额度）: auto / glm-5.3-flash / hy4-flash / deepseek*
"""
import argparse
import json
import re
import sys
import threading
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

HOST = "127.0.0.1"
PORT = 8090
URL = f"http://{HOST}:{PORT}/v1/chat/completions"
ALLOW_LOOPBACK = True  # 只打本机网关（同 gen_teacher 的显式放行形态）

JUDGE_MODEL = "minimax-m3.1-flash"
TEACH_MODEL = "stepfun-ai/step-5-preview"
HARD_MODEL = "moonshotai/kimi-k3.1-pro"
LONG_MODEL = "thinkingmachines/inkling-2-small"
LONG_CHARS = 80_000          # ≈ 文档建议 10 万 token 留余量
PROMPT_TOKEN_CAP = 100_000

SEEDS_NAME = "seeds.jsonl"
TEACHER_NAME = "teacher.jsonl"
JUDGE_OUT = "judge.jsonl"
API_OUT = "api.jsonl"
JUDGE_FAILED = "judge_failed.jsonl"   # 永久失败跳过表（重启不重试毒丸）
API_FAILED = "api_failed.jsonl"


def resolve_local(name: str) -> Path:
    cwd = Path.cwd().resolve()
    target = (cwd / name).resolve()
    if not target.is_relative_to(cwd):
        raise SystemExit(f"文件必须位于当前工作目录内: {target}")
    return target


def validate_url(url: str, allow_local: bool) -> str:
    parts = urllib.parse.urlsplit(url)
    if parts.scheme not in ("http", "https"):
        raise ValueError(f"仅允许 http/https: {url}")
    host = parts.hostname
    if not host:
        raise ValueError(f"URL 缺少 host: {url}")
    import ipaddress
    import socket
    infos = socket.getaddrinfo(host, parts.port or 80, type=socket.SOCK_STREAM)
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
            req.full_url, code, "redirect blocked by gen_api", headers, fp)


_opener = urllib.request.build_opener(_NoRedirect())


def call_model(model: str, messages: list, max_tokens: int = 2048,
               temperature: float = 0.7, timeout: float = 300.0) -> dict:
    """打网关，返回 {content, reasoning, model, tokens}。

    重试策略（API.md §5/§6）：429 rate_limited -> 按 Retry-After 指数退避
    （2s 起步上限 60s）；其他瞬时错误（超时/502）-> 3 次退避重试再抛
    （12-10 实踩：judge 单发超时直接 break，131 条后整线停摆——与
    gen_teacher 12-10 的 500 停摆同根因，勿再裸 break）。
    """
    _body = {"model": model, "messages": messages,
             "max_tokens": max_tokens, "temperature": temperature}
    # 12-12 用户纪律：思考链冗长不合格——网关 OpenAI 兼容层普遍认 reasoning_effort
    if globals().get("NO_THINK"):
        # vLLM 系认 chat_template_kwargs；OpenAI 系认 reasoning_effort——两个都发
        _body["reasoning_effort"] = "none"
        _body["chat_template_kwargs"] = {"enable_thinking": False}
    body = json.dumps(_body).encode("utf-8")
    delay = 2.0
    transient = 0.0     # 瞬时错误退避（timeout/502）
    while True:
        req = urllib.request.Request(URL, data=body, headers={
            "Content-Type": "application/json", "Authorization": "Bearer distill-agent"})
        validate_url(req.full_url, ALLOW_LOOPBACK)
        try:
            with _opener.open(req, timeout=timeout) as resp:
                d = json.loads(resp.read().decode("utf-8"))
            msg = (d.get("choices") or [{}])[0].get("message") or {}
            return {
                "content": msg.get("content") or "",
                "reasoning": msg.get("reasoning_content") or "",
                "model": d.get("model") or model,   # 网关可能改写，以响应为准
                "tokens": (d.get("usage") or {}).get("completion_tokens", 0),
                # 12-13 教数据截断可见性：length=被 max_tokens 截断
                "finish": (d.get("choices") or [{}])[0].get("finish_reason") or "",
            }
        except urllib.error.HTTPError as e:
            code = e.code
            body = ""
            try:
                body = re.sub(r"\s+", " ", e.read().decode("utf-8", errors="replace"))
            except Exception:  # noqa: BLE001 —— 响应体不可读时不影响分类
                pass
            if code == 429:
                head = dict(e.headers or {})
                retry_after = head.get("Retry-After")
                if retry_after:
                    wait = min(float(retry_after), 60.0)
                else:
                    wait = delay
                    delay = min(delay * 2, 60.0)
                print(f"    [429] {model} -> wait {wait:.0f}s", flush=True)
                time.sleep(wait)
                continue
            if 400 <= code < 500 and code != 408:
                # 12-13：确定性 4xx（请求格式/权限/长度/内容拦截/端点下线）重试必然
                # 同样失败——旧逻辑把它当瞬时错误退避重试 3 次，且响应体被丢弃，
                # 124 条判分失败只剩一句 "HTTP Error 400"，根因要靠人工重放才查到。
                raise urllib.error.HTTPError(
                    e.url, code, f"{e.reason} | {body[:300]}", e.headers, None) from None
            # 5xx/408（上游故障）：3 次退避后放弃
            transient += 1
            if transient >= 3:
                raise
            print(f"    [http {code}] {model} retry {transient}/3 | {body[:120]}", flush=True)
            time.sleep(5 * transient)
        except (urllib.error.URLError, TimeoutError, OSError) as e:
            # 超时/连接抖动：同样 3 次退避（网关上游超时 600s，超时多为单发抖动）
            transient += 1
            if transient >= 3:
                raise
            print(f"    [transient {type(e).__name__}] {model} retry {transient}/3",
                  flush=True)
            time.sleep(5 * transient)


def pick_model(prompt: str, hard: bool) -> str:
    if hard or len(prompt) > LONG_CHARS:
        return HARD_MODEL if hard else LONG_MODEL
    return TEACH_MODEL


def load_done(path: Path) -> set:
    done = set()
    if path.exists():
        for line in path.open("r", encoding="utf-8"):
            try:
                done.add(json.loads(line)["id"])
            except (ValueError, KeyError):
                continue
    return done


def fail_class(err) -> str:
    """失败分类（12-13）：写进失败表，决定这条能否被 --retry-failed 重新入队。

    poison    = 人工预标的毒丸（内容确定性失败），永不重试
    transient = 超时 / 5xx / 429 / 连接抖动，上游恢复后重试多半能过
    client    = 上游 4xx：可能是端点故障（12-13 实测 judge 两个端点整体 400，
                连已判成功的行重放也 400），也可能是单条内容被拒
    unknown   = 其他
    """
    if err is None:
        return "unknown"
    s = str(err)
    if s.startswith("pre-marked"):
        return "poison"
    if re.search(r"HTTP Error (5\d\d|429)\b", s) or "timed out" in s \
            or type(err).__name__ in ("TimeoutError", "URLError", "RemoteDisconnected",
                                       "ConnectionError", "OSError"):
        return "transient"
    if re.search(r"HTTP Error 4\d\d", s):
        return "client"
    return "unknown"


def mark_failed(path: Path, rid: str, err, cls=None):
    """永久记失败 id——重启后按 id 跳过，毒丸不反复重试（12-10 实踩）。

    12-13：带分类 cls 与时间戳；错误信息保留到 400 字符（含上游响应体）。
    注意「永久」只是默认跳过：上游故障期落进来的行不是毒丸，
    `--mode judge --retry-failed` 可把它们重新入队。"""
    with path.open("a", encoding="utf-8") as f:
        f.write(json.dumps({"id": rid, "error": str(err)[:400],
                            "cls": cls or fail_class(err),
                            "ts": time.strftime("%Y-%m-%dT%H:%M:%S")},
                           ensure_ascii=False) + "\n")


def load_failed(path: Path) -> dict:
    """失败表 → {id: 行}（同 id 多条取最后一条，与 judge.jsonl 的口径一致）。"""
    rows = {}
    if path.exists():
        for line in path.open("r", encoding="utf-8"):
            try:
                r = json.loads(line)
                rows[r["id"]] = r
            except (ValueError, KeyError):
                continue
    return rows


def _pending(path: Path, done_ids: set, limit: int = 0, extra_skip=None) -> list:
    """收齐待处理行（12-13 并发改造：先收集再进线程池，写盘始终单写者）。"""
    rows, skip = [], extra_skip or set()
    with path.open("r", encoding="utf-8") as f:
        for line in f:
            try:
                row = json.loads(line)
            except ValueError:
                continue
            if row.get("id") in done_ids or row.get("id") in skip:
                continue
            rows.append(row)
            if limit and len(rows) >= limit:
                break
    return rows


def _pacing(args, base: float) -> float:
    """每请求后的节流秒数。显式 --sleep-between 优先；默认 w=1 保持原匀速，
    w>1 自动降到 0.3s（吞吐由线程数决定，429 由 call_model 退避兜底）。"""
    if getattr(args, "sleep_between", None) is not None:
        return max(0.0, args.sleep_between)
    return base if max(1, args.workers) == 1 else 0.3


JUDGE_BREAKER = 5             # judge 连续失败熔断阈值（12-13：上游整体故障别空耗）


def mode_judge(args):
    """对 teacher.jsonl 每条师生对打分：1-5 + strong/weak。输出 judge.jsonl。

    12-13 两道闸：
    - 熔断：连续 JUDGE_BREAKER 条判分失败即停本轮，未尝试的行不落失败表
      （旧逻辑上游整体 400 时每条退避重试 3 次后记「永久失败」，悄悄积了 124 条）。
    - --retry-failed：把失败表里的行重新入队（人工预标的毒丸除外），成功的从
      失败表移除。
    12-13 元评测入口（判分可靠性：M1 的 strong/weak 是单一评判模型打的，没有交叉
    核对）：--judge-model 换评判模型、--judge-out/--failed-out 单独落盘（绝不混进
    主判的 judge.jsonl）、--ids 只判抽样、--no-failover 不换备用（保证独立）、
    --rubric v1b 去掉 rubric 里的模型名（敏感性分析）。"""
    src = resolve_local(args.src or TEACHER_NAME)
    out = resolve_local(getattr(args, "judge_out", "") or JUDGE_OUT)
    failed_path = resolve_local(getattr(args, "failed_out", "") or JUDGE_FAILED)
    judge_model = getattr(args, "judge_model", "") or JUDGE_MODEL
    no_failover = bool(getattr(args, "no_failover", False))
    failed_rows = load_failed(failed_path)
    if getattr(args, "retry_failed", False):
        skip = {i for i, r in failed_rows.items()
                if str(r.get("error", "")).startswith("pre-marked")}
    else:
        skip = set(failed_rows)
    done = load_done(out) | skip
    rubric = (
        "你是数据质量评审。给定一道题和 Nanbeige 老师的回答，按四条打分(1-5)：\n"
        "A 正确性 B 完整性 C 简洁度(啰嗦扣分) D 诚实度(不确定时是否给理由而非编造)。\n"
        "总分为四项均值。weak 判据：总分<3.5，或编造事实，或严重啰嗦(>3 倍必要长度)。\n"
        "只输出 JSON: {\"a\":x,\"b\":x,\"c\":x,\"d\":x,\"total\":x.x,\"verdict\":\"strong|weak\",\"reason\":\"一句话\"}"
    )
    rubric_name = getattr(args, "rubric", "v1") or "v1"
    if rubric_name == "v1b":
        # 敏感性分析用：只去掉模型名（对 api.jsonl 来源的行「Nanbeige 老师」并不属实）
        rubric = rubric.replace("Nanbeige 老师的回答", "老师的回答")
    rows = _pending(src, done, args.limit)
    ids_file = getattr(args, "ids", "") or ""
    if ids_file:
        want = set(json.loads(resolve_local(ids_file).read_text(encoding="utf-8")))
        rows = [r for r in rows if r.get("id") in want]
    if not rows:
        print(f"done: 0 judged -> {out.name}（无待判行）", flush=True)
        return
    w = max(1, args.workers)
    sleep_s = _pacing(args, base=3.0)
    lock = threading.Lock()
    n_new = 0
    failed = []
    state = {"consec": 0, "open": False}
    recovered = set()

    def judge_one(row):
        with lock:
            if state["open"]:
                return row, None, None, False     # 熔断后未尝试：不落失败表
        # rubric 文本自 M1 起一字未改（数据集内判分口径必须一致；其中「Nanbeige
        # 老师」对 api.jsonl 来源的行并不属实，留给 M2 新数据集的 rubric v2 处理）
        msgs = [{"role": "user", "content":
                 f"{rubric}\n\n【题目】\n{row['prompt']}\n\n【老师回答】\n{row['response']}"}]
        try:
            try:
                r = call_model(judge_model, msgs, max_tokens=2048, temperature=0.1,
                               timeout=120.0)
            except Exception:
                if no_failover:
                    raise               # 第二评判必须独立：不换备用模型
                # 主 judge 通道排队超时 -> 换同组备用（NV 组，无日额度）再试
                print(f"    [judge failover] {row['id']} -> step-5-preview", flush=True)
                r = call_model("stepfun-ai/step-5-preview", msgs, max_tokens=2048,
                               temperature=0.1, timeout=120.0)
            if not r["content"].strip():
                # 思考模型 2048 内没吐正文就加倍重试一次
                r = call_model(r["model"], msgs, max_tokens=4096, temperature=0.1,
                               timeout=120.0)
        except Exception as e:
            # 双通道都失败才跳过（12-10 实踩：单条 3×600s 卡死曾拖停全线）
            with lock:
                state["consec"] += 1
                if state["consec"] >= JUDGE_BREAKER:
                    state["open"] = True
            return row, None, e, True
        with lock:
            state["consec"] = 0
        verdict, total, reason = "", 0.0, ""
        dims = {}
        try:
            txt = r["content"].strip()
            j = json.loads(txt[txt.index("{"): txt.rindex("}") + 1])
            verdict = j.get("verdict", "")
            total = float(j.get("total", 0))
            reason = j.get("reason", "")
            # 四维分保留（M3 逐 token 调制的先验；12-11 精读发现此前被丢弃）
            dims = {k: j.get(k) for k in ("a", "b", "c", "d")}
        except Exception:
            verdict, reason = "unparsed", r["content"][:120]
        if sleep_s:
            time.sleep(sleep_s)   # 节流摊到每请求（w=1 保持原 3s 匀速）
        return row, {
            "id": row["id"], "kind": row["kind"], "task": row["task"],
            "score": total, "verdict": verdict, "reason": reason,
            "dims": dims,
            # failover 到 teach 同通道 = 自评污染，标出来供下游降权/剔除
            "judge_failover": bool(r["model"] != judge_model),
            "judge_model": r["model"], "tokens": r["tokens"],
            "rubric": rubric_name,
        }, None, True

    n_breaker = 0
    with out.open("a", encoding="utf-8") as dst, \
            ThreadPoolExecutor(max_workers=w) as ex:
        futs = [ex.submit(judge_one, r) for r in rows]
        for fut in as_completed(futs):
            row, o, err, attempted = fut.result()
            if not attempted:
                n_breaker += 1
                continue
            if err is not None:
                cls = fail_class(err)
                print(f"[skip] {row['id']} ({cls}): {str(err)[:160]}", flush=True)
                with lock:
                    failed.append(row["id"])
                    mark_failed(failed_path, row["id"], err, cls)
                continue
            dst.write(json.dumps(o, ensure_ascii=False) + "\n")
            dst.flush()
            done.add(row["id"])
            recovered.add(row["id"])
            n_new += 1
            if n_new % 20 == 0:
                print(f"[judge] {n_new} this run", flush=True)
    print(f"done: {n_new} judged -> {out.name}" + (f"，failed={len(failed)}: {failed}" if failed else ""))
    if getattr(args, "retry_failed", False) and recovered:
        # 重试成功的从失败表移除（同 id 多条历史行顺带只留最后一条）；先留备份
        keep = [r for r in failed_rows.values() if r["id"] not in recovered]
        backup = failed_path.with_name("judge_failed.prev.jsonl")
        if failed_path.exists() and not backup.exists():
            backup.write_bytes(failed_path.read_bytes())
        failed_path.write_text(
            "".join(json.dumps(r, ensure_ascii=False) + "\n" for r in keep), encoding="utf-8")
        print(f"[retry-failed] 回收 {len(recovered)} 条；失败表 {len(failed_rows)} -> {len(keep)}",
              flush=True)
    if state["open"]:
        print(f"[BREAKER] 连续 {JUDGE_BREAKER} 条判分失败，本轮熔断：未尝试 {n_breaker} 行"
              f"未落失败表。先查上游（上面 [skip] 行带响应体），恢复后用 "
              f"--mode judge --retry-failed 回收", flush=True)
        sys.exit(3)


def mode_teach(args):
    """弱题( judge.jsonl weak )或种子，送主力通道产 API 参考回复 -> api.jsonl。"""
    seeds = resolve_local(SEEDS_NAME)
    out = resolve_local(API_OUT)
    judge_path = resolve_local(JUDGE_OUT)
    teacher = resolve_local(TEACHER_NAME)
    failed_path = resolve_local(API_FAILED)

    # 老师答 strong 的题不需要 API 重答；weak/未判的才产
    strong = set()
    if teacher.exists() and not args.all_seeds:
        for line in judge_path.open("r", encoding="utf-8"):
            try:
                j = json.loads(line)
                if j.get("verdict") == "strong":
                    strong.add(j["id"])
            except (ValueError, KeyError):
                continue
    done = load_done(out) | load_done(failed_path)
    rows = _pending(seeds, done, args.limit, extra_skip=strong)
    over = [s["id"] for s in rows if len(s["prompt"]) > PROMPT_TOKEN_CAP * 4]
    for rid in over:
        print(f"[skip] {rid}: prompt 超上限", flush=True)
    rows = [s for s in rows if len(s["prompt"]) <= PROMPT_TOKEN_CAP * 4]
    if not rows:
        print(f"done: 0 new rows -> {API_OUT}（无待产行）", flush=True)
        return
    w = max(1, args.workers)
    sleep_s = _pacing(args, base=1.0)
    pool = [m.strip() for m in (args.pool or "").split(",") if m.strip()]
    lock = threading.Lock()
    n_new = 0
    failed = []

    def teach_one(idx, seed):
        if args.hard:
            model = HARD_MODEL
        elif len(seed["prompt"]) > LONG_CHARS:
            model = LONG_MODEL          # 超长行只给 long 模型（池内其他模型上下文不够）
        elif pool:
            model = pool[idx % len(pool)]      # 池化轮转：分摊单模型配额
        else:
            model = pick_model(seed["prompt"], args.hard)
        try:
            r = call_model(model, [{"role": "user", "content": seed["prompt"]}])
        except Exception as e:
            alt = None
            if pool:
                alt = pool[(idx + 1) % len(pool)]
            elif model != TEACH_MODEL:
                alt = TEACH_MODEL
            if alt and alt != model:           # 换池内下一个模型再试一次
                print(f"    [teach failover] {seed['id']} {model} -> {alt}",
                      flush=True)
                try:
                    r = call_model(alt, [{"role": "user",
                                          "content": seed["prompt"]}])
                    model = alt
                except Exception as e2:
                    return seed, model, None, e2
            else:
                return seed, model, None, e
        if not r["content"].strip():
            return seed, model, None, "empty"
        # 12-13：撞 max_tokens 截断 → 加倍重试一次（同 gen_teacher 纪律）
        if r.get("finish") == "length":
            try:
                r2 = call_model(model, [{"role": "user", "content": seed["prompt"]}],
                                max_tokens=4096)
                if r2["content"].strip():
                    r = r2
            except Exception:  # noqa: BLE001 —— 重试失败就用原截断行（带 finish 标记）
                pass
        if sleep_s:
            time.sleep(sleep_s)   # 节流摊到每请求（w=1 保持原 1s 匀速）
        return seed, model, {
            **seed, "response": r["content"], "reasoning": r["reasoning"],
            "api_model": r["model"], "tokens": r["tokens"],
            "finish_reason": r.get("finish") or "",
        }, None

    with out.open("a", encoding="utf-8") as dst, \
            ThreadPoolExecutor(max_workers=w) as ex:
        futs = [ex.submit(teach_one, i, s) for i, s in enumerate(rows)]
        for fut in as_completed(futs):
            seed, model, o, err = fut.result()
            if err == "empty":
                print(f"[empty] {seed['id']}", flush=True)
                continue
            if err is not None:
                print(f"[skip] {seed['id']} ({model}): {err}", flush=True)
                with lock:
                    failed.append(seed["id"])
                    mark_failed(failed_path, seed["id"], str(err))
                continue
            dst.write(json.dumps(o, ensure_ascii=False) + "\n")
            dst.flush()
            done.add(seed["id"])
            n_new += 1
            if n_new % 10 == 0:
                print(f"[teach] {n_new} this run ({model})", flush=True)
    print(f"done: {n_new} new rows -> {API_OUT}" + (f"，failed={len(failed)}: {failed}" if failed else ""))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--mode", choices=["judge", "teach"], required=True)
    ap.add_argument("--hard", action="store_true", help="teach 模式强制走 kimi（精选难题）")
    ap.add_argument("--no-think", action="store_true",
                    help="请求网关关思考（reasoning_effort=none），12-12 冗长纪律")
    ap.add_argument("--all-seeds", action="store_true",
                    help="teach 模式忽略 judge strong 过滤，直接产全部种子")
    ap.add_argument("--limit", type=int, default=0)
    ap.add_argument("--workers", type=int, default=1,
                    help="并发请求数（12-13：teach/judge 均为线程池+单写者；"
                         "429 由 call_model 退避兜底）")
    ap.add_argument("--sleep-between", type=float, default=None,
                    help="每请求后节流秒数；默认 w=1 沿用原匀速（teach 1s/judge 3s），"
                         "w>1 自动 0.3s")
    ap.add_argument("--pool", default="",
                    help="teach 模型池（逗号分隔）：按行轮转分摊单模型配额，失败换"
                         "池内下一个；judge 刻意不轮转（AA：同一标准同一评判模型）")
    ap.add_argument("--src", default="",
                    help="judge 模式输入文件（默认 teacher.jsonl）；12-12 用于"
                         "对归档/探针文件补判（如简短思考 A/B 的产物）")
    ap.add_argument("--retry-failed", action="store_true",
                    help="judge 模式：把 judge_failed.jsonl 里的行重新入队（人工预标的"
                         "毒丸除外），成功的从失败表移除。上游恢复后回收故障期的行")
    # ---- 判分可靠性元评测（12-13）：第二评判单独落盘，绝不混进主判结果 ----
    ap.add_argument("--judge-model", default="", help="覆盖评判模型（默认 minimax-m3.1-flash）")
    ap.add_argument("--judge-out", default="", help="judge 输出文件名（默认 judge.jsonl）")
    ap.add_argument("--failed-out", default="", help="judge 失败表文件名（默认 judge_failed.jsonl）")
    ap.add_argument("--ids", default="", help="只判这些 id（JSON 列表文件，须在当前目录内）")
    ap.add_argument("--no-failover", action="store_true", help="主判失败不换备用模型（保证第二评判独立）")
    ap.add_argument("--rubric", choices=["v1", "v1b"], default="v1",
                    help="v1=M1 原文；v1b=去掉「Nanbeige 老师」的模型名（敏感性分析）")
    args = ap.parse_args()
    global NO_THINK
    NO_THINK = bool(getattr(args, "no_think", False))
    if args.mode == "judge":
        mode_judge(args)
    else:
        mode_teach(args)


if __name__ == "__main__":
    main()
