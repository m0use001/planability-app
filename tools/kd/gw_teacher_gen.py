# -*- coding: utf-8 -*-
"""网关模型（step-5-preview）当格式层老师的生成器——与 bolt_teacher_gen 同题对照。

同一份题表（fmt_tasklist.py 产出）→ 两个老师各写一遍 → 组两个配方 → 各训一轮 → PB 评估。
校验器与 Bolt 侧共用（bolt_teacher_gen.validate），保证"过/丢"口径一致。

用法:
  python tools/kd/gw_teacher_gen.py --tasks tmp/kd/fmt_tasks_300.jsonl \
      --out tmp/kd/gw_fmt300.jsonl
"""
import argparse
import json
import os
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

# bolt_teacher_gen 在导入时已把 stdout 包成 UTF-8；这里不要再包一层
# （两次 TextIOWrapper 会把原 buffer 关掉 → "I/O operation on closed file"）
from bolt_teacher_gen import validate  # noqa: E402

ROOT = Path(r"D:\◆\Planability")
sys.path.insert(0, str(ROOT / "tools" / "kd"))
import gen_api  # noqa: E402


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--tasks", default="tmp/kd/fmt_tasks_300.jsonl")
    ap.add_argument("--out", default="tmp/kd/gw_fmt300.jsonl")
    ap.add_argument("--model", default=gen_api.TEACH_MODEL)
    ap.add_argument("--limit", type=int, default=0)
    args = ap.parse_args()

    tasks_p = ROOT / args.tasks if not Path(args.tasks).is_absolute() else Path(args.tasks)
    tasks = [json.loads(l) for l in tasks_p.read_text(encoding="utf-8").splitlines() if l.strip()]
    if args.limit:
        tasks = tasks[:args.limit]
    out_p = ROOT / args.out if not Path(args.out).is_absolute() else Path(args.out)
    done = set()
    if out_p.exists():
        for line in out_p.read_text(encoding="utf-8", errors="replace").splitlines():
            if line.strip():
                try:
                    done.add(json.loads(line).get("id"))
                except ValueError:
                    pass
    todo = [t for t in tasks if "gfmt-" + str(t["id"]).replace("ft-", "") not in done]
    print(f"[gw-gen] tasks={len(tasks)} done={len(done)} todo={len(todo)} "
          f"model={args.model}", flush=True)

    ok_n = drop_n = 0
    t0 = time.time()
    out_p.parent.mkdir(parents=True, exist_ok=True)
    for i, t in enumerate(todo, 1):
        try:
            r = gen_api.call_model(args.model,
                                   [{"role": "user", "content": t["prompt"]}],
                                   max_tokens=900, temperature=0.3, timeout=240.0)
        except Exception as e:      # noqa: BLE001
            print(f"  [err] {t['id']}: {repr(e)[:100]}", flush=True)
            drop_n += 1
            continue
        txt = (r.get("content") or "").strip()
        if not txt:
            drop_n += 1
            continue
        if not validate(t["constraint"], txt):
            print(f"  [drop invalid] {t['id']}", flush=True)
            drop_n += 1
            continue
        row = {"id": "gfmt-" + str(t["id"]).replace("ft-", ""),
               "kind": "instruction", "task": "gw_fmt", "prompt": t["prompt"],
               "response": txt, "src": "gw-teacher", "layer": "gw-fmt",
               "constraint": t["constraint"]}
        with out_p.open("a", encoding="utf-8") as fh:
            fh.write(json.dumps(row, ensure_ascii=False) + "\n")
        ok_n += 1
        if i % 20 == 0 or i == len(todo):
            el = time.time() - t0
            print(f"[gw-gen] {i}/{len(todo)} ok={ok_n} drop={drop_n} "
                  f"{el / 60:.1f}min ({el / max(i, 1):.1f}s/条)", flush=True)
    print(f"[gw-gen] DONE ok={ok_n} drop={drop_n} -> {out_p}", flush=True)


if __name__ == "__main__":
    main()
