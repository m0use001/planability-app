# -*- coding: utf-8 -*-
"""PlanabilityBenchmark v1.0 —— 统一入口：一次加载，两条轴，一份报告。

轴 A 通用能力（与 v2.1/v2.2 历史结果逐字可比，repeat 固定 1）：
  IFEval-33（strict/official/退化/空回答）、MMLU 5-shot + 0-shot（选项重排）、
  PPL/BPB（带 BOS 留出集）、单流延迟（可跳）。
轴 B Planability 真实场景（cases-planability.json，工具名=App 真实工具面）：
  每场景 repeat k 次，核心指标 pass^k（同场景 k 次全过；AA-CalendarBench 的 pass⁵ 口径）。

产出: tmp/planixlab/eval_results/<name>.json + <name>.md

用法:
  python planability_benchmark.py --std-model lfm3-1.7b --name pb-lfm3-base
  python planability_benchmark.py --std-model lfm3-1.7b \
      --adapter tmp/kd/adapters/lfm3-1.7b --name pb-lfm3-dist
  Spark 须 tmp/kdenv4 + --trust-remote-code。
"""
import argparse
import hashlib
import importlib
import io
import json
import os
import sys
import time
from pathlib import Path
from types import SimpleNamespace

os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")

KD = Path(__file__).resolve().parent                  # tools/kd
LAB = KD / "planix_lab"
sys.path.insert(0, str(KD))                          # smoke.py（-I 隔离下也不会少）
sys.path.insert(0, str(LAB))
sys.path.insert(0, str(KD.parent / "model-eval"))     # grader.py

import eval_bench as eb                                # noqa: E402
from grader import grade                               # noqa: E402

PB_VERSION = "1.0"
CASES = KD / "cases-planability.json"
OUT = Path(r"D:\◆\Planability\tmp\planixlab\eval_results")


def planability_axis(model, tok, render, repeat, default_max):
    """轴 B：真实场景 × repeat k → pass^k。"""
    data = json.loads(CASES.read_text(encoding="utf-8"))
    cases = data["cases"]
    default_max = data.get("default_max_tokens", default_max)
    out, n_pass_k = [], 0
    for case in cases:
        runs = []
        for _r in range(repeat):
            text, ntok, early = eb.gen(model, tok, render(case["prompt"]),
                                       max_new=case.get("max_tokens", default_max))
            ok, checks = grade(text, case.get("checks", []))
            runs.append({"ok": ok, "tok": ntok, "early": early,
                         "text": text[:600],
                         "failed": [f"{c.kind}:{c.detail}" for c in checks
                                    if not c.passed]})
        rate = sum(1 for x in runs if x["ok"]) / len(runs)
        pass_k = all(x["ok"] for x in runs)
        n_pass_k += int(pass_k)
        out.append({"id": case["id"], "category": case["category"],
                    "pass_k": pass_k, "pass_rate": round(rate, 3), "runs": runs})
        print(f"[plan] {case['id']:<18} pass^({repeat})={int(pass_k)} "
              f"rate={rate:.2f}", flush=True)
    by_cat = {}
    for c in out:
        v = by_cat.setdefault(c["category"], {"n": 0, "pass_k": 0, "rate": 0.0})
        v["n"] += 1
        v["pass_k"] += int(c["pass_k"])
        v["rate"] += c["pass_rate"]
    for v in by_cat.values():
        v["rate"] = round(v["rate"] / v["n"], 3)
        v["pass_k_rate"] = round(v["pass_k"] / v["n"], 3)
    n = len(out)
    return {"repeat": repeat, "cases": out,
            "summary": {"n_cases": n, "pass_k_rate": round(n_pass_k / n, 4),
                        "mean_pass_rate": round(
                            sum(c["pass_rate"] for c in out) / n, 4),
                        "by_category": by_cat}}


