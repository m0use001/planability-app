"""Planix 产线实时仪表盘（12-12）。

只绑 127.0.0.1；前端每 15s 拉 /api/status 自刷新，不依赖 agent。
数据源：tools/kd 各 jsonl 行数与 verdict、psutil 内存、三台 llama 服务探活，
服务端滚动样本算真实产速与 ETA。

运行: python pipeline_status.py   （后台，端口 8099）
"""
import json
import time
import urllib.request
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

KD = Path(__file__).resolve().parent
LAB = KD.parent.parent / "tmp" / "planixlab" / "eval_results"
PORT = 8099
TARGET = 3100
history = []   # [(ts, done_total)]

# 探活白名单（同 gen_api 显式放行纪律）：只允许本机这三个 llama 服务
PROBE_ALLOW = {("127.0.0.1", 8080), ("127.0.0.1", 8081), ("127.0.0.1", 8091)}


def probe(host, port, path="/health"):
    if (host, port) not in PROBE_ALLOW:
        return False
    try:
        with urllib.request.urlopen(f"http://{host}:{port}{path}", timeout=3) as r:
            return r.status == 200
    except Exception:
        return False


def nlines(p):
    try:
        with open(p, "r", encoding="utf-8") as f:
            return sum(1 for l in f if l.strip())
    except OSError:
        return 0


def done_ids():
    ids = set()
    for p in ("teacher.jsonl", "teacher-a.jsonl", "teacher-b.jsonl",
              "teacher-c.jsonl", "teacher-ref.jsonl", "teacher_failed.jsonl"):
        f = KD / p
        if not f.exists():
            continue
        with f.open("r", encoding="utf-8") as fh:
            for l in fh:
                try:
                    ids.add(json.loads(l)["id"])
                except ValueError:
                    continue
    return ids


def remaining():
    ids = done_ids()
    c = Counter()
    total = 0
    f = KD / "seeds.jsonl"
    if f.exists():
        with f.open("r", encoding="utf-8") as fh:
            for l in fh:
                try:
                    r = json.loads(l)
                except ValueError:
                    continue
                total += 1
                if r["id"] not in ids:
                    c[r["id"].split("-")[0]] += 1
    return total, total - sum(c.values()), dict(c)


def judge_stats():
    v = Counter()
    f = KD / "judge.jsonl"
    if f.exists():
        with f.open("r", encoding="utf-8") as fh:
            for l in fh:
                try:
                    v[json.loads(l).get("verdict", "?")] += 1
                except ValueError:
                    continue
    judged = v["strong"] + v["weak"]
    return {"judged": judged, "strong": v["strong"], "weak": v["weak"],
            "strong_rate": round(v["strong"] / max(1, judged), 4)}


def mem_status():
    out = {"free_gb": None, "servers": []}
    try:
        import psutil
        out["free_gb"] = round(psutil.virtual_memory().available / 2**30, 1)
        for p in psutil.process_iter(["name", "pid", "memory_info"]):
            if p.info["name"] in ("llama-server.exe", "llama-server"):
                out["servers"].append({
                    "pid": p.info["pid"],
                    "priv_gb": round(p.info["memory_info"].private_working_set
                                     / 2**30, 2)})
    except Exception:
        pass
    return out


def rate_eta():
    now = time.time()
    _total, done, _blocks = remaining()
    history.append((now, done))
    while len(history) > 240:
        history.pop(0)
    rate = None
    if len(history) >= 2:
        t0, d0 = history[0]
        dt = now - t0
        if dt > 60:
            rate = (done - d0) / (dt / 60.0)   # rows/min
    rem = max(0, TARGET - done)
    eta_h = round(rem / (rate * 60), 1) if rate and rate > 0.05 else None
    return done, rem, rate, eta_h


def status():
    done, rem, rate, eta_h = rate_eta()
    blocks = remaining()[2]
    ev = {}
    if LAB.exists():
        for name in ("std-lfm2.5-350m", "phone-spark", "phone-lfm3"):
            p = LAB / f"{name}.json"
            if not p.exists():
                continue
            try:
                d = json.loads(p.read_text(encoding="utf-8"))
                ie, mm, la = d.get("ifeval") or {}, d.get("mmlu") or {}, d.get("latency") or {}
                vb = ie.get("verbosity") or {}
                ev[name] = {"ifeval": ie.get("prompt_strict_acc"),
                            "mmlu": mm.get("acc"),
                            "decode": la.get("decode_tps_p50"),
                            "refusals": vb.get("refusal_rate")}
            except Exception:
                pass
    return {
        "ts": time.strftime("%H:%M:%S"),
        "target": TARGET, "done": done, "remaining": rem,
        "rem_blocks": blocks,
        "rate_per_min": round(rate, 2) if rate else None,
        "eta_hours": eta_h,
        "canon": nlines(KD / "teacher.jsonl"),
        "a": nlines(KD / "teacher-a.jsonl"),
        "b": nlines(KD / "teacher-b.jsonl"),
        "c": nlines(KD / "teacher-c.jsonl"),
        "ref": nlines(KD / "teacher-ref.jsonl"),
        "api": nlines(KD / "api.jsonl"),
        "failed": nlines(KD / "teacher_failed.jsonl"),
        "judge": judge_stats(),
        "mem": mem_status(),
        "svc": {"gpu5060": probe("127.0.0.1", 8080),
                "igpu": probe("127.0.0.1", 8081),
                "phone": probe("127.0.0.1", 8091)},
        "evals": ev,
    }


