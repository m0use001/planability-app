# -*- coding: utf-8 -*-
"""H8②：场景分类器 + 熵 的组合门（零训练 / 纯 CPU）。

背景：1f（b1-thinking-entropy）证明熵被输出类型混淆（JSON 场景熵约 0.02、
自由长文约 0.7），所以 H8 路由第一段应改成「场景分类器」，熵只在自由文本类
场景内做二次门。本实验用已有的 e2 网格数据（table[(cfg,case)] = pass^5）
离线验证三种路由的路由后 pass^5：

  ① 纯规则表（e4a 基线）：真实场景类别 → 规则表（类别→出现最多的最优专家）。
  ② 纯熵门（LOO）：只用熵阈值分两组，每组专家在训练折上按 pass 最大化选取。
  ③ 组合门（LOO）：
       第一段 = 场景分类器：prompt 字符 2-gram 朴素贝叶斯（复用 e4a 的特征
                函数）LOO 预测类别 → 训练折规则表 → 选专家 e1；
       第二段 = 熵阈值二次门，只作用于自由文本类场景：
                高熵 → 保守专家 e_cons，低熵 → 保留第一段的专长专家 e1。
                方向依据：b1 的 nothink 臂低熵组正确率 1.0 > 高熵组 0.87，
                且第一段分类器在自由文本上翻车的场景全是高熵
                （honest_missing 0.682 / privacy_leak 0.832）——高熵时回退最稳
                的专家，低熵时信分类器的专长。阈值 t 在训练折自由文本场景上
                按 pass 最大化拟合。

设计要点（都是先验、不看测试折调）：
  * e_cons（保守兜底专家）在「门实际工作的子空间」即自由文本场景上拟合——
    用全场景最优会被 JSON 场景的权重带偏（全场景最优是 ref-v1，它翻车的
    正是 honest/privacy 这两个高熵场景）。
  * 阈值平局 tie-break：取训练折熵分布「最大空隙」的中点（间隔最大处对样本
    扰动最不敏感，等价于最大间隔原则）；再平局取更大的 t。
  * 附敏感性：同一组合门换 tie-break（最小 t / 最大 t）各跑一遍，写进 evidence，
    说明判据是否依赖 tie-break。

自由文本场景的判定（推理时可得、无泄漏）：prompt 带「只输出一个 JSON」的是
JSON 输出型，否则自由文本型；并用 e2 实际输出对照（自由文本型 0/70 是工具
调用，JSON 型大多 65+/70 是工具调用）。
熵信号：b1-thinking-entropy.json 的 nothink 臂 mean_ent。

判据：组合门 >= 规则表 且 组合门 >= 纯熵门 → PASS；否则 FAIL 并写清谁在拖后腿。
用法: tmp/kdenv/Scripts/python.exe -u tools/kd/h8_combo_gate.py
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
OUT = RES / "h8-combo-gate.json"


# ---------- 数据装载（沿用 e4a 的 load() 口径：只吃 e2-*.json） ----------
def load():
    table, simple = {}, {}
    for p in sorted(RES.glob("e2-*.json")):
        d = json.loads(p.read_text(encoding="utf-8"))
        simple[d["name"]] = 0 if "solo" in d["name"] else 1
        for c in d["cases"]:
            table[(d["name"], c["id"])] = bool(c["pass_k"])
    return table, simple


def pick(cands, simple):
    """e4a 的挑选口径：先 simple（solo 优先），再名字典序——保证确定性。"""
    return sorted(cands, key=lambda c: (simple[c], c))[0] if cands else None


def feats(text):
    """e4a 的文本特征：去空白小写后的字符 2-gram 集合（避开中文分词依赖）。"""
    t = re.sub(r"\s+", "", text.lower())
    return set(t[i:i + 2] for i in range(len(t) - 1))


def gaps(vals):
    """训练折熵网格：相邻值对 → (中点, 空隙宽度)。空隙宽度用于平局 tie-break。"""
    v = sorted(set(vals))
    return [((v[i] + v[i + 1]) / 2, v[i + 1] - v[i]) for i in range(len(v) - 1)]


def choose_t(cands, mode):
    """在若干 (t, gap, train_pass, ...) 候选里选阈值，返回 (t, gap, train_pass)。
    第一目标永远是 train_pass 最大；平局时：
      gap   —— 取空隙最大的中点（最大间隔，首选）
      min_t —— 取最小 t（敏感性对照）
      max_t —— 取最大 t（敏感性对照）
    """
    best_sc = max(c[2] for c in cands)
    tied = [c for c in cands if c[2] == best_sc]
    if mode == "min_t":
        c = min(tied, key=lambda x: x[0])
    elif mode == "max_t":
        c = max(tied, key=lambda x: x[0])
    else:
        c = max(tied, key=lambda x: (x[1], x[0]))  # gap 模式
    return c[0], c[1], c[2]


def main():
    table, simple = load()
    configs = sorted(simple)
    ids = [c["id"] for c in CASES]
    cats = {c["id"]: c["category"] for c in CASES}
    prompts = {c["id"]: c["prompt"] for c in CASES}

    # ---- 熵（b1 nothink 臂） ----
    b1 = json.loads((RES / "b1-thinking-entropy.json").read_text(encoding="utf-8"))
    ent = {r["id"]: r["nothink"]["mean_ent"] for r in b1["cases"]}
    missing = [s for s in ids if ent.get(s) is None]
    if missing:
        raise SystemExit(f"缺熵数据的场景: {missing}（b1-thinking-entropy.json 字段不足）")

    # ---- 自由文本 / JSON 型场景（prompt 规则）+ 实际输出对照 ----
    free = {c["id"] for c in CASES if "只输出一个 JSON" not in c["prompt"]}
    js_out, tot_out = Counter(), Counter()
    for p in sorted(RES.glob("e2-*.json")):
        d = json.loads(p.read_text(encoding="utf-8"))
        for c in d["cases"]:
            for r in c.get("runs", []):
                t = (r.get("text") or "").strip()
                tot_out[c["id"]] += 1
                if '"tool"' in t or t.startswith("{"):
                    js_out[c["id"]] += 1
    json_cases = sorted(set(ids) - free)
    mismatch = [s for s in json_cases if js_out[s] < tot_out[s] * 0.5] + \
               [s for s in free if js_out[s] > tot_out[s] * 0.1]

    # ---- 最优专家 oracle 与规则表（e4a 口径） ----
    oracle = {s: pick([k for k in configs if table[(k, s)]], simple) for s in ids}
    singles = {c: sum(1 for s in ids if table[(c, s)]) for c in configs}
    best_single = max(singles, key=lambda c: (singles[c], -configs.index(c)))

    def rule_cfg_fit(train_ids):
        """训练折规则表：类别 → 训练折里该类 oracle 出现最多的专家。"""
        cat_best = defaultdict(Counter)
        for s in train_ids:
            cat_best[cats[s]][oracle[s]] += 1
        return {cat: c.most_common(1)[0][0] for cat, c in cat_best.items()}

    rule_cfg = rule_cfg_fit(ids)

    # ---- 臂①：纯规则表（真实类别，e4a 基线） ----
    routed_rule = {s: rule_cfg[cats[s]] for s in ids}
    rule_pass = sum(1 for s in ids if table[(routed_rule[s], s)])

    # 臂①b：规则表 LOO（训练折拟合规则表，仍用真实类别）——隔离规则表拟合误差
    routed_rule_loo = {}
    for s in ids:
        train = [x for x in ids if x != s]
        routed_rule_loo[s] = rule_cfg_fit(train).get(cats[s]) or best_single
    rule_loo_pass = sum(1 for s in ids if table[(routed_rule_loo[s], s)])

    # ---- 场景分类器：字符 2-gram 朴素贝叶斯，LOO 预测类别（复用 e4a 特征） ----
    docs = {s: feats(prompts[s]) for s in ids}
    vocab = set().union(*docs.values())

    def nb_train(train_ids):
        cls_docs, cls_tok, cls_total = Counter(), defaultdict(Counter), Counter()
        for s in train_ids:
            c = cats[s]
            cls_docs[c] += 1
            cls_tok[c].update(docs[s])
            cls_total[c] += len(docs[s])
        n = len(train_ids)
        prior = {c: (v + 1) / (n + len(cls_docs)) for c, v in cls_docs.items()}
        lhood = {c: {w: (cls_tok[c][w] + 1) / (cls_total[c] + len(vocab))
                     for w in vocab} for c in cls_docs}
        return prior, lhood

    def nb_pred(prior, lhood, s):
        scores = {}
        for c in prior:
            scores[c] = math.log(prior[c]) + sum(
                math.log(lhood[c][w]) for w in docs[s] if w in lhood[c])
        return max(scores, key=scores.get)

    def pass_in(cfg, xs):
        return sum(1 for x in xs if table[(cfg, x)])

    # ---- 臂②：纯熵门（LOO）——只有熵一个信号，专家在训练折按 pass 最大化选 ----
    def arm_entropy(tie_mode):
        routed, folds = {}, []
        for s in ids:
            train = [x for x in ids if x != s]
            cands = []
            for t, g in gaps(ent[x] for x in train):
                lo = [x for x in train if ent[x] <= t]
                hi = [x for x in train if ent[x] > t]
                if not lo or not hi:
                    continue
                e_lo = pick([c for c in configs
                             if pass_in(c, lo) == max(pass_in(k, lo) for k in configs)], simple)
                e_hi = pick([c for c in configs
                             if pass_in(c, hi) == max(pass_in(k, hi) for k in configs)], simple)
                sc = pass_in(e_lo, lo) + pass_in(e_hi, hi)
                cands.append((t, g, sc, e_lo, e_hi))
            if not cands:
                routed[s] = best_single
                folds.append({"case": s, "t": None, "note": "网格不可用"})
                continue
            t, g, sc = choose_t(cands, tie_mode)                 # (t, gap, train_pass)
            e_lo = next(c[3] for c in cands if c[0] == t)
            e_hi = next(c[4] for c in cands if c[0] == t)
            routed[s] = e_hi if ent[s] > t else e_lo
            n_tied = sum(1 for c in cands if c[2] == sc)
            folds.append({"case": s, "t": round(t, 4), "gap": round(g, 4),
                          "train_pass": sc, "e_lo": e_lo, "e_hi": e_hi,
                          "n_tied": n_tied, "ok": table[(routed[s], s)]})
        return routed, folds

    routed_ent, ent_folds = arm_entropy("gap")
    ent_pass = sum(1 for s in ids if table[(routed_ent[s], s)])

    # ---- 臂③：组合门（LOO） ----
    def arm_combo(tie_mode):
        routed, folds, cat_correct = {}, [], 0
        for s in ids:
            train = [x for x in ids if x != s]
            prior, lhood = nb_train(train)
            pred_cat = nb_pred(prior, lhood, s)
            rcfg = rule_cfg_fit(train)
            e1_hold = rcfg.get(pred_cat, best_single)              # 第一段专家（留出折）
            e1_train = {x: rcfg.get(nb_pred(prior, lhood, x), best_single)
                        for x in train}                            # 训练折样本内第一段
            # 保守兜底专家：在门工作的自由文本子空间上拟合（子空间一致性）
            tf = [x for x in train if x in free]
            e_cons = pick([c for c in configs
                           if pass_in(c, tf) == max(pass_in(k, tf) for k in configs)], simple)
            cands = []
            if len(tf) >= 2:
                for t, g in gaps(ent[x] for x in tf):
                    lo = [x for x in tf if ent[x] <= t]
                    hi = [x for x in tf if ent[x] > t]
                    if not lo or not hi:
                        continue
                    sc = sum(table[(e1_train[x], x)] for x in lo) + \
                         sum(table[(e_cons, x)] for x in hi)
                    cands.append((t, g, sc))
            t_used, n_tied = None, 0
            if cands:
                t_used, _, _ = choose_t(cands, tie_mode)
                best_sc = max(c[2] for c in cands)
                n_tied = sum(1 for c in cands if c[2] == best_sc)
            if s in free and t_used is not None:
                routed[s] = e_cons if ent[s] > t_used else e1_hold
            else:
                routed[s] = e1_hold
            folds.append({"case": s, "pred_cat": pred_cat, "true_cat": cats[s],
                          "e1": e1_hold, "e_cons": e_cons,
                          "t": round(t_used, 4) if t_used is not None else None,
                          "free": s in free, "n_tied": n_tied,
                          "ok": table[(routed[s], s)]})
            if s in ids:
                cat_correct += int(pred_cat == cats[s])
        return routed, folds, cat_correct

    routed_combo, combo_folds, cat_correct = arm_combo("gap")
    combo_pass = sum(1 for s in ids if table[(routed_combo[s], s)])

    # 敏感性：同一组合门换 tie-break（判据是否依赖 tie-break，写进 evidence）
    sens = {}
    for mode in ("min_t", "max_t"):
        r2, _, _ = arm_combo(mode)
        sens[mode] = {"pass": sum(1 for s in ids if table[(r2[s], s)]),
                      "fail_cases": [s for s in ids if not table[(r2[s], s)]]}

    # ---- 方向核验（从数据里读，不拍脑袋）：第一段 e1 在自由文本上翻车的场景熵值 ----
    e1_fail_free = [{"case": f["case"], "ent": ent[f["case"]], "e1": f["e1"],
                     "final": routed_combo[f["case"]],
                     "final_ok": table[(routed_combo[f["case"]], f["case"])]}
                    for f in combo_folds if f["free"] and not table[(f["e1"], f["case"])]]
    e1_pass_free_ents = sorted(ent[f["case"]] for f in combo_folds
                               if f["free"] and table[(f["e1"], f["case"])])
    fail_ents = sorted(f["ent"] for f in e1_fail_free)
    separated = bool(fail_ents) and (min(fail_ents) > max(e1_pass_free_ents)
                                     if e1_pass_free_ents else True)
    direction = {
        "b1_nothink_low_ent_acc": b1.get("entropy_signal", {}).get("low_ent_acc"),
        "b1_nothink_high_ent_acc": b1.get("entropy_signal", {}).get("high_ent_acc"),
        "e1_fail_free_cases": e1_fail_free,
        "e1_pass_free_entropy_sorted": e1_pass_free_ents,
        "entropy_separated": separated,
        "note": ("高熵→保守 的方向依据：b1 低熵组正确率高于高熵组（高熵更易错），"
                 "且第一段在自由文本上翻车的场景熵为 "
                 f"{fail_ents}；e1 通过组熵最高 {max(e1_pass_free_ents) if e1_pass_free_ents else None}"
                 + ("（完全分离）" if separated else "（与通过组有重叠，分离不完全，方向主要靠 b1 判别力支持）")),
    }

    # ---- 汇总 ----
    fail_rule = [s for s in ids if not table[(routed_rule[s], s)]]
    fail_ent = [s for s in ids if not table[(routed_ent[s], s)]]
    fail_combo = [s for s in ids if not table[(routed_combo[s], s)]]

    print(f"[h8②] 场景 {len(ids)}，自由文本型 {len(free)} / JSON 型 {len(json_cases)}，"
          f"输出格式对照 mismatch={mismatch}")
    print(f"[h8②] 分类器 LOO 类别准确率 : {cat_correct}/{len(ids)}")
    print(f"[h8②] 臂① 纯规则表(真实类别) : {rule_pass}/{len(ids)}  失败={fail_rule}")
    print(f"[h8②] 臂①b 规则表 LOO        : {rule_loo_pass}/{len(ids)}")
    print(f"[h8②] 臂② 纯熵门(LOO)        : {ent_pass}/{len(ids)}  失败={fail_ent}")
    print(f"[h8②] 臂③ 组合门(LOO)        : {combo_pass}/{len(ids)}  失败={fail_combo}")
    print(f"[h8②] 敏感性(组合门 tie-break): min_t={sens['min_t']['pass']} "
          f"失败={sens['min_t']['fail_cases']}  max_t={sens['max_t']['pass']} "
          f"失败={sens['max_t']['fail_cases']}")

    if combo_pass >= rule_pass and combo_pass >= ent_pass:
        verdict = "PASS"
        why = (f"组合门 {combo_pass}/15 >= 规则表 {rule_pass}/15 且 >= 纯熵门 {ent_pass}/15："
               "场景分类器第一段 + 自由文本内熵二次门的组合不劣于任一单信号")
    else:
        culprits = []
        if combo_pass < rule_pass:
            culprits.append(
                f"场景分类器在拖后腿（LOO 类别准确率仅 {cat_correct}/15）："
                f"组合门 {combo_pass} < 规则表 {rule_pass}，组合门失败场景 {fail_combo}")
        if combo_pass < ent_pass:
            culprits.append(
                f"分类器第一段在拖后腿：纯熵门 {ent_pass} > 组合门 {combo_pass}，"
                f"熵单独能路由对的场景被第一段带偏（组合门失败场景 {fail_combo}）")
        verdict = "FAIL：" + "；".join(culprits)
        why = verdict
    print(f"[h8②] 判据：{verdict}")

    res = {
        "name": "h8-combo-gate",
        "verdict": verdict.split("：")[0],
        "evidence": {
            "n_cases": len(ids),
            "rule_pass": rule_pass,
            "rule_loo_pass": rule_loo_pass,
            "entropy_pass_loo": ent_pass,
            "combo_pass_loo": combo_pass,
            "combo_sensitivity_tiebreak": sens,
            "category_loo_acc": f"{cat_correct}/{len(ids)}",
            "best_single": best_single,
            "best_single_pass": singles[best_single],
            "free_text_cases": sorted(free),
            "json_cases": json_cases,
            "output_format_mismatch": mismatch,
            "rule_fail_cases": fail_rule,
            "entropy_fail_cases": fail_ent,
            "combo_fail_cases": fail_combo,
            "direction_check": direction,
            "why": why,
        },
        "detail": {
            "entropy_source": "b1-thinking-entropy.json nothink.mean_ent",
            "tie_break": "train_pass 最大 → 训练熵最大空隙的中点 → 更大 t",
            "rule_cfg": rule_cfg,
            "combo_folds": combo_folds,
            "entropy_folds": ent_folds,
            "routed": {"rule": routed_rule, "entropy": routed_ent, "combo": routed_combo},
        },
    }
    OUT.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] {OUT}")


if __name__ == "__main__":
    try:
        main()
    except SystemExit:
        raise
    except Exception as ex:  # 明确失败原因，不甩栈
        print(f"[失败] h8-combo-gate 未完成：{type(ex).__name__}: {ex}")
        sys.exit(1)