def _canary_case(model, tok, render):
    """1 条真实场景全链路：生成→确定性判分 走通即过（过/不过都行，崩才红）。"""
    data = json.loads(CASES.read_text(encoding="utf-8"))
    case = data["cases"][0]
    text, _ntok, _early = eb.gen(model, tok, render(case["prompt"]),
                                 max_new=case.get("max_tokens", 384))
    if not text.strip():
        raise RuntimeError("场景链生成空")
    grade(text, case.get("checks", []))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--std-model", required=True)
    ap.add_argument("--adapter", default="")
    ap.add_argument("--trust-remote-code", action="store_true")
    ap.add_argument("--cpu", action="store_true")
    ap.add_argument("--name", required=True)
    ap.add_argument("--repeat", type=int, default=5,
                    help="轴 B 每场景重复次数（pass^k）；轴 A 固定 1 次保持历史可比")
    ap.add_argument("--limit", type=int, default=0, help="轴 A 抽样（调试）")
    ap.add_argument("--ppl-docs", type=int, default=2000)
    ap.add_argument("--seqlen", type=int, default=512)
    ap.add_argument("--skip-latency", action="store_true")
    ap.add_argument("--skip-ppl", action="store_true")
    ap.add_argument("--skip-general", action="store_true")
    ap.add_argument("--skip-planability", action="store_true")
    args = ap.parse_args()

    if args.std_model in eb.SHELL_TRANSFORMERS:
        want = eb.SHELL_TRANSFORMERS[args.std_model]
        if importlib.import_module("transformers").__version__.split(".")[0] \
                != want.split(".")[0]:
            raise SystemExit(f"{args.std_model} 需 transformers {want}（用 tmp/kdenv4 跑）")

    t0 = time.time()
    model, tok, meta = eb.load_std(args.std_model,
                                   trust=args.trust_remote_code)
    if args.adapter:
        from peft import PeftModel
        model = PeftModel.from_pretrained(model, args.adapter).merge_and_unload()
        meta = {**meta, "adapter": str(args.adapter),
                "adapter_sha": eb._sha256_head(
                    Path(args.adapter) / "adapter_model.safetensors")}
    import torch
    dev = "cpu" if (args.cpu or not torch.cuda.is_available()) else "cuda"
    if dev == "cpu":
        model = model.float()
    model.to(dev).eval()
    render = eb.PromptRenderer(tok, "chat")

    def gen_fn(p, max_new=512):
        txt, ntok, early = eb.gen(model, tok, p, max_new=max_new)
        gen_fn.last_usage = {
            "completion_tokens": ntok,
            "finish_reason": ("early_stop_degenerate" if early
                              else "length" if ntok >= max_new else "stop")}
        return txt

    # _protocol 需要 argparse 形态的参数；统一用固定口径（轴 A repeat=1）
    proto_args = SimpleNamespace(
        temperature=0.0, repeat=1,
        ifeval_max_tokens=eb.IFEval_MAX_NEW_DEFAULT,
        mmlu_max_tokens=eb.MMLU_MAX_NEW_DEFAULT,
        mmlu0_max_tokens=eb.MMLU0_MAX_NEW_DEFAULT,
        no_shuffle_options=False, tokenizer="", prompt_render="chat",
        ppl_tail=eb.PPL_TAIL_DEFAULT, ppl_docs=args.ppl_docs,
        tok_budget=0, seed=0, limit=args.limit,
        trust_remote_code=bool(args.trust_remote_code))

    result = {"name": args.name, "pb_version": PB_VERSION,
              "meta": {**meta, "device": dev,
                       "cases_sha": hashlib.sha256(CASES.read_bytes())
                       .hexdigest()[:12],
                       "protocol": eb._protocol(proto_args, None,
                                                render.props(),
                                                early_stop=eb.DEGEN_EARLY_STOP)}}
    # 12-14 金丝雀门（smoke.py，规则：>30min 无人值守轮必须先走通再全量）：
    # 旧「冒烟生成」只打印不判——tuple/空串照样放行，白等几小时才炸
    # （teacher_check tuple 事故同型）。失败 [SMOKE FAIL] + 非零退出。
    from smoke import canary, strict_gen
    probes = [("gen", lambda: strict_gen(
        lambda p, m: gen_fn(render(p), m), 32))]
    if not args.skip_planability:
        probes.append(("case-chain",
                       lambda: _canary_case(model, tok, render)))
    if not args.skip_general and not args.skip_latency:
        probes.append(("latency",
                       lambda: eb.run_latency(model, tok, render,
                                              max_new=4, rounds=1)))
    canary(probes, name=args.name)

    rlog = eb.RespLog(OUT / f"{args.name}.responses.jsonl")

    def _save():
        """12-14 夜间防丢：每段完成即落盘（崩在最后一段不丢前面）。"""
        OUT.mkdir(parents=True, exist_ok=True)
        (OUT / f"{args.name}.json").write_text(
            json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")

    if not args.skip_general:
        result["ifeval"] = eb.run_ifeval(
            gen_fn, render, limit=args.limit, repeat=1,
            max_new=eb.IFEval_MAX_NEW_DEFAULT, seed=0, rlog=rlog)
        eb._print_task(args.name, "IFEval-33", result["ifeval"])
        _save()
        result["mmlu"] = eb.run_mmlu(
            gen_fn, render, limit=args.limit, repeat=1,
            max_new=eb.MMLU_MAX_NEW_DEFAULT, seed=0, rlog=rlog,
            shuffle=True)
        eb._print_task(args.name, "MMLU-5shot", result["mmlu"])
        _save()
        result["mmlu_0shot"] = eb.run_mmlu(
            gen_fn, render, limit=args.limit, repeat=1,
            max_new=eb.MMLU0_MAX_NEW_DEFAULT, seed=0, rlog=rlog,
            shuffle=True, mode="0shot", task_tag="mmlu_0shot")
        eb._print_task(args.name, "MMLU-0shot", result["mmlu_0shot"])
        _save()
        if not args.skip_ppl:
            result["ppl"] = eb.run_ppl(model, tok, docs=args.ppl_docs,
                                       seqlen=args.seqlen)
            print(f"[{args.name}] PPL={result['ppl']['ppl']} "
                  f"BPB={result['ppl']['bpb']} docs={result['ppl']['docs']}",
                  flush=True)
            _save()
        if not args.skip_latency:
            result["latency"] = eb.run_latency(model, tok, render)
            print(f"[{args.name}] latency={result['latency']}", flush=True)
            _save()

    if not args.skip_planability:
        result["planability"] = planability_axis(
            model, tok, render, args.repeat, 384)
        _save()

    result["minutes"] = round((time.time() - t0) / 60, 1)
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / f"{args.name}.json").write_text(
        json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")

    # ---- 统一报告（md）
    def g(task, key, default="—"):
        return (result.get(task) or {}).get(key, default)
    lines = [f"# PlanabilityBenchmark v{PB_VERSION} · {args.name}", "",
             f"模型: `{args.std_model}`"
             + (f" + adapter `{args.adapter}`" if args.adapter else "")
             + f" · device={dev} · {result['minutes']}min", "",
             "| 轴 | 指标 | 值 |", "|---|---|---|",
             f"| A 通用 | IFEval strict | {g('ifeval', 'prompt_strict_acc')} "
             f"(CI {g('ifeval', 'ci95')}) |",
             f"| A 通用 | IFEval official/loose/degen | "
             f"{g('ifeval', 'prompt_strict_acc_official')}/"
             f"{g('ifeval', 'prompt_loose_acc')}/{g('ifeval', 'degenerate_rate')} |",
             f"| A 通用 | MMLU 5-shot acc | {g('mmlu', 'acc')} "
             f"(chance {g('mmlu', 'chance')}) |",
             f"| A 通用 | MMLU 0-shot acc | {g('mmlu_0shot', 'acc')} |",
             f"| A 通用 | PPL / BPB | {g('ppl', 'ppl')} / {g('ppl', 'bpb')} |",
             f"| A 通用 | decode tok/s (p50) | {g('latency', 'decode_tps_p50')} |"]
    if result.get("planability"):
        s = result["planability"]["summary"]
        lines += [f"| B 场景 | pass^{result['planability']['repeat']}（5 次全过率）| "
                  f"**{s['pass_k_rate']}** |",
                  f"| B 场景 | mean pass rate | {s['mean_pass_rate']} |"]
        for cat, v in s["by_category"].items():
            lines.append(f"| B 场景 | {cat} pass^k | "
                         f"{v['pass_k_rate']} ({v['pass_k']}/{v['n']}) |")
        fails = [c["id"] for c in result["planability"]["cases"]
                 if not c["pass_k"]]
        if fails:
            lines += ["", f"未全过的场景: {', '.join(fails)}"]
    (OUT / f"{args.name}.md").write_text("\n".join(lines) + "\n",
                                         encoding="utf-8")
    print(f"[done] {OUT / args.name}.json / .md")
    print(f"[PB] {args.name}: IFEval={g('ifeval', 'prompt_strict_acc')} "
          f"MMLU={g('mmlu', 'acc')}/MMLU0={g('mmlu_0shot', 'acc')} "
          f"pass^{args.repeat}="
          f"{result['planability']['summary']['pass_k_rate'] if result.get('planability') else '—'}")


if __name__ == "__main__":
    main()
