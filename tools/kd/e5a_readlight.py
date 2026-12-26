# -*- coding: utf-8 -*-
"""E5a 读轻代理（H14，零训练/CPU）：「该挂哪个专家」是否必须读完整 prompt？
 若只读前 K 个字符就能判对场景类别 → 路由决策不需要长 prefill → 「读轻」在端侧有根。
 做法：LOO 关键词规则（从其他场景的 prompt 前 K 字里学每类特征 2-gram，去跨类共现），
  判当前场景类别 → 用 E4a 的类别→专家规则表选配置 → 查 E2 的 pass_k 表算 pass^5。
 对比 K=40/80/160/全文。判据：K=40 的 pass^5 ≥ 全文−1 场景 → 读轻成立。
"""
import io
import json
import sys
from collections import Counter, defaultdict
from pathlib import Path

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
ROOT = Path(r"D:\◆\Planability")
RES = ROOT / "tmp" / "planixlab" / "eval_results"
CASES = json.loads((ROOT / "tools" / "kd" / "cases-planability.json").read_text(encoding="utf-8"))["cases"]
ROUTER = json.loads((RES / "e4a-router.json").read_text(encoding="utf-8"))


def load_pass():
    table, simple = {}, {}
    for p in sorted(RES.glob("e2-*.json")):
        d = json.loads(p.read_text(encoding="utf-8"))
        simple[d["name"]] = 0 if "solo" in d["name"] else 1
        for c in d["cases"]:
            table[(d["name"], c["id"])] = bool(c["pass_k"])
    return table, simple


def feats(text):
    s = "".join(ch for ch in text.lower() if "\u4e00" <= ch <= "\u9fff" or ch.isalnum())
    return set(s[i:i + 2] for i in range(len(s) - 1))


def learn_rules(train, k):
    doc = {c["id"]: feats(c["prompt"][:k] if k else c["prompt"]) for c in train}
    bycat = defaultdict(Counter)
    for c in train:
        bycat[c["category"]].update(doc[c["id"]])
    # 保留每类在 %train 中独有的 2-gram（只在本类出现）
    rules = {}
    for cat, cnt in bycat.items():
        others = set().union(*[set(bycat[o]) for o in bycat if o != cat]) if len(bycat) > 1 else set()
        rules[cat] = {w for w, n in cnt.items() if w not in others and n >= 2}
    return rules, doc


def main():
    table, _ = load_pass()
    rule_cfg = ROUTER["rule_cfg"]
    ids = [c["id"] for c in CASES]
    cats = {c["id"]: c["category"] for c in CASES}
    results = {}
    for k in (40, 80, 160, 0):
        ok_cat, ok_pass = 0, 0
        for c in CASES:
            train = [x for x in CASES if x["id"] != c["id"]]
            rules, _ = learn_rules(train, k)
            f = feats(c["prompt"][:k] if k else c["prompt"])
            scores = {cat: len(f & ws) for cat, ws in rules.items()}
            pred = max(scores, key=scores.get) if any(scores.values()) else "schedule"
            if not any(scores.values()):
                pred = "schedule"  # 兜底：最大类先验
            ok_cat += int(pred == c["category"])
            cfg = rule_cfg.get(pred)
            ok_pass += int(bool(cfg) and table[(cfg, c["id"])])
        results[str(k) if k else "full"] = {"cat_acc": round(ok_cat / 15, 3),
                                          "routed_pass5": ok_pass}
        print(f"[e5a] 前{k or '全文':<4}字: 类别判对 {ok_cat}/15, 路由 pass⁵ {ok_pass}/15", flush=True)
    base = results["full"]["routed_pass5"]
    thin = results["40"]["routed_pass5"]
    verdict = "PASS：读轻成立（开头40字即可决策）" if thin >= base - 1 else "FAIL：必须读全文"
    print(f"[e5a] 判据：{verdict}")
    (RES / "e5a-readlight.json").write_text(json.dumps(
        {"results": results, "verdict": verdict}, ensure_ascii=False, indent=2), encoding="utf-8")
    print("[done] e5a-readlight.json")


if __name__ == "__main__":
    main()
