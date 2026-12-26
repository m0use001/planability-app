# -*- coding: utf-8 -*-
"""Planix-Lab 控制面板刷新器（2026-12-18）。

**解决「快照刷新不了」**：面板 HTML 是静态文件，浏览器 file:// 里没有后端 →
按钮点不动。这里做成「生成器」：读所有真实状态文件（训练日志 / train_state /
layer_scan / eval_results / phone-latency），重写整份 HTML。

用法:
  python refresh_panel.py                 # 写回可视化目录（默认）
  python refresh_panel.py --out X.html
  python refresh_panel.py --print-only     # 只打印摘要不写
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
import time
from pathlib import Path

LAB = Path(__file__).resolve().parent
ROOT = LAB.parent.parent.parent
PLAB = ROOT / "tmp" / "planixlab"
RES = PLAB / "eval_results"
VIS = Path(r"C:\Users\test\.zcode\v2\visualizations\d85d3d505c902c35cf8493f122be231ce1fa7efd2850abba918e17bc01823657")
DEFAULT_OUT = VIS / "planix-pipeline-progress.html"


def _load(p):
    try:
        return json.loads(Path(p).read_text(encoding="utf-8"))
    except Exception:  # noqa: BLE001
        return None


def parse_train(log_name=None):
    # 12-18：自动取最新一份 batch*_train_*.log（实验换名后不用改脚本）
    if log_name is None:
        cands = sorted(PLAB.glob("batch*_train_*.log"), key=lambda x: x.stat().st_mtime)
        p = cands[-1] if cands else None
    else:
        p = PLAB / log_name
    if p is None or not p.exists():
        return None
    txt = p.read_text(encoding="utf-8", errors="replace")
    rows = re.findall(r"\[train\] step (\d+)/(\d+) loops=(\d+) loss=([\d.]+) \(([\d.]+)min\)", txt)
    if not rows:
        return None
    step, total, loops, loss, mins = rows[-1]
    done = "[train] done" in txt and f"step {total}/{total}" in txt
    st = _load(PLAB / "convloop" / "trained" / "train_state.json") or {}
    return {"step": int(step), "total": int(total), "loops": int(loops),
            "loss": float(loss), "mins": float(mins), "done": done,
            "steps_done": int(st.get("steps_done", 0) or 0),
            "seqlen": st.get("seqlen"), "lr": st.get("lr")}


def scan_medians(name):
    d = _load(RES / f"scan_{name}.json")
    if not d:
        return None
    cl = d.get("cross_loop") or []
    l2 = sorted(c["loop2_cos"] for c in cl if c.get("loop2_cos") is not None)
    if not l2:
        return None
    n = len(l2)
    med = (l2[n // 2] if n % 2 else (l2[n // 2 - 1] + l2[n // 2]) / 2)
    return {"median": round(med, 4), "n": n,
            "ge": sum(1 for x in l2 if x >= 0.995),
            "verdict": "PASS" if med < 0.995 else "REJECT"}


def core_row(name):
    d = _load(RES / f"{name}.json")
    if not d:
        return None
    ie = d.get("ifeval") or {}
    n = ie.get("n") or 33
    strict = (ie.get("correct") or 0) / n if n else None
    m5 = (d.get("mmlu") or {}).get("acc")
    m0 = (d.get("mmlu_0shot") or {}).get("acc")
    ppl = (d.get("ppl") or {}).get("ppl")
    lat = d.get("latency") or {}
    return {"name": name, "strict": strict, "m5": m5, "m0": m0, "ppl": ppl,
            "tps": lat.get("decode_tps_p50"), "kv": lat.get("kv_bytes_per_token")}


def phone_summary():
    d = _load(RES / "phone-latency.json")
    if not d:
        return None
    rows = d.get("rows") or []
    scan = d.get("scan") or []
    out = {}
    for r in rows:
        if r.get("error") or r.get("ttft_s") is None:
            continue
        key = r.get("model", "?")
        out.setdefault(key, []).append(r)
    summ = {}
    for k, rs in out.items():
        dec = [x["decode_tps"] for x in rs if x.get("decode_tps")]
        tt = [x["ttft_s"] for x in rs if x.get("ttft_s")]
        summ[k] = {"decode": round(sum(dec) / len(dec), 1) if dec else None,
                   "ttft": round(min(tt), 3) if tt else None,
                   "pss": rs[0].get("pss_mb")}
    # 扫描的每 1k token prefill 斜率（取最大成功档）
    scan_rate = None
    oks = [s for s in scan if s.get("ttft_s") and not s.get("error")]
    if oks:
        last = max(oks, key=lambda s: s.get("prompt_tokens", 0))
        if last.get("prompt_tokens"):
            scan_rate = round(last["ttft_s"] / (last["prompt_tokens"] / 1024), 2)
    return {"models": summ, "scan_rate_s_per_1k": scan_rate,
            "scan_max": max([s.get("prompt_tokens", 0) for s in oks], default=0)}


def fmt(v, nd=3):
    if v is None:
        return "—"
    if isinstance(v, float):
        return f"{v:.{nd}f}"
    return str(v)


def build_html():
    now = time.strftime("%m-%d %H:%M")
    tr = parse_train()
    sc_c = scan_medians("convloop")
    sc_cu = scan_medians("convloop-untrained")
    sc_a = scan_medians("attnloop")
    sc_au = scan_medians("attnloop-untrained")
    rows = {n: core_row(n) for n in ["std-lfm2.5-350m", "std-qwen3-0.6b",
                                     "convloop", "attnloop", "lfm3-lite", "granite-lite"]}
    ph = phone_summary()

    train_block = ""
    if tr:
        pct = round(tr["step"] / max(1, tr["total"]) * 100)
        if tr["done"]:
            train_block = (f'<div class="small" style="color:var(--green)">'
                           f'● 配方实验1 convloop --loop-schedule fixed 已完成 '
                           f'{tr["total"]}/{tr["total"]}（loss {tr["loss"]:.3f}）→ '
                           f'下一步：layer_scan 判第二轮是否做功</div>')
        else:
            train_block = (
                '<div style="margin-top:12px">'
                f'<div class="row between small"><span>配方实验1 · convloop '
                f'<b style="color:var(--foreground)">--loop-schedule fixed</b> · step '
                f'<b class="num" style="color:var(--foreground)">{tr["step"]}</b> / {tr["total"]}（{pct}%）</span>'
                f'<span>loss {tr["loss"]:.3f} · {tr["mins"]:.1f}min 已跑</span></div>'
                f'<div class="progress"><div style="width:{pct}%"></div></div></div>')

    def vrow(label, r, bold=False, note=""):
        if not r:
            return (f'<tr><td>{label}</td><td class="r">—</td><td class="r">—</td>'
                    f'<td class="r">—</td><td class="r">—</td><td class="r">—</td>'
                    f'<td class="r">—</td></tr>')
        b = "<b>" if bold else ""
        e = "</b>" if bold else ""
        return (f'<tr><td>{label}{note}</td>'
                f'<td class="r num">{b}{fmt(r["strict"])}{e}</td>'
                f'<td class="r num">{b}{fmt(r["m5"])}{e}</td>'
                f'<td class="r num">{b}{fmt(r["m0"])}{e}</td>'
                f'<td class="r num">{b}{fmt(r["ppl"], 1)}{e}</td>'
                f'<td class="r num">{b}{fmt(r["tps"], 1)}{e}</td>'
                f'<td class="r num">{b}{fmt(r["kv"], 0)}{e}</td></tr>')

    gate_card = "缺少 scan 结果"
    if sc_c:
        gate_card = f'{sc_c["verdict"]}（convloop 第二轮 cos {sc_c["median"]}）'
        if sc_cu:
            gate_card += f' · 训前 {sc_cu["median"]}'
    if sc_a:
        gate_card += f' · attnloop {sc_a["verdict"]} {sc_a["median"]}'

    # 实验汇总（scan_summary.py 产物）
    srows = []
    sp = RES / "scan-summary.json"
    if sp.exists():
        try:
            srows = (json.loads(sp.read_text(encoding="utf-8")) or {}).get("rows") or []
        except Exception:  # noqa: BLE001
            srows = []
    s_html = "".join(
        f'<tr><td>{r.get("variant")}</td>'
        f'<td class="r num">{r.get("trained_steps", "-")}</td>'
        f'<td class="r num">{r.get("trained_median", "-")}</td>'
        f'<td class="r num">{r.get("baseline_median", "-")}</td>'
        f'<td class="r num">{r.get("delta_vs_base", "-")}</td>'
        f'<td>{r.get("verdict", "-")}</td></tr>'
        for r in srows)

    ph_q = (ph or {}).get("models", {}).get("unsloth/Qwen3-0.6B-GGUF", {})
    ph_l = (ph or {}).get("models", {}).get("LiquidAI/LFM3-1.7B-GGUF", {})
    rate = (ph or {}).get("scan_rate_s_per_1k")

    core_rows = "".join([
        vrow("<b>std-lfm2.5-350m</b>（锚点）", rows.get("std-lfm2.5-350m"), True),
        vrow("std-qwen3-0.6b（锚点）", rows.get("std-qwen3-0.6b"), False,
             "<span class=\"small\"> *5shot 格式问题</span>"),
        vrow("convloop · dropout 2000 步（未过门）", rows.get("convloop")),
        vrow("attnloop · 250 步（未过门）", rows.get("attnloop")),
        vrow("lfm3-lite / granite-lite（未训练抽层）", rows.get("lfm3-lite")),
    ])

    def ph_row(name, label):
        s = (ph or {}).get("models", {}).get(name)
        if not s:
            return ""
        return (f'<tr><td>{label}</td><td class="r num"><b>{fmt(s.get("decode"), 1)} tok/s</b></td>'
                f'<td class="r num">{fmt(s.get("ttft"), 2)}s</td>'
                f'<td class="r">{fmt(s.get("pss"), 0)} MB</td></tr>')

    return f"""<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Planix-Lab 0.5B 实验线 · 控制面板</title>