PAGE = """<!doctype html><html><head><meta charset="utf-8">
<title>Planix 产线</title><style>
:root{color-scheme:dark light;--bg:#101318;--fg:#e6e9ef;--mu:#9aa4b2;--bar:#26303e;--ok:#3fb96f;--warn:#d9a13c;--acc:#4c8dff}
@media(prefers-color-scheme:light){:root{--bg:#f7f8fa;--fg:#1c2128;--mu:#5b6672;--bar:#e3e7ec;--acc:#2f6fe4}}
*{box-sizing:border-box}body{font:14px/1.5 system-ui,sans-serif;background:var(--bg);color:var(--fg);margin:0;padding:20px;max-width:900px}
h1{font-size:16px;margin:0 0 4px}.sub{color:var(--mu);font-size:12px}
.bar{background:var(--bar);border-radius:8px;height:16px;overflow:hidden;margin:10px 0 4px}
.fill{background:var(--acc);height:100%;transition:width 1s}
.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(190px,1fr));gap:10px;margin:16px 0}
.card{background:var(--bar);border-radius:10px;padding:12px}.k{color:var(--mu);font-size:12px}.v{font-size:20px;font-weight:500;font-variant-numeric:tabular-nums}
.dot{display:inline-block;width:8px;height:8px;border-radius:50%;margin-right:6px}
table{width:100%;border-collapse:collapse;font-size:13px}td,th{padding:5px 6px;text-align:left;border-bottom:1px solid var(--bar)}
.r{text-align:right;font-variant-numeric:tabular-nums}.ok{color:var(--ok)}.warn{color:var(--warn)}
</style></head><body>
<h1>Planix 蒸馏产线</h1><div class="sub" id="ts"></div>
<div class="bar"><div class="fill" id="prog"></div></div>
<div class="sub" id="progtext"></div>
<div class="grid" id="cards"></div>
<h1 style="margin-top:20px">服务与机器</h1><div id="machines"></div>
<h1 style="margin-top:20px">评估表（同套评分器）</h1><div style="overflow-x:auto"><table id="evtab"></table></div>
<script>
async function tick(){
 let s;try{s=await (await fetch('/api/status')).json()}catch(e){document.getElementById('ts').textContent='服务断了？'+e;return}
 const pct=(s.done/s.target*100).toFixed(1);
 document.getElementById('ts').textContent=`${new Date().toLocaleTimeString()} · 每 15s 自动刷新`;
 document.getElementById('prog').style.width=pct+'%';
 document.getElementById('progtext').textContent=`种子 ${s.done}/${s.target}（${pct}%） · 剩余 ${s.remaining}（${Object.entries(s.rem_blocks).map(([k,v])=>k+' '+v).join(' · ')}） · 产速 ${s.rate_per_min??'采样中'} 条/分 · ETA ${s.eta_hours??'—'} 小时`;
 const m=s.mem;const j=s.judge;
 document.getElementById('cards').innerHTML=`
  <div class="card"><div class="k">judge</div><div class="v">${j.judged}</div><div class="k">strong ${(j.strong_rate*100).toFixed(1)}% · weak ${j.weak}</div></div>
  <div class="card"><div class="k">API 老师</div><div class="v">${s.api}</div><div class="k">毒丸 ${s.failed}</div></div>
  <div class="card"><div class="k">内存可用</div><div class="v">${m.free_gb??'?'} GB</div><div class="k">${(m.servers||[]).map(x=>'svc '+x.priv_gb+'G').join(' · ')}</div></div>
  <div class="card"><div class="k">分片文件</div><div class="v">A ${s.a} · ref ${s.ref} · b ${s.b}</div><div class="k">canon ${s.canon}</div></div>`;
 const dot=(ok,txt)=>`<div style="margin:4px 0"><span class="dot" style="background:${ok?'var(--ok)':'var(--warn)'}"></span>${txt}</div>`;
 document.getElementById('machines').innerHTML=
   dot(s.svc.gpu5060,'RTX 5060 :8080 — A 机 ins 段 · 开思考+限长尾注（workers 2）')+
   dot(s.svc.igpu,'Intel 核显 :8081 — ref 段 400 行 · 开思考+限长尾注')+
   dot(s.svc.phone,'8 Elite 手机 :8091 — 已下线（随身带走）');
 let t='<tr><th>运行</th><th class="r">IFEval</th><th class="r">MMLU</th><th class="r">decode t/s</th><th class="r">拒绝率</th></tr>';
 for(const[k,v]of Object.entries(s.evals)){
  t+=`<tr><td>${k}</td><td class="r">${v.ifeval!=null?(v.ifeval*100).toFixed(1)+'%':'—'}</td><td class="r">${v.mmlu!=null?(v.mmlu*100).toFixed(1)+'%':'—'}</td><td class="r">${v.decode??'—'}</td><td class="r">${v.refusals!=null?(v.refusals*100).toFixed(0)+'%':'—'}</td></tr>`}
 document.getElementById('evtab').innerHTML=t;
}
tick();setInterval(tick,15000);
</script></body></html>"""


class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def do_GET(self):
        if self.path.startswith("/api/status"):
            body = json.dumps(status()).encode("utf-8")
            ctype = "application/json"
        else:
            body = PAGE.encode("utf-8")
            ctype = "text/html; charset=utf-8"
        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def sampler():
    """后台线程：没人开页面也持续采样本，产速/ETA 永远新鲜。"""
    while True:
        try:
            now = time.time()
            done = remaining()[1]
            history.append((now, done))
            while len(history) > 480:
                history.pop(0)
        except Exception:
            pass
        time.sleep(30)


if __name__ == "__main__":
    import threading
    threading.Thread(target=sampler, daemon=True).start()
    while True:   # 韧性：10053 等断连异常会击穿 serve_forever（12-12 实死一次）
        try:
            ThreadingHTTPServer(("127.0.0.1", PORT), H).serve_forever()
        except Exception:
            time.sleep(2)
