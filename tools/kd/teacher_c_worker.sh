#!/usr/bin/env bash
# 手机分片 worker（12-12 第三台）：负责 ins/ref 的尾段，思开（与 A 同配方），
# 端口 8091（adb forward → 手机 8088）。--no-fail-mark：手机易掉线，别标毒丸。
set -u
cd "D:/Uniability/Planability/tools/kd" || exit 1
FROM="${C_FROM:-1900}"
TO="${C_TO:-2072}"
PORT="${C_PORT:-8091}"
idle=0
while true; do
  before=$(wc -l < teacher-c.jsonl 2>/dev/null || echo 0)
  # --timeout 900：手机 9.7 tok/s（发热降频更低），重试轮 4096 帽 ≈ 420s+，
  # 默认 300s 会「3 次重试全超时」白烧（12-12 实踩 ins-01918）
  python -u gen_teacher.py --row-from "$FROM" --row-to "$TO" \
      --out teacher-c.jsonl --port "$PORT" --no-fail-mark --timeout 900
  after=$(wc -l < teacher-c.jsonl 2>/dev/null || echo 0)
  if [ "$after" -eq "$before" ]; then
    idle=$((idle + 1))
  else
    idle=0
  fi
  echo "[C] round done rows=$after idle=$idle"
  if [ "$idle" -ge 3 ]; then
    echo "[C] 区间 [$FROM,$TO) 完成 rows=$after"
    break
  fi
  sleep 15
done
