#!/usr/bin/env bash
# 核显分片 worker（12-12）：负责 ins 编号 [B_FROM, B_TO)，输出 teacher-b.jsonl，
# 指向端口 8081 的核显 llama-server 实例。区间完成后自停；合并交给 merge_loop。
set -u
cd "D:/Uniability/Planability/tools/kd" || exit 1
FROM="${B_FROM:-2760}"
TO="${B_TO:-3100}"
PORT="${B_PORT:-8081}"
idle=0
while true; do
  before=$(wc -l < teacher-b.jsonl 2>/dev/null || echo 0)
  python -u gen_teacher.py --row-from "$FROM" --row-to "$TO" \
      --out teacher-b.jsonl --port "$PORT" --no-think --no-fail-mark
  after=$(wc -l < teacher-b.jsonl 2>/dev/null || echo 0)
  if [ "$after" -eq "$before" ]; then
    idle=$((idle + 1))
  else
    idle=0
  fi
  echo "[B] round done rows=$after idle=$idle"
  if [ "$idle" -ge 3 ]; then
    echo "[B] 区间 [$FROM,$TO) 完成 rows=$after"
    break
  fi
  sleep 10
done
