#!/usr/bin/env bash
# 核显 ref 段 worker（12-12）：接走 ref [2000,2400)，开思考 + 限长尾注，
# 指向 :8081 的核显 llama-server 实例，与 A 机(5060/纯 ins)并行。
# 内存纪律：核显"显存"=系统内存，服务起 -c 4608 --parallel 2 控基线。
set -u
cd "D:/Uniability/Planability/tools/kd" || exit 1
REPO_ROOT="D:/Uniability/Planability"
LLAMA_DIR="$REPO_ROOT/tmp/kd"
PORT=8081
REF_FROM="${REF_FROM:-2000}"
REF_TO="${REF_TO:-2400}"

start_igpu_server() {
  local code
  code=$(curl -s --max-time 3 "http://127.0.0.1:${PORT}/v1/models" -o /dev/null -w '%{http_code}')
  [ "$code" = "200" ] && return 0
  cd "$LLAMA_DIR" || return 1
  # 核显：--device Vulkan0 选 Intel Arc；-ngl 99 全量 offload（核显即"本地显存"）
  # -c 4608（ref 种子短，思考首预算 2048+重试 4096 需 ≥ 4608）+ --parallel 2
  nohup ./llama/llama-server.exe --model teacher-q4km.gguf \
      --device Vulkan0 -ngl 99 -c 4608 --parallel 2 --port ${PORT} \
      > llama-server-igpu.log 2>&1 &
  cd "$REPO_ROOT/tools/kd" || return 1
  for i in $(seq 1 40); do
    sleep 3
    [ "$(curl -s --max-time 3 http://127.0.0.1:${PORT}/v1/models -o /dev/null -w '%{http_code}')" = "200" ] && return 0
  done
  echo "[ref-watchdog] 核显服务 120s 未就绪" >&2
  return 1
}

rounds=0
idle=0
while true; do
  rounds=$((rounds + 1))
  [ "$rounds" -gt 300 ] && { echo "[ref-watchdog] 轮次超 300" >&2; break; }
  start_igpu_server || { echo "[ref-watchdog] 起服失败，30s 后重试" >&2; sleep 30; continue; }
  before=$(wc -l < teacher-ref.jsonl 2>/dev/null || echo 0)
  # 开思考（不加 --no-think）+ 限长尾注默认生效；--no-fail-mark 慢机不标毒丸
  python -u gen_teacher.py --row-from "$REF_FROM" --row-to "$REF_TO" \
      --out teacher-ref.jsonl --port "$PORT" --workers 2 --no-fail-mark
  after=$(wc -l < teacher-ref.jsonl 2>/dev/null || echo 0)
  [ "$after" -eq "$before" ] && idle=$((idle + 1)) || idle=0
  echo "[REF] round=$rounds rows=$after idle=$idle"
  [ "$idle" -ge 3 ] && { echo "[REF] ref 段完成 rows=$after"; break; }
  sleep 10
done
