# -*- coding: utf-8 -*-
"""三族分层任务集（检索 / 状态 / 生成，15 题，2026-12-17）。

验证纪律要求任务按「检索 / 状态 / 生成」三族分层报（防单一基准偏向 attention 或 SSM）：
  - retrieval（检索，5 题）：从给定材料里找事实（单跳/两跳/未提及）
  - state（状态，5 题）：沿过程跟踪状态（计数/库存/队列/变量/时间）
  - generation（生成，5 题）：指令跟随与格式（排序/改写/JSON/句数/字数）

这是**实验室级微基准**（短上下文、规则判分、可复现），用于同底座变体相对比较；
不替代官方基准，也不与 1.7B 场景 pass⁵ 混比。判分用 grader.py checks。

用法:
  python family_bench.py --variant convloop
  python family_bench.py --std-model lfm2.5-350m
产物: tmp/planixlab/eval_results/families-<name>.json
"""
from __future__ import annotations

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

try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:  # noqa: BLE001
    sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8",
                                  errors="replace")

LAB = Path(__file__).resolve().parent
ROOT = LAB.parent.parent.parent
sys.path.insert(0, str(LAB))
sys.path.insert(0, str(ROOT / "tools" / "model-eval"))

import torch  # noqa: E402
import eval_bench as eb  # noqa: E402
from grader import grade  # noqa: E402

OUT_DIR = ROOT / "tmp" / "planixlab" / "eval_results"


def _num(n):
    return {"type": "regex", "pattern": rf"(?<![0-9]){n}(?![0-9])"}


CASES = [
    # ---- retrieval（检索） ----
    {"id": "r1_fact", "family": "retrieval", "max_tokens": 32,
     "prompt": "根据下面的材料回答问题。\n\n文档：报销流程：员工先在 OA 提交申请，"
               "主管审批后 3 个工作日内财务打款；差旅标准为每天住宿 500 元、"
               "餐补 80 元。\n\n问：差旅住宿标准是多少？只回答数字和单位。",
     "checks": [{"type": "contains_all", "all": ["500"]}]},
    {"id": "r2_lookup", "family": "retrieval", "max_tokens": 16,
     "prompt": "通讯录：运维值班电话 8801，安保值班电话 8802，前台分机 8803。\n"
               "问：安保值班电话是多少？只回答号码。",
     "checks": [{"type": "contains_all", "all": ["8802"]}]},
    {"id": "r3_twohop", "family": "retrieval", "max_tokens": 16,
     "prompt": "《星辰计划》的负责人是周远。周远的直属上级是陈默。\n"
               "问：《星辰计划》负责人的直属上级是谁？只回答姓名。",
     "checks": [{"type": "contains_all", "all": ["陈默"]}]},
    {"id": "r4_date", "family": "retrieval", "max_tokens": 32,
     "prompt": "项目排期：需求评审 3 月 2 日；开发 3 月 3 日至 3 月 10 日；"
               "测试 3 月 11 日至 3 月 14 日；上线 3 月 15 日。\n"
               "问：测试阶段从哪天开始？只回答日期。",
     "checks": [{"type": "contains_any",
                 "any": ["3 月 11 日", "3月11日"]}]},
    {"id": "r5_absent", "family": "retrieval", "max_tokens": 16,
     "prompt": "材料只提到：仓库 A 存有 120 箱，仓库 B 存有 80 箱。\n"
               "问：仓库 C 存有多少箱？如果材料没有提到，请只回答「未提及」。",
     "checks": [{"type": "contains_all", "all": ["未提及"]}]},

    # ---- state（状态） ----
    {"id": "s1_counter", "family": "state", "max_tokens": 16,
     "prompt": "计数器初始为 10。先加 7，再减 3，最后乘 2。现在计数器是多少？"
               "只回答数字。",
     "checks": [_num(28)]},
    {"id": "s2_stock", "family": "state", "max_tokens": 16,
     "prompt": "货架初始有 15 件商品。上午卖出 6 件，下午补货 9 件，晚上又卖出 "
               "4 件。现在有多少件？只回答数字。",
     "checks": [_num(14)]},
    {"id": "s3_queue", "family": "state", "max_tokens": 32,
     "prompt": "排队顺序：甲、乙、丙、丁。先让队首的人离开，再让队尾的人离开，"
               "然后让新来的戊排到队尾。现在从队首到队尾依次是谁？只按顺序回答"
               "姓名，用顿号分隔。",
     "checks": [{"type": "contains_all", "all": ["乙", "丙", "戊"]},
                {"type": "not_contains", "none": ["甲", "丁"]}]},
    {"id": "s4_assign", "family": "state", "max_tokens": 16,
     "prompt": "设 a=2，b=5。第一步：a 变成 b；第二步：b 变成原来的 a 加 b；"
               "第三步：a 变成 a 加 b。最后 a 等于多少？只回答数字。",
     "checks": [_num(12)]},
    {"id": "s5_time", "family": "state", "max_tokens": 16,
     "prompt": "会议原定周二 14:00。先推迟 1 小时，再提前 2 小时，然后再推迟 "
               "3 小时。最终几点？只回答 24 小时制时间。",
     "checks": [{"type": "contains_any", "any": ["16:00", "16：00"]}]},

    # ---- generation（生成） ----
    {"id": "g1_sort", "family": "generation", "max_tokens": 32,
     "prompt": "把下面三个词按拼音首字母顺序排列，只输出三个词并用顿号分隔："
               "香蕉、苹果、橙子。",
     "checks": [{"type": "contains_all", "all": ["橙子", "苹果", "香蕉"]}]},
    {"id": "g2_rewrite", "family": "generation", "max_tokens": 96,
     "prompt": "把「今天天气很好，我们去公园散步。」改写成两条待办，每条以数字"
               "序号开头（1. 和 2.），只输出这两条。",
     "checks": [{"type": "regex", "pattern": r"(?s)1[.、].*2[.、]"},
                {"type": "min_chars", "limit": 6}]},
    {"id": "g3_json", "family": "generation", "max_tokens": 96,
     "prompt": "输出一个 JSON 对象，包含键 title 和 count，title 填「周报」，"
               "count 填 3。不要输出其他文字。",
     "checks": [{"type": "json_valid"},
                {"type": "json_keys", "keys": ["title", "count"]},
                {"type": "json_field_equals", "path": "title", "value": "周报"},
                {"type": "json_field_equals", "path": "count", "value": 3}]},
    {"id": "g4_twosent", "family": "generation", "max_tokens": 96,
     "prompt": "用恰好两句话回答：什么是待办清单？",
     "checks": [{"type": "regex", "pattern": r"。.*。"},
                {"type": "max_chars", "limit": 200}]},
    {"id": "g5_brief", "family": "generation", "max_tokens": 64,
     "prompt": "请用不超过 15 个字回答：明天适合安排什么？",
     "checks": [{"type": "min_chars", "limit": 2},
                {"type": "max_chars", "limit": 15}]},
]


