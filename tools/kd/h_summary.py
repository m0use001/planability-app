# -*- coding: utf-8 -*-
"""杂交线 18 项本机验证结果汇总器（2026-12-16 任务链）。

扫描 tmp/planixlab/eval_results/ 下本链产出的 h*.json / e2p-*.json，
按「项 → 脚本 → 结果文件 → verdict」映射，打印一张表 + 机读 summary，
供回填 ◆/planability-hybrid-model-progress.md §6 与 runbook §6。

用法: tmp/kdenv/Scripts/python.exe -u tools/kd/h_summary.py
"""
import io
import json
import sys
from pathlib import Path

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
ROOT = Path("D:/◆/Planability")
RES = ROOT / "tmp" / "planixlab" / "eval_results"

# 18 项：编号 → (标题, 期望结果文件)
ITEMS = [
    ("H17⑤", "E2 两两补扫", "e2p"),                      # 多文件，特殊处理
    ("H6①",  "full/sliding/hybrid 三档 needle", "h6-mask-needle"),
    ("H6②",  "内容 top-k 索引 needle", "h6-topk-needle"),
    ("H4①",  "固定步长池化 hidden → needle", "h4-pool-needle"),
    ("H3②",  "tuned-lens / 线性探针", "h3-tuned-lens"),
    ("H8②",  "场景分类器 + 熵组合门", "h8-combo-gate"),
    ("H11③", "同题 Q8 vs Q4", "h11-q8-q4"),
    ("H14①", "E5a 两段式 λ", "h14-two-stage"),
    ("H5①",  "PC mock fast weights", "h5-fastweights-mock"),
    ("H18①", "循环起点偏好对", "h18-loop-prefs"),
    ("H18②", "competence calibration", "h18-calibration"),
    ("H3⑤",  "逐 token 早退伪标签", "h3-token-labels"),
    ("H3④",  "热预算阈值设计", "h3-thermal-threshold"),
    ("H3③",  "CALM 式 exit head", "h3-exit-head"),
    ("H13①", "E4a′ MLP gate", "h13-mlp-gate"),
    ("H15②", "E6a 真训练门", "h15-train-gate"),
    ("H15③", "E6b 350m 生长轨迹", "h15-grow-350m"),
    ("H16②", "E7b 超网络系数头", "h16-hyper-head"),
]


def load(stem):
    p = RES / f"{stem}.json"
    if not p.exists():
        return None
    try:
        return json.loads(p.read_text(encoding="utf-8"))
    except Exception as e:  # 损坏文件要看得见
        return {"_err": str(e)}


def main():
    rows = []
    for num, title, stem in ITEMS:
        if stem == "e2p":
            files = sorted(RES.glob("e2p-*.json"))
            if not files:
                rows.append((num, title, "—", "未跑", "0/14 组"))
                continue
            best, bestn = -1, ""
            tot = 0
            for f in files:
                d = json.loads(f.read_text(encoding="utf-8"))
                s = sum(1 for c in d.get("cases", []) if c.get("pass_k"))
                tot += s
                if s > best:
                    best, bestn = s, d.get("name", f.stem)
            rows.append((num, title, f"{len(files)} 个文件",
                         f"最优 {best}/15（{bestn}）", f"均值 {tot/len(files):.2f}"))
            continue
        d = load(stem)
        if d is None:
            rows.append((num, title, f"{stem}.json", "未跑", ""))
        elif "_err" in d:
            rows.append((num, title, f"{stem}.json", "读取失败", d["_err"][:40]))
        else:
            v = d.get("verdict", "?")
            smoke = d.get("evidence", {}).get("smoke")
            note = "（仅冒烟）" if smoke else ""
            rows.append((num, title, f"{stem}.json", v + note, ""))

    w = max(len(r[0]) for r in rows)
    print("=" * 96)
    print(f"{'项':<{w}}  {'实验':<30} {'verdict':<16} 备注")
    print("-" * 96)
    for num, title, _f, verdict, note in rows:
        print(f"{num:<{w}}  {title:<30} {verdict:<16} {note}")
    print("=" * 96)

    done = sum(1 for r in rows if r[3] not in ("未跑", "读取失败"))
    print(f"\n进度：{done}/{len(rows)} 项已有结果")

    out = {"items": [
        {"num": n, "title": t, "file": f, "verdict": v, "note": note}
        for n, t, f, v, note in rows
    ], "done": done, "total": len(rows)}
    p = RES / "h-chain-summary.json"
    p.write_text(json.dumps(out, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] {p}")


if __name__ == "__main__":
    main()
