# -*- coding: utf-8 -*-
"""1f H8 双系统摸查：15 场景 thinking on/off 两臂，测 pass^5 + 首答 token 熵。
零训练。目的：①thinking 开/关对端侧贪心 pass^5 的影响 ②token 熵对答对/答错
是否有判别力（H8 熵路由的信号前提）。
判据：高熵样本正确率显著低于低熵 → 熵可作路由信号。
用法: tmp/kdenv/Scripts/python.exe -u tools/kd/b1_thinking_entropy.py
前提: 8095 在线；脚本自行钉 v1-only。
"""
import io
import json
import math
import sys
import time
import urllib.request
from pathlib import Path
from urllib.parse import urlparse

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
KD = Path(__file__).resolve().parent
sys.path.insert(0, str(KD / "planix_lab"))
sys.path.insert(0, str(KD.parent / "model-eval"))
from grader import grade  # noqa: E402

BASE = "http://127.0.0.1:8095"
CASES = json.loads((KD / "cases-planability.json").read_text(encoding="utf-8"))["cases"]
OUT = KD.parent / "planixlab" / "eval_results"
LOOPBACK = {"127.0.0.1", "localhost", "::1"}


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


_opener = urllib.request.build_opener(_NoRedirect)


def _checked(url):
    u = urlparse(url)
    if u.scheme != "http" or u.hostname not in LOOPBACK:
        raise SystemExit(f"拒绝目标 {url}：本机评测只打回环 http")
    return url


def set_scale(scales):
    body = json.dumps([{"id": i, "scale": s} for i, s in enumerate(scales)]).encode()
    req = urllib.request.Request(_checked(BASE + "/lora-adapters"), data=body,
                                 headers={"Content-Type": "application/json"}, method="POST")
    _opener.open(req, timeout=15).read()


def gen(prompt, thinking, max_tokens=512):
    payload = {"model": "m", "messages": [{"role": "user", "content": prompt}],
               "max_tokens": max_tokens, "temperature": 0.01, "stream": False,
               "logprobs": True, "top_logprobs": 5,
               "chat_template_kwargs": {"enable_thinking": bool(thinking)}}
    req = urllib.request.Request(_checked(BASE + "/v1/chat/completions"),
                                 data=json.dumps(payload).encode("utf-8"),
                                 headers={"Content-Type": "application/json"})
    d = json.loads(_opener.open(req, timeout=180).read().decode("utf-8"))
    ch = d["choices"][0]
    text = ch["message"]["content"]
    lp = (ch.get("logprobs") or {}).get("content") or []
    ent = []
    for tok in lp:
        top = tok.get("top_logprobs") or []
        if not top:
            continue
        ps = [math.exp(t["logprob"]) for t in top]
        s = sum(ps) or 1.0
        ps = [x / s for x in ps]  # 归一到 top5 截断分布
        ent.append(-sum(p * math.log(p + 1e-12) for p in ps))
    return text, (sum(ent) / len(ent) if ent else None)


def main():
    set_scale([1.0, 0.0, 0.0, 0.0])
    time.sleep(1)
    res = {"name": "b1-thinking-entropy", "cases": []}
    all_pts = []
    for case in CASES:
        row = {"id": case["id"], "category": case["category"]}
        for arm, thinking in (("nothink", False), ("think", True)):
            oks, ents = [], []
            for _ in range(3):
                try:
                    text, e = gen(case["prompt"], thinking)
                except Exception as ex:
                    text, e = f"__ERR__ {ex}", None
                ok, _ = grade(text, case.get("checks", []))
                oks.append(ok)
                if e is not None:
                    ents.append(e)
                all_pts.append({"case": case["id"], "arm": arm, "ok": ok, "ent": e})
            row[arm] = {"pass": all(oks), "rate": round(sum(oks) / len(oks), 2),
                        "mean_ent": round(sum(ents) / len(ents), 4) if ents else None}
        res["cases"].append(row)
        print(f"[b1-te] {case['id']:<18} nothink pass={row['nothink']['pass']} "
              f"ent={row['nothink']['mean_ent']}  |  think pass={row['think']['pass']} "
              f"ent={row['think']['mean_ent']}", flush=True)
    # 熵-正确 判别力：nothink 臂按熵分高低两组看正确率
    nt = [p for p in all_pts if p["arm"] == "nothink" and p["ent"] is not None]
    nt.sort(key=lambda x: x["ent"])
    half = len(nt) // 2
    lo = nt[:half]
    hi = nt[half:]
    res["entropy_signal"] = {
        "n": len(nt),
        "low_ent_acc": round(sum(p["ok"] for p in lo) / len(lo), 3) if lo else None,
        "high_ent_acc": round(sum(p["ok"] for p in hi) / len(hi), 3) if hi else None,
    }
    print("\n熵判别力（低熵组 vs 高熵组 正确率）:", res["entropy_signal"])
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "b1-thinking-entropy.json").write_text(json.dumps(res, ensure_ascii=False, indent=2),
                                                  encoding="utf-8")
    print(f"[done] {OUT/'b1-thinking-entropy.json'}")


if __name__ == "__main__":
    main()
