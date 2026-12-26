#!/usr/bin/env bash
# judge 产线看门狗：judge 是 teacher 的下游（遍历 teacher.jsonl 打分），
# 单轮跑完会正常退出——本循环负责"teacher 涨了就再判"，直到两边都到 3100。
# 运行: cd tools/kd && bash keep_judge.sh   （后台）
set -u
TARGET=3100
cd "$(dirname "$0")" || exit 1

rounds=0
while true; do
  rounds=$((rounds + 1))
  # 12-12 上调：teacher 线长跑 14h+，每轮只判几条，400 轮会提前触顶
  if [ "$rounds" -gt 3000 ]; then
    echo "[judge-watchdog] 轮次超 3000，退出（人工介入）" >&2
    break
  fi
  python -u gen_api.py --mode judge
  t=$(wc -l < teacher.jsonl 2>/dev/null || echo 0)
  j=$(wc -l < judge.jsonl 2>/dev/null || echo 0)
  f=$(wc -l < judge_failed.jsonl 2>/dev/null || echo 0)
  judged=$((j + f))
  echo "[judge-watchdog] 本轮收尾: teacher=$t judged=$judged (第 $rounds 轮)" >&2
  if [ "$t" -ge "$TARGET" ] && [ "$judged" -ge "$t" ]; then
    echo "[judge-watchdog] 双双达标 $judged/$t/$TARGET，退出" >&2
    break
  fi
  sleep 120
done
