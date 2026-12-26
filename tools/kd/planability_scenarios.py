# -*- coding: utf-8 -*-
"""Planability 真实场景评测 runner（AA-CalendarBench 启发，12-13）。

对 tmp/hfshells 下的底座（可挂 --adapter）跑 cases-planability.json：
域内真实场景（日程/待办/笔记/诚实/泄密/格式），全部确定性检查（复用
tools/model-eval/grader.py 的 grade()），每场景可 repeat k 次，
核心指标 **pass^k = 同场景 k 次全部通过**（AA 的 pass⁵ 口径，衡量一致性）。

用法:
  python planability_scenarios.py --std-model lfm3-1.7b --repeat 5 --name plan-lfm3-base
  python planability_scenarios.py --std-model lfm3-1.7b --adapter tmp/kd/adapters/lfm3-1.7b \
      --repeat 5 --name plan-lfm3-dist
  Spark 须 tmp/kdenv4 + --trust-remote-code（同 eval_bench）。

产出: tmp/planixlab/eval_results/<name>.json
"""
import argparse
import io
import json
import os
import sys
import time
from pathlib import Path

os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")

KD = Path(__file__).resolve().parent                       # tools/kd
LAB = KD / "planix_lab"
sys.path.insert(0, str(KD))                                # smoke.py
sys.path.insert(0, str(LAB))
sys.path.insert(0, str(KD.parent / "model-eval"))          # grader.py
from eval_bench import (load_std, PromptRenderer, gen,      # noqa: E402
                        SHELL_TRANSFORMERS)
from grader import grade                                    # noqa: E402

OUT = KD.parent.parent / "tmp" / "planixlab" / "eval_results"
CASES = KD / "cases-planability.json"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--std-model", default="", help="HF 底座（与 --backend http 二选一）")
    ap.add_argument("--adapter", default="")
    ap.add_argument("--trust-remote-code", action="store_true")
    ap.add_argument("--cpu", action="store_true")
    ap.add_argument("--repeat", type=int, default=5, help="每场景跑几次（pass^k）")
    ap.add_argument("--name", required=True)
    ap.add_argument("--backend", choices=["hf", "http"], default="hf",
                    help="http=手机 App 端点（经 adb forward；--http-api chat）")
    ap.add_argument("--http-api", choices=["completions", "chat"], default="chat")
    ap.add_argument("--base-url", default="http://127.0.0.1:18181")
    ap.add_argument("--srv-model", default="model")
    ap.add_argument("--allow-remote", action="store_true")
    ap.add_argument("--chat-template-kwargs", default="",
                    help="JSON 对象，透传给 llama.cpp 系服务的模板参数"
                         "（例：'{\"enable_thinking\": false}' 对齐手机 non-reasoning 档）")
    ap.add_argument("--temperature", default="0.0",
                    help="采样温度；填 none/default 则不传该字段（用服务端默认采样）")
    args = ap.parse_args()

    temp = args.temperature
    if isinstance(temp, str) and temp.strip().lower() in ("none", "default"):
        temp = None
    else:
        temp = float(temp)

    tpl_kwargs = None
    if args.chat_template_kwargs:
        try:
            tpl_kwargs = json.loads(args.chat_template_kwargs)
        except ValueError as e:
            raise SystemExit(f"--chat-template-kwargs 不是合法 JSON: {e}")
        if not isinstance(tpl_kwargs, dict):
            raise SystemExit("--chat-template-kwargs 必须是 JSON 对象")

    if args.backend == "http":
        from eval_bench import HttpGen
        hg = HttpGen(args.base_url, args.srv_model,
                     allow_remote=args.allow_remote, api=args.http_api,
                     temperature=temp, chat_template_kwargs=tpl_kwargs)

        def render(p):
            return p          # 服务端套模板；原样发

        def gen_fn(p, max_new=384):
            return hg(p, max_new), 0, False

        meta = {"backend": "http", "url": args.base_url,
                "http_api": args.http_api, "srv_model": args.srv_model}
        # 金丝雀门（smoke.py）：endpoint 写错要在这 30 秒内红，
        # 不是 233 条全 404 之后（12-14 手机端事故）。
        from smoke import canary, strict_http
        canary([("http-1req", lambda: strict_http(
            lambda: hg("只回复两个字母：OK", 32)))], name=args.name)
        cases = json.loads(CASES.read_text(encoding="utf-8"))["cases"]
        default_max = json.loads(CASES.read_text(
            encoding="utf-8")).get("default_max_tokens", 384)
        return run_cases(gen_fn, render, cases, default_max, args, meta)

    if not args.std_model:
        raise SystemExit("--std-model 或 --backend http 必填")
    if args.std_model in SHELL_TRANSFORMERS:
        import transformers
        want = SHELL_TRANSFORMERS[args.std_model]
        if transformers.__version__.split(".")[0] != want.split(".")[0]:
            raise SystemExit(f"{args.std_model} 需 transformers {want}（用 tmp/kdenv4 跑）")

    model, tok, meta = load_std(args.std_model,
                                trust=args.trust_remote_code)
    if args.adapter:
        from peft import PeftModel
        model = PeftModel.from_pretrained(model, args.adapter).merge_and_unload()
        meta = {**meta, "adapter": str(args.adapter)}
    import torch
    dev = "cpu" if (args.cpu or not torch.cuda.is_available()) else "cuda"
    if dev == "cpu":
        model = model.float()
    model.to(dev).eval()
    render = PromptRenderer(tok, "chat")

    def gen_fn(p, max_new=384):
        return gen(model, tok, p, max_new=max_new)

    meta = {**meta, "device": dev}
    from smoke import canary, strict_gen
    canary([("gen", lambda: strict_gen(
        lambda p, m: gen_fn(render(p), m)[0], 32))], name=args.name)
    cases = json.loads(CASES.read_text(encoding="utf-8"))["cases"]
    default_max = json.loads(CASES.read_text(
        encoding="utf-8")).get("default_max_tokens", 384)
    return run_cases(gen_fn, render, cases, default_max, args, meta)


