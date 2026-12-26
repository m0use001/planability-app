# -*- coding: utf-8 -*-
"""长任务金丝雀门（12-14 立规）。

治的病：本轮选壳/蒸馏链 5 次白等全是同一类——新接口在全量跑起来之后
才被第一次走到，崩了/静默污染，几小时才暴露：
  ① teacher_check：gen_fn 返回 tuple → IFEval 段全灭（白等一整晚）；
  ② eval_bench latency 漏修 stateful → RWKV base 轮最后段崩、整轮 json 丢；
  ③ 手机评测打 /v1/completions → 整轮 233 条 404；
  ④ Nanbeige 正文在 reasoning_content → 16/22 判分 None（None 被当 0 均值）；
  ⑤ tonight.cmd 中文注释被 GBK 解析错乱 → 日志不写。
增量落盘（eval_bench 已修）只能减损，根治是把「开始」条件改掉：
**>30 分钟的无人值守轮，开跑头几分钟必须用真实路径走通 1~2 条全链路
（生成→检查点判分→落盘可达），走不通立刻非零退出，不进全量。**

用法（长脚本 main 开头）：
    from smoke import canary, strict_gen
    canary([("gen", lambda: strict_gen(gen_fn, 32))], name="teacher_check")

判红即退（SystemExit 3），并打 `[SMOKE FAIL:<name>]` 供日志 grep。
`python smoke.py --selftest` 证明这道门能红（故意喂 tuple/空串）。
"""
import sys
import time


class SmokeError(RuntimeError):
    pass


def strict_gen(gen_fn, max_new=32, prompt="只回复两个字母：OK"):
    """gen_fn 契约 = 返回非空 str。tuple/None/空串都会在这里红，
    而不是等到 IFEval 第 1 条 strip() 崩（12-14 实踩）。"""
    txt = gen_fn(prompt, max_new)
    if not isinstance(txt, str):
        raise SmokeError(f"gen 返回 {type(txt).__name__}，契约要求 str")
    if not txt.strip():
        raise SmokeError("gen 返回空串/纯空白（模板或 EOS 处理坏了）")
    return txt


def strict_http(post_once):
    """http 后端契约 = 一条真实请求拿回非空文本。
    endpoint 写错（/v1/completions 404）要在这红，不是 233 条之后。"""
    txt = post_once()
    if not isinstance(txt, str) or not txt.strip():
        raise SmokeError(f"http 后端返回异常: {type(txt).__name__} 空/非法")
    return txt


def strict_scores(pairs):
    """judge 契约 = 每条都有可解析数值分。None 混进均值 = 静默污染
    （Nanbeige reasoning_content 事故），这里直接判红。"""
    bad = [k for k, v in pairs if not isinstance(v, (int, float))]
    if bad:
        raise SmokeError(f"judge 出现 None/非数值: {bad}")
    return pairs


def canary(checks, name="smoke"):
    """checks: [(label, zero_arg_callable), ...]，任一失败 → 非零退出。"""
    print(f"== SMOKE[{name}] {len(checks)} 项", flush=True)
    for label, fn in checks:
        t0 = time.time()
        try:
            fn()
        except Exception as e:  # noqa: BLE001
            print(f"[SMOKE FAIL:{name}] {label}: {e!r:.200}", flush=True)
            raise SystemExit(3)
        print(f"[SMOKE OK:{name}] {label} {(time.time() - t0) / 60:.1f}min",
              flush=True)
    print(f"== SMOKE[{name}] PASS", flush=True)


def _selftest():
    good = lambda p, m: "OK"                        # noqa: E731
    cases = [("tuple", lambda p, m: ("t", 1, False)),
             ("empty", lambda p, m: "  \n"),
             ("none", lambda p, m: None)]
    for label, f in cases:
        try:
            strict_gen(f, 8)
        except SmokeError as e:
            print(f"red-proof[{label}]: 门会红 -> {e}")
        else:
            raise SystemExit(f"SELFTEST FAILED: {label} 没被判红")
    strict_gen(good, 8)
    try:
        strict_scores([("a", 4.2), ("b", None)])
    except SmokeError as e:
        print(f"red-proof[judge-None]: 门会红 -> {e}")
    else:
        raise SystemExit("SELFTEST FAILED: judge None 没被判红")
    print("SELFTEST PASS（门证明过能红）")


if __name__ == "__main__":
    if "--selftest" in sys.argv:
        _selftest()
    else:
        print(__doc__)