<style>
  :root{{--foreground:#111827;--muted:#6b7280;--bg:#fff;--green:#16a34a;--yellow:#d97706;
         --red:#dc2626;--border:#e5e7eb;--card:#f9fafb}}
  *{{box-sizing:border-box}}
  body{{margin:0;padding:20px 16px 40px;background:var(--bg);color:var(--foreground);
       font:14px/1.55 -apple-system,BlinkMacSystemFont,"Segoe UI","Microsoft YaHei",sans-serif}}
  #wrap{{max-width:980px;margin:0 auto}} h3{{margin:0;font-size:20px}}
  hr{{border:none;border-top:1px solid var(--border);margin:18px 0}}
  .row{{display:flex;gap:12px;align-items:center;flex-wrap:wrap}}
  .between{{justify-content:space-between;align-items:baseline;width:100%}}
  .small{{font-size:12px;color:var(--muted)}} .num{{font-variant-numeric:tabular-nums}}
  .progress{{height:14px;background:#e5e7eb;border-radius:999px;overflow:hidden;margin-top:6px}}
  .progress>div{{height:100%;background:var(--green);border-radius:999px}}
  .grid{{display:grid;grid-template-columns:repeat(3,1fr);gap:12px;margin-top:14px}}
  @media(max-width:760px){{.grid{{grid-template-columns:1fr}}}}
  .card{{background:var(--card);border:1px solid var(--border);border-radius:12px;padding:12px 14px}}
  .stat .big{{font-size:26px;font-weight:600;margin:2px 0}}
  table{{width:100%;border-collapse:collapse;font-size:13px;margin:6px 0}}
  th,td{{padding:7px 8px;border-bottom:1px solid var(--border);text-align:left;vertical-align:top}}
  th{{font-weight:600;color:#374151;background:#f3f4f6}}
  td.r,th.r{{text-align:right;white-space:nowrap}}
  .badge{{display:inline-block;padding:3px 10px;border-radius:999px;font-size:12px;margin:2px;
         background:#dcfce7;color:#14532d;border:1px solid #bbf7d0}}
  .green{{color:var(--green)}} .yellow{{color:var(--yellow)}} .red{{color:var(--red)}}
  .btn{{padding:8px 16px;border-radius:8px;border:none;background:#2563eb;color:#fff;font-size:14px;cursor:pointer}}
  .btn:hover{{background:#1d4ed8}} h4{{margin:0 0 8px;font-size:14px;font-weight:600}}
</style>
</head>
<body>
<div id="wrap">
  <div class="row between">
    <h3>Planix-Lab 0.5B 实验线 · 控制面板</h3>
    <span class="small">快照 {now} · 自动生成（refresh_panel.py）</span>
  </div>
  {train_block}
  <div class="grid">
    <div class="card stat">
      <div class="small">门：layer_scan（第二轮 cos &lt; 0.995）</div>
      <div class="big num">{html.escape(str(gate_card))}</div>
      <div class="small">训后第二轮是否做功 = 深度复用是否学到</div>
    </div>
    <div class="card stat">
      <div class="small">结论（12-17）</div>
      <div class="big" style="font-size:15px;line-height:1.4">loop dropout 是配方结构性问题</div>
      <div class="small">两底座同向（0.9144→0.9953 / 0.9965→0.9985）</div>
    </div>
    <div class="card stat">
      <div class="small">0.5B 真机（Qwen3-0.6B · 8 Elite NPU）</div>
      <div class="big num">{fmt(ph_q.get('decode'), 1)} tok/s</div>
      <div class="small">TTFT {fmt(ph_q.get('ttft'), 2)}s · prefill {fmt(rate, 2)}s/k · PSS {fmt(ph_q.get('pss'), 0)}MB</div>
    </div>
  </div>

  <hr>
  <h4>同卷 core 基线（eval_bench v2.2 · 实时读自 eval_results/）</h4>
  <table>
    <thead><tr><th>模型</th><th class="r">IFEval</th><th class="r">MMLU-5</th><th class="r">MMLU-0</th>
      <th class="r">PPL</th><th class="r">decode</th><th class="r">KV B/tok</th></tr></thead>
    <tbody>{core_rows}</tbody>
  </table>
  <div class="small">*未过门的变体数字只作退化档参考，不算结论（§9.3）。</div>

  <hr>
  <h4>真机口径（8 Elite NPU，phone_latency.py 实测）</h4>
  <table>
    <thead><tr><th>模型</th><th class="r">decode</th><th class="r">TTFT（短）</th><th class="r">PSS</th></tr></thead>
    <tbody>
      {ph_row('unsloth/Qwen3-0.6B-GGUF', 'Qwen3-0.6B（0.5B 底座）')}
      {ph_row('LiquidAI/LFM3-1.7B-GGUF', 'LFM3-1.7B')}
    </tbody>
  </table>
  <div class="small">prefill 斜率 {fmt(rate, 2)}s/1k token（最大测试档 {fmt((ph or {}).get('scan_max'), 0)} tok）；真机 nCtx 上限 8192 → 0.5B 实用上下文 8K。</div>

  <hr>
  <h4>实验汇总（layer_scan · 训后 vs 训前基线）</h4>
  <table>
    <thead><tr><th>变体</th><th class="r">已训步数</th><th class="r">训后中位数</th>
      <th class="r">训前基线</th><th class="r">Δ</th><th>判定</th></tr></thead>
    <tbody>{s_html}</tbody>
  </table>
  <div class="small">判据：训后中位数 < 0.995 且 ≤ 训前基线 + 0.001；「训前扫描」= 权重已更新需重扫。</div>

  <hr>
  <h4>全流程门（防「靠记得」）</h4>
  <div class="row">
    <span class="badge">未训练门 4 入口</span>
    <span class="badge">smoke 硬判 loop=1==底座</span>
    <span class="badge">抽层断言 full_attention 非空</span>
    <span class="badge">layer_scan 判据达标才放行</span>
    <span class="badge">trained/ 接回评测链路</span>
    <span class="badge">report trained 列</span>
    <span class="badge">needle/agg 分文件落盘</span>
  </div>
  <div class="small" style="margin-top:6px">残余（无门，靠人/判断）：预算自动比对 · GPU 单重锁 · --force 覆盖备份 · 磁盘余量 · 训练前 smoke · ≥3 seeds/同卷 A/B</div>

  <div class="row" style="margin-top:16px">
    <button class="btn" id="refresh">重载页面</button>
    <span class="small">数据由 <code>tools/kd/planix_lab/refresh_panel.py</code> 生成——要更新请先跑它（或让 ZCode 刷新）再重载</span>
  </div>
</div>
<script>
document.getElementById('refresh').addEventListener('click', () => location.reload());
</script>
</body>
</html>
"""


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=str(DEFAULT_OUT))
    ap.add_argument("--print-only", action="store_true")
    args = ap.parse_args()
    h = build_html()
    if args.print_only:
        print(h[:2000])
        return
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(h, encoding="utf-8")
    print(f"[refresh] 面板已刷新 -> {out} ({len(h)} bytes)")


if __name__ == "__main__":
    main()
