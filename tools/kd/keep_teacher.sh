#!/usr/bin/env bash
# 老师产线看门狗：llama-server 死了自动重启、gen_teacher 断了自动续跑，
# teacher.jsonl 达 3100 条自停。12-10 实踩：Vulkan 服务两次无栈死亡（生成
# 中途无崩溃栈，exit 127/10061 连锁），人肉恢复太慢。
# 运行: cd tools/kd && bash keep_teacher.sh   （后台）
set -u
REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
LLAMA_DIR="$REPO_ROOT/tmp/kd"
TARGET=3100
cd "$REPO_ROOT/tools/kd" || exit 1

# 幂等启动（12-12 根治）：历次 TaskStop→重启看门狗会累积僵尸壳（zcode 包装 bash
# 被杀但脚本 bash + gen_teacher python 成孤儿存活，本文件曾积到 8 壳、teacher-a
# 出现 5 个重复 id）。启动前先杀掉除自己($$)外的所有 keep_teacher.sh 壳与
# gen_teacher.py 子进程——让"重启"变成幂等操作，不靠人记得手动清场。
powershell -NoProfile -Command "Get-CimInstance Win32_Process | Where-Object { \$_.ProcessId -ne $PID -and ((\$_.Name -match 'bash.exe' -and \$_.CommandLine -match 'keep_teacher\.sh') -or (\$_.Name -match 'python.exe' -and \$_.CommandLine -match 'gen_teacher\.py' -and \$_.CommandLine -notmatch 'teacher-c|teacher-ref|8091|8081')) } | ForEach-Object { Stop-Process -Id \$_.ProcessId -Force -ErrorAction SilentlyContinue }" 2>/dev/null
sleep 1

# 分离式启动服务（12-10 实踩：内联启动会阻塞主循环）
start_server() {
  # 只杀本看门狗管的 8080（5060）实例——12-12 实踩：原先 Get-Process llama-server*
  # 无差别杀，重启 A 时把核显 :8081 ref worker 的服务一起带走 → 10061 连环 skip。
  # 多服务并存纪律：每个 worker 只管自己端口。
  powershell -NoProfile -Command "Get-CimInstance Win32_Process -Filter \"Name like 'llama-server%'\" | Where-Object { \$_.CommandLine -match '--port 8080' } | ForEach-Object { Stop-Process -Id \$_.ProcessId -Force -ErrorAction SilentlyContinue }" 2>/dev/null
  sleep 2
  cd "$LLAMA_DIR" || return 1
  # 12-12 实锤：缺 -ngl = 纯 CPU 跑（日志 0 处 vulkan，实测 7-8.5 tok/s，
  # 一夜只 +112 条）；加 -ngl 99 全量 offload 到 RTX 5060（Vulkan）
  # 12-12 内存根因实验：默认 n_slots=4×8192ctx 的服务启动 13 分钟即 12.8GB 私有内存
  # （到位后不涨 = 槽位/KV 分配设计，非缓慢泄漏）；--parallel 2 砍半槽位——本线只有
  # 两个 client，4 槽本来就是浪费。真泄漏嫌疑在别处，见守卫。
  # 12-12 限长落地再降一档 8192→4608：思考行中位 1300 token、重试帽 4096+
  # prompt(最长 81 字) 装得下；主机 KV 随 -c 线性，5060+核显共服务时 free 曾
  # 压到 1.5GB——4608 把 5060 基线 ~13GB 拉回 ~8GB。
  nohup ./llama/llama-server.exe --model teacher-q4km.gguf -ngl 99 -c 4608 --parallel 2 --port 8080 > llama-server.log 2>&1 &
  cd "$REPO_ROOT/tools/kd" || return 1
  for i in $(seq 1 30); do
    sleep 3
    [ "$(curl -s --max-time 3 http://127.0.0.1:8080/v1/models -o /dev/null -w '%{http_code}')" = "200" ] && return 0
  done
  echo "[watchdog] 服务 90s 未就绪" >&2
  return 1
}

rounds=0
while true; do
  # 内存守卫 v3（12-12）：4608 档基线 ~8GB，阈值仍 17GB 抓真异常；只盯 8080
  # 自己的进程（CommandLine 匹配 --port 8080），不误伤核显 :8081。
  big=$(powershell -NoProfile -Command '(Get-CimInstance Win32_Process -Filter "Name like ''llama-server%''" | Where-Object { $_.CommandLine -match "--port 8080" } | ForEach-Object { (Get-Process -Id $_.ProcessId).PrivateMemorySize64 } | Where-Object { $_ -gt 17GB } | Measure-Object).Count' 2>/dev/null | tr -d '\r\n')
  if [ "$big" = "1" ] || [ "$big" = "2" ]; then
    echo "[watchdog] 8080 服务私有内存>17GB，主动重启（第 $rounds 轮）" >&2
    powershell -NoProfile -Command "Get-CimInstance Win32_Process -Filter \"Name like 'llama-server%'\" | Where-Object { \$_.CommandLine -match '--port 8080' } | ForEach-Object { Stop-Process -Id \$_.ProcessId -Force -ErrorAction SilentlyContinue }" 2>/dev/null
    sleep 3
  fi
  n=$(wc -l < teacher.jsonl 2>/dev/null || echo 0)
  if [ "$n" -ge "$TARGET" ]; then
    echo "[watchdog] 达标 $n/$TARGET，退出" >&2
    break
  fi
  rounds=$((rounds + 1))
  if [ "$rounds" -gt 60 ]; then
    echo "[watchdog] 轮次超 60，退出（人工介入）" >&2
    break
  fi
  # 探活
  code=$(curl -s --max-time 5 http://127.0.0.1:8080/v1/models -o /dev/null -w '%{http_code}' || echo 000)
  if [ "$code" != "200" ]; then
    echo "[watchdog] 服务 $code，重启（第 $rounds 轮）" >&2
    start_server || { echo "[watchdog] 重启失败" >&2; sleep 30; continue; }
  fi
  echo "[watchdog] 续跑 gen_teacher（$n/$TARGET，第 $rounds 轮）" >&2
  # 12-12 双机分片：TEACHER_ARGS 透传（如 "--to-id 2760 --out teacher-a.jsonl"）
  python -u gen_teacher.py ${TEACHER_ARGS:-}
  sleep 5
done