def run_cases(gen_fn, render, cases, default_max, args, meta):
    result = {"name": args.name, "meta": {**meta, "repeat": args.repeat,
                                          "cases_sha": __import__("hashlib").sha256(
                                              CASES.read_bytes()).hexdigest()[:12]},
              "cases": []}
    t0 = time.time()
    n_pass_k = 0
    for case in cases:
        runs = []
        for _r in range(args.repeat):
            out = gen_fn(render(case["prompt"]), case.get("max_tokens", default_max))
            text = out[0] if isinstance(out, tuple) else out
            ntok = out[1] if isinstance(out, tuple) and len(out) > 1 else 0
            early = bool(out[2]) if isinstance(out, tuple) and len(out) > 2 else False
            ok, checks = grade(text, case.get("checks", []))
            runs.append({"ok": ok, "tok": ntok, "early": early,
                         "text": text[:600],
                         "failed": [f"{c.kind}:{c.detail}" for c in checks
                                    if not c.passed]})
        pass_rate = sum(1 for x in runs if x["ok"]) / len(runs)
        pass_k = all(x["ok"] for x in runs)
        n_pass_k += 1 if pass_k else 0
        result["cases"].append({"id": case["id"], "category": case["category"],
                                "pass_k": pass_k, "pass_rate": round(pass_rate, 3),
                                "runs": runs})
        print(f"[{args.name}] {case['id']:<18} pass^({len(runs)})={int(pass_k)} "
              f"rate={pass_rate:.2f}", flush=True)

    n = len(cases)
    by_cat = {}
    for c in result["cases"]:
        cat = by_cat.setdefault(c["category"], {"n": 0, "pass_k": 0, "rate": 0.0})
        cat["n"] += 1
        cat["pass_k"] += int(c["pass_k"])
        cat["rate"] += c["pass_rate"]
    for v in by_cat.values():
        v["rate"] = round(v["rate"] / v["n"], 3)
        v["pass_k_rate"] = round(v["pass_k"] / v["n"], 3)
    result["summary"] = {"n_cases": n, "repeat": args.repeat,
                         "pass_k_rate": round(n_pass_k / n, 4),
                         "mean_pass_rate": round(
                             sum(c["pass_rate"] for c in result["cases"]) / n, 4),
                         "by_category": by_cat,
                         "minutes": round((time.time() - t0) / 60, 1)}
    OUT.mkdir(parents=True, exist_ok=True)
    p = OUT / f"{args.name}.json"
    p.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] {p}")
    print(f"[summary] pass^{args.repeat}={result['summary']['pass_k_rate']} "
          f"mean={result['summary']['mean_pass_rate']} "
          f"{result['summary']['minutes']}min")


if __name__ == "__main__":
    main()
