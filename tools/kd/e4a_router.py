# -*- coding: utf-8 -*-
"""E4a 路由器（零训练/CPU）：用 E2 的「场景→最优专家」当标注，对比两臂。
 ①规则表：场景类别→出现次数最多的专家（免费基线，z=category）。
  ②文本 gate：从 prompt 词袋学一个朴素贝叶斯分类器→专家（z=文本），5 折留一交叉验证。
  看文本 gate 能否赢规则表——赢则值得做 E4b（真 hidden-based gate），输则 H7 规则路由定案。
  判据：文本 gate 的路由后 pass^5 ≥ 规则表，且 ≥ 最佳单专家。
"""
import io
import json
import math
import re
import sys
from collections import Counter, defaultdict
from pathlib import Path

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
ROOT = Path(r"D:\◆\Planability")
RES = ROOT / "tmp" / "planixlab" / "eval_results"
CASES = json.loads((ROOT / "tools" / "kd" / "cases-planability.json").read_text(encoding="utf-8"))["cases"]


def load():
    table, simple = {}, {}
    for p in sorted(RES.glob("e2-*.json")):
        d = json.loads(p.read_text(encoding="utf-8"))
        simple[d["name"]] = 0 if "solo" in d["name"] else 1
        for c in d["cases"]:
            table[(d["name"], c["id"])] = bool(c["pass_k"])
    return table, simple


def pick(cands, simple):
    return sorted(cands, key=lambda c: (simple[c], c))[0] if cands else None


def main():
    table, simple = load()
    configs = sorted(simple)
    ids = [c["id"] for c in CASES]
    cats = {c["id"]: c["category"] for c in CASES}
    prompts = {c["id"]: c["prompt"] for c in CASES}
    oracle = {s: pick([k for k in configs if table[(k, s)]], simple) for s in ids}
    cat_best = defaultdict(Counter)
    for s in ids:
        cat_best[cats[s]][oracle[s]] += 1
    rule_cfg = {cat: c.most_common(1)[0][0] for cat, c in cat_best.items()}

    def routed_pass(choice):
        ok = sum(1 for s in ids if choice(s) and table[(choice(s), s)])
        return ok, ok / len(ids)

    # 臂 1：规则表（z=类别）
    r_ok, r_rate = routed_pass(lambda s: rule_cfg.get(cats[s]))
    # 臂 1b：全局固定最优单专家
    singles = {c: sum(1 for s in ids if table[(c, s)]) for c in configs}
    best_single = max(singles, key=singles.get)

    # 臂 2：朴素贝叶斯词袋 gate（中文按 2-gram 字符，避开分词依赖）
    def feats(text):
        t = re.sub(r"\s+", "", text.lower())
        return set(t[i:i + 2] for i in range(len(t) - 1))
    docs = {s: feats(prompts[s]) for s in ids}
    vocab = set().union(*docs.values())

    def nb_train(train_ids):
        cls_docs = Counter()
        cls_tok = defaultdict(Counter)
        cls_total = Counter()
        for s in train_ids:
            c = oracle[s]
            cls_docs[c] += 1
            cls_tok[c].update(docs[s])
            cls_total[c] += len(docs[s])
        n = len(train_ids)
        prior = {c: (v + 1) / (n + len(cls_docs)) for c, v in cls_docs.items()}
        lhood = {}
        for c in cls_docs:
            lhood[c] = {w: (cls_tok[c][w] + 1) / (cls_total[c] + len(vocab))
                        for w in vocab}
        return prior, lhood

    def nb_pred(prior, lhood, s):
        scores = {}
        for c in prior:
            scores[c] = math.log(prior[c]) + sum(
                math.log(lhood[c][w]) for w in docs[s] if w in lhood[c])
        return max(scores, key=scores.get)

    loo_ok = 0
    for s in ids:
        prior, lhood = nb_train([x for x in ids if x != s])
        if table[(nb_pred(prior, lhood, s), s)]:
            loo_ok += 1

    print(f"[e4a] oracle 上界      : {sum(1 for s in ids if table[(oracle[s], s)])}/15")
    print(f"[e4a] 规则表(z=类别)    : {r_ok}/15  best_cfg={best_single}({singles[best_single]}/15)")
    print(f"[e4a] 文本 gate(LOO)   : {loo_ok}/15")
    verdict = ("PASS：文本 gate 可学，值得 E4b 真 gate" if loo_ok > r_ok
               else "FAIL/H7定案：文本 gate 未赢规则表，用类别规则路由")
    print(f"[e4a] 判据：{verdict}")
    out = RES / "e4a-router.json"
    out.write_text(json.dumps({"oracle": oracle, "rule_cfg": rule_cfg,
        "rule_pass": r_ok, "best_single": best_single, "single_pass": singles[best_single],
        "text_gate_loo_pass": loo_ok, "verdict": verdict}, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] {out}")


if __name__ == "__main__":
    main()
