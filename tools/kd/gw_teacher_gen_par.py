# -*- coding: utf-8 -*-
"""网关老师的**并发**格式层生成器（12-15 夜：API 免费就把它用满）。

与 gw_teacher_gen.py 同一套题表、同一套校验器（bolt_teacher_gen.validate），
差别只有两点：
  1) 多线程并发（默认 8 路）——单条 ~35s，串行 1000 条要 10 小时，并发后 ~1.2 小时；
  2) 落盘按「校验通过即追加」，线程安全（锁），可随时中断续跑（按 id 去重）。

用法:
  python -I tools/kd/gw_teacher_gen_par.py --tasks tmp/kd/fmt_tasks_1000.jsonl \
      --out tmp/kd/gw_fmt1000.jsonl --workers 8
"""
import argparse
import json
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

ROOT = Path(r"D:\◆\Planability")
sys.path.insert(0, str(ROOT / "tools" / "kd"))

from bolt_teacher_gen import validate  # noqa: E402
import gen_api  # noqa: E402

WRITE_LOCK = threading.Lock()


def load_tasks(path):
    p = ROOT / path if not Path(path).is_absolute() else Path(path)
    rows = []
    for line in p.read_text(encoding="utf-8").splitlines():
        if line.strip():
            rows.append(json.loads(line))
    return rows


def done_ids(out_p):
    ids = set()
    if out_p.exists():
        for line in out_p.read_text(encoding="utf-8", errors="replace").splitlines():
            if not line.strip():
                continue
            try:
                ids.add(json.loads(line).get("id"))
            except ValueError:
                pass
    return ids


def gen_one(task, model, out_p, stats):
    tid = "gfmt-" + str(task["id"]).replace("ft-", "")
    try:
        r = gen_api.call_model(model,
                               [{"role": "user", "content": task["prompt"]}],
                               max_tokens=900, temperature=0.3, timeout=240.0)
    except Exception as e:      # noqa: BLE001
        with WRITE_LOCK:
            stats["err"] += 1
        return ("err", tid, repr(e)[:80])
    txt = (r.get("content") or "").strip()
    if not txt:
        with WRITE_LOCK:
            stats["drop"] += 1
        return ("drop", tid, "empty")
    if not validate(task.get("constraint", ""), txt):
        with WRITE_LOCK:
            stats["drop"] += 1
        return ("drop", tid, "invalid")
    row = {"id": tid, "kind": "instruction", "task": "gw_fmt", "prompt": task["prompt"],
           "response": txt, "src": "gw-teacher", "layer": "gw-fmt",
           "constraint": task.get("constraint", "")}
    with WRITE_LOCK:
        with out_p.open("a", encoding="utf-8") as fh:
            fh.write(json.dumps(row, ensure_ascii=False) + "\n")
        stats["ok"] += 1
        n = stats["ok"] + stats["drop"] + stats["err"]
        if n % 20 == 0:
            el = time.time() - stats["t0"]
            print(f"[gw-par] {n}/{stats['total']} ok={stats['ok']} "
                  f"drop={stats['drop']} err={stats['err']} "
                  f"{el/60:.1f}min ({el/max(n,1):.1f}s/条)", flush=True)
    return ("ok", tid, "")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--tasks", default="tmp/kd/fmt_tasks_1000.jsonl")
    ap.add_argument("--out", default="tmp/kd/gw_fmt1000.jsonl")
    ap.add_argument("--model", default=gen_api.TEACH_MODEL)
    ap.add_argument("--workers", type=int, default=8)
    ap.add_argument("--limit", type=int, default=0)
    args = ap.parse_args()

    tasks = load_tasks(args.tasks)
    if args.limit:
        tasks = tasks[:args.limit]
    out_p = ROOT / args.out if not Path(args.out).is_absolute() else Path(args.out)
    out_p.parent.mkdir(parents=True, exist_ok=True)
    done = done_ids(out_p)
    todo = [t for t in tasks
            if "gfmt-" + str(t["id"]).replace("ft-", "") not in done]
    stats = {"ok": 0, "drop": 0, "err": 0, "total": len(todo), "t0": time.time()}
    print(f"[gw-par] tasks={len(tasks)} done={len(done)} todo={len(todo)} "
          f"workers={args.workers} model={args.model}", flush=True)
    if not todo:
        print("[gw-par] nothing to do")
        return

    with ThreadPoolExecutor(max_workers=args.workers) as ex:
        futs = [ex.submit(gen_one, t, args.model, out_p, stats) for t in todo]
        for i, f in enumerate(as_completed(futs), 1):
            try:
                f.result()
            except Exception as e:      # noqa: BLE001
                with WRITE_LOCK:
                    stats["err"] += 1
                print(f"  [future err] {e!r:.100}", flush=True)
    el = time.time() - stats["t0"]
    print(f"[gw-par] DONE ok={stats['ok']} drop={stats['drop']} err={stats['err']} "
          f"{el/60:.1f}min -> {out_p}", flush=True)


if __name__ == "__main__":
    main()
