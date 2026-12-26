# -*- coding: utf-8 -*-
"""H3④ 端侧热预算在线调阈值（离线回放，零训练 / 纯 CPU）。

背景：H3④ = 把热预算（端侧温度/电量档）当输入，在线调早退阈值。依赖 H3③ exit head
（还没训），所以本任务只做「阈值策略设计 + 离线回放验证」：用 b1-early-exit.json 的
15 场景深度-准确率数据，从数据里算出三档热预算对应的深度阈值，再逐场景回放成本与损失。

三档策略（阈值必须从数据算，不能拍脑袋）：
  热 = 全深度 24（不早退，基线）
  温 = 15 场景平均 agree 曲线上「最浅且 agree ≥ 0.90」的深度
  冷 = 平均 agree 曲线上「最浅且 agree ≥ 0.80」的深度
判据：温档省 ≥25% 层数 且 agree 损失 ≤0.02 → PASS；否则 FAIL（写清省多少/丢多少）。
用法: tmp/kdenv/Scripts/python.exe -u tools/kd/h3_thermal_threshold.py
"""
import io
import json
import sys
import time
from pathlib import Path

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
ROOT = Path(r"D:\◆\Planability")
RES = ROOT / "tmp" / "planixlab" / "eval_results"
B1 = RES / "b1-early-exit.json"
OUT = RES / "h3-thermal-threshold.json"
DEPTHS = [6, 12, 18, 21, 24]
FULL = 24
WARM_TH, COLD_TH = 0.90, 0.80     # 阈值（题目给定档位），深度由曲线选出
MIN_SAVING, MAX_LOSS = 0.25, 0.02  # 判据