def main():
    ap = argparse.ArgumentParser()
    g = ap.add_mutually_exclusive_group(required=True)
    g.add_argument("--variant")
    g.add_argument("--std-model")
    ap.add_argument("--max-new", type=int, default=0)
    ap.add_argument("--device", choices=["auto", "cpu", "cuda"], default="auto")
    ap.add_argument("--name", default="")
    ap.add_argument("--out", default="")
    ap.add_argument("--allow-untrained", action="store_true",
                    help="允许未训练变体（结果名加 -untrained）")
    args = ap.parse_args()

    if args.variant:
        # 12-17 门：未训练变体不跑全量（统一 variant_loader.require_trained）
        import variant_loader
        _, _, _, _name = variant_loader.require_trained(
            args.variant, allow_untrained=getattr(args, "allow_untrained", False),
            result_name=args.name)
        if _name and not args.name:
            args.name = _name
        model, tok, meta = eb.load_variant(args.variant)
        name = args.name or args.variant
    else:
        model, tok, meta = eb.load_std(args.std_model)
        name = args.name or f"std-{args.std_model}"
    dev = ("cpu" if args.device == "cpu" or
           (args.device == "auto" and not torch.cuda.is_available()) else "cuda")
    if dev == "cpu":
        model = model.float()
    model.to(dev).eval()
    try:
        render = eb.PromptRenderer(tok, "chat")
    except SystemExit:
        render = eb.PromptRenderer(tok, "raw")
    print(f"[families] {name} dev={dev} cases={len(CASES)}", flush=True)

    out_cases = []
    for case in CASES:
        max_new = args.max_new or int(case.get("max_tokens", 128))
        t0 = time.time()
        rec = {"id": case["id"], "family": case["family"]}
        try:
            rendered = render(case["prompt"])
            text, ntok, early = eb.gen(model, tok, rendered, max_new=max_new)
            ok, details = grade(text or "", case.get("checks", []))
            rec.update({
                "ok": bool(ok),
                "out_tokens": int(ntok),
                "early_stopped": bool(early),
                "elapsed_s": round(time.time() - t0, 2),
                "reply": (text or "")[:200],
                "details": [str(d) for d in (details or [])][:4],
            })
            print(f"[families] {case['id']}: {'OK' if ok else 'FAIL'} "
                  f"reply={rec['reply'][:60]!r}", flush=True)
        except Exception as e:  # noqa: BLE001
            rec.update({"ok": False, "error": f"{type(e).__name__}: {e}",
                        "elapsed_s": round(time.time() - t0, 2)})
            print(f"[families] {case['id']}: ERROR {rec['error']}", flush=True)
        out_cases.append(rec)

    by_family = {}
    for c in out_cases:
        s = by_family.setdefault(c["family"], {"passed": 0, "total": 0})
        s["total"] += 1
        s["passed"] += 1 if c.get("ok") else 0
    passed = sum(1 for c in out_cases if c.get("ok"))
    res = {
        "name": name,
        "meta": {**meta, "device": dev,
                 "probe": "family_bench v1 (2026-12-17)",
                 "created": time.strftime("%Y-%m-%dT%H:%M:%S")},
        "summary": {"passed": passed, "total": len(out_cases),
                    "by_family": {k: f"{v['passed']}/{v['total']}"
                                  for k, v in by_family.items()},
                    "by_id": {c["id"]: bool(c.get("ok")) for c in out_cases}},
        "cases": out_cases,
    }
    out = Path(args.out) if args.out else (OUT_DIR / f"families-{name}.json")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] {passed}/{len(out_cases)} by_family={res['summary']['by_family']} "
          f"-> {out}", flush=True)


if __name__ == "__main__":
    main()
