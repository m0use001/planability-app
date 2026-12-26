#!/usr/bin/env bash
# 5060 ref 段 worker（12-12 内存危机后重排）：核显 :8081 因双服务各吃 12GB
# （-c4608×--parallel2 总 slot 反而比单 8192 大，核显又走系统内存）压垮 32GB
# 机器（commit 43GB/free 0.7GB）被砍。ref 改连 5060 :8080，与 ins worker 各 1 流
# 合计 2 流刚好喂满 --parallel 2（不超订）。区间 [2000,2400) 与 ins[0,1900)/
# 手机[1900,2000) 零重叠。开思考 + 限长尾注；--no-fail-mark 不标毒丸。
set -u
cd "D:/Uniability/Planability/tools/kd" || exit 1
PORT="${PORT:-8080}"
REF_FROM="${REF_FROM:-2000}"
REF_TO="${REF_TO:-2400}"
idle=0
rounds=0
while true; do
  rounds=$((rounds + 1))
  [ "$rounds" -gt 300 ] && { echo "[REF5060] 轮次超 300" >&2; break; }
  before=$(wc -l < teacher-ref.jsonl 2>/dev/null || echo 0)
  python -u gen_teacher.py --row-from "$REF_FROM" --row-to "$REF_TO" \
      --out teacher-ref.jsonl --port "$PORT" --workers 1 --no-fail-mark
  after=$(wc -l < teacher-ref.jsonl 2>/dev/null || echo 0)
  [ "$after" -eq "$before" ] && idle=$((idle + 1)) || idle=0
  echo "[REF5060] round=$rounds rows=$after idle=$idle"
  [ "$idle" -ge 4 ] && { echo "[REF5060] ref 段完成 rows=$after"; break; }
  sleep 15
done
