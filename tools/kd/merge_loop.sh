#!/usr/bin/env bash
# 合并循环（12-12 双机分片）：每 2 分钟把 teacher-a/b.jsonl 增量并入 canonical。
set -u
cd "D:/Uniability/Planability/tools/kd" || exit 1
while true; do
  python -u merge_teacher.py
  sleep 120
done