def main():
    if not B1.exists():
        print(f"[fatal] 缺少数据源 {B1}", flush=True)
        sys.exit(1)
    b1 = json.loads(B1.read_text(encoding="utf-8"))
    cases = b1.get("cases", [])
    if len(cases) < 10:
        print(f"[fatal] 场景数 {len(cases)} 过少，无法回放", flush=True)
        sys.exit(1)
    n = len(cases)

    # 1) 深度 → 15 场景平均 agree 曲线
    curve = {k: round(sum(float(c.get(f"agree@{k}", 0.0)) for c in cases) / n, 4)
             for k in DEPTHS}
    print("[h3t] 平均 agree 曲线: " + " ".join(f"d{k}={v}" for k, v in curve.items()),
          flush=True)

    def pick_depth(th):
        """曲线上最浅且 agree ≥ th 的深度；全都达不到则退回全深度。"""
        for k in DEPTHS:
            if curve[k] >= th:
                return k
        return FULL

    depths = {"hot": FULL, "warm": pick_depth(WARM_TH), "cold": pick_depth(COLD_TH)}
    print(f"[h3t] 三档深度: 热={depths['hot']} 温={depths['warm']} 冷={depths['cold']}",
          flush=True)

    # 2) 逐场景离线回放：成本（层数）与 agree 损失
    def replay(depth):
        layers = [depth] * n
        agrees = [float(c.get(f"agree@{depth}", 0.0)) for c in cases]
        fulls = [float(c.get(f"agree@{FULL}", 0.0)) for c in cases]
        losses = [f - a for f, a in zip(fulls, agrees)]
        mean_layers = sum(layers) / n
        return {
            "depth": depth,
            "mean_layers": round(mean_layers, 2),
            "saving_vs_hot": round((FULL - mean_layers) / FULL, 4),
            "mean_agree": round(sum(agrees) / n, 4),
            "mean_loss_vs_hot": round(sum(losses) / n, 4),
            "max_loss_case": round(max(losses), 4),
        }

    tiers = {t: replay(d) for t, d in depths.items()}
    warm, cold, hot = tiers["warm"], tiers["cold"], tiers["hot"]

    # 3) Pareto 表：把每个候选深度都当一个策略点列出来
    pareto = [replay(k) for k in DEPTHS]
    for p in pareto:
        print(f"[h3t] 深度{p['depth']:>2}: 层数{p['mean_layers']:>5} "
              f"省{p['saving_vs_hot']:.1%} agree{p['mean_agree']:.4f} "
              f"损失{p['mean_loss_vs_hot']:.4f}", flush=True)

    # 4) 补充口径（仅供参照，不参与判据）：逐场景阈值 vs 相对阈值
    def adaptive(abs_th=None, rel_th=None):
        picks = []
        for c in cases:
            full = float(c.get(f"agree@{FULL}", 0.0))
            th = abs_th if abs_th is not None else rel_th * full
            d = next((k for k in DEPTHS if float(c.get(f"agree@{k}", 0.0)) >= th), FULL)
            picks.append(d)
        mean_layers = sum(picks) / n
        loss = sum(float(c.get(f"agree@{FULL}", 0.0)) - float(c.get(f"agree@{d}", 0.0))
                   for c, d in zip(cases, picks)) / n
        return {"mean_layers": round(mean_layers, 2),
                "saving_vs_hot": round((FULL - mean_layers) / FULL, 4),
                "mean_loss_vs_hot": round(loss, 4),
                "depth_hist": {str(k): picks.count(k) for k in DEPTHS}}

    variants = {"per_case_abs_0.90": adaptive(abs_th=WARM_TH),
                "per_case_rel_0.90": adaptive(rel_th=0.90)}

    # 5) 判据
    ok = warm["saving_vs_hot"] >= MIN_SAVING and warm["mean_loss_vs_hot"] <= MAX_LOSS
    verdict = "PASS" if ok else "FAIL"
    detail = (f"温档(depth={warm['depth']}) 省 {warm['saving_vs_hot']:.1%} 层数、"
              f"agree 损失 {warm['mean_loss_vs_hot']:.4f}；"
              f"门槛=省≥{MIN_SAVING:.0%} 且损失≤{MAX_LOSS} → {verdict}。"
              + ("" if ok else
                 f"冷档(depth={cold['depth']}) 省 {cold['saving_vs_hot']:.1%}、"
                 f"损失 {cold['mean_loss_vs_hot']:.4f}；"
                 f"平均曲线在 18→21→24 才爬过 0.9（d18={curve[18]}, d21={curve[21]}），"
                 "粗粒度深度下温档只能落在全深度，早退空间不足。"))
    print(f"[h3t] 判据 {verdict}: {detail}", flush=True)

    out = {
        "name": "h3-thermal-threshold",
        "verdict": verdict,
        "detail": detail,
        "evidence": {
            "n_cases": n,
            "agree_curve_mean": curve,
            "thresholds": {"warm_min_agree": WARM_TH, "cold_min_agree": COLD_TH},
            "tier_depths": depths,
            "replay": tiers,
            "pareto": pareto,
            "adaptive_variants_not_for_verdict": variants,
        },
        "replay_per_case": [
            {"id": c["id"],
             **{f"{t}_layers": depths[t] for t in ("hot", "warm", "cold")},
             **{f"{t}_agree": float(c.get(f"agree@{depths[t]}", 0.0))
                for t in ("hot", "warm", "cold")},
             **{f"{t}_loss": round(float(c.get(f"agree@{FULL}", 0.0))
                                   - float(c.get(f"agree@{depths[t]}", 0.0)), 4)
                for t in ("hot", "warm", "cold")}}
            for c in cases],
        "notes": [
            "阈值 0.90/0.80 由任务给定，映射到哪个深度从 15 场景平均 agree 曲线选出，未拍脑袋。",
            "agree 损失 = 同场景 agree@24 − agree@所选深度，按 15 场景取平均。",
            "adaptive_variants 是逐场景阈值/相对阈值的补充口径，不参与判据（判据只看统一温档）。",
            "数据源 b1-early-exit.json 为 logit-lens 上界代理，非真 exit-head 实测。",
        ],
        "source": B1.name,
        "generated_at": time.strftime("%Y-%m-%dT%H:%M:%S"),
    }
    OUT.write_text(json.dumps(out, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] {OUT}", flush=True)


if __name__ == "__main__":
    main()
