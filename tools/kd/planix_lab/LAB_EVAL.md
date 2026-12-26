# Planix-Lab 统一测评框架（2026-12-17，12-17 晚补齐四件）

一条命令链跑完：**能力/语言/效率 → 有效容量三列 → 长上下文（单针 + 聚合 13） → 三族任务 → 排行榜**。

## 组件

| 文件 | 作用 | 产物 |
|---|---|---|
| `eval_bench.py` v2.2 | 核心评测器：IFEval-33 strict/loose、MMLU-5shot/0shot、PPL/BPB（分源留出）、latency（TTFT / decode tok/s / KV B/tok）、协议指纹、原始输出落盘。`load_variant` 已委托 `variant_loader` | `eval_results/<name>.json` + `<name>.responses.jsonl` |
| `capacity_probe.py` | 有效容量三列：权重有效秩（stable rank + entropy rank）、激活有效维（协方差 PR / entropy dim）、DDL（参数×16bit + 落盘字节）；附 KV 公式口径 + 仅 attention 层口径 | `eval_results/capacity-<name>.json` |
| `needle_variant.py` | 长上下文通用变体版：单针用例（8k/16k/32k/64k/128k + 现场合成 256k）与 **13 聚合任务**（`--suite needle/agg/both`）；口径同 eval_bench；新增 `--attn-mode full/sliding/hybrid` + `--attn-window/--attn-interval`（LC3 三档） | `eval_results/needle-<name>.json`（单针）/ `lcagg-<name>.json`（聚合，**12-17 修：原先两者同名互相覆盖**） |
| `lc_attn_modes.py`（新） | LC3 attention 三档（full / sliding / hybrid），权重零改动只改 config 层类型；含 `patch_cache_no_crop()`（滑窗层 KV 不裁剪，避免混合档层间长度不一致） | 供 needle_variant / 评测加载 |
| `lc_tasks.py` | RULER 式聚合任务骨架（13 题：单针×3 / 多键·多值·多查询×4 / 变量追踪×2 / 词频计数×2 / 短文 QA×2；确定性、可复现） | 供 needle_variant `--suite agg` |
| `family_bench.py` | 三族分层任务集（检索 5 / 状态 5 / 生成 5；规则判分、微基准） | `eval_results/families-<name>.json` |
| `variant_loader.py` | 变体统一加载分发：`loop/loop_ext/plan`（loop 壳）/ `hf` / `prune` / `reorder`（层序重排）/ 自定义 kind 注册表（`register_loader`） | — |
| `planix_loop.py` | loop 壳 + **执行计划扩展**：`plan_mode = full/range/snake/hetero/ffn_only/attn_only`、`hetero_counts` 逐层循环次数；`from_base_pretrained`/`load_loop_variant` 透传；12-17 修 `past_key_values` 别名（之前每步丢上下文） | — |
| `build_variants.py` | 变体构建：新增 `--plan-mode`、`--hetero-counts`/`--hetero-conv/--hetero-attn`、`--tag`（避免覆盖） | `tmp/planixlab/<name>/` |
| `prefill_probe.py`（新） | **prefill 速度口径**：prefill-only tok/s + TTFT + 峰值显存（档 1k–32k，语料取非留出区）；接 `lab_bench` stage `prefill`，报告加 `prefill tok/s` 列 | `eval_results/prefill-<name>.json` |
| `phone_latency.py`（新） | **真机端侧口径**：经 Planability 内置 GenieX server（127.0.0.1:18181）测 TTFT/decode/PSS + 长上下文扫描；可 A/B `compute` 后端（npu/cpu/gpu/hybrid）；固定回环 URL + 禁重定向 | `eval_results/phone-latency.json` |
| `refresh_panel.py`（新） | 控制面板生成器：读真实状态（训练日志/scan/eval_results/phone-latency）重写 HTML（浏览器里按钮只重载页面） | 可视化目录 `planix-pipeline-progress.html` |
| `scan_summary.py`（新） | **实验结果汇总**：把所有 `scan_*.json` 汇成一张表（训后中位数 / 训前基线 / Δ / 判定）；含两个误判修正（未训变体不算 PASS、scan 早于训练存档 = 训前扫描需重扫） | `eval_results/scan-summary.md` |
| `scan_prune_pick.py`（新） | **CM-22 扫描引导选层**：读 layer_scan 每层 cos，剔最恒等层（attention 层最多剔 2 个）→ 喂给 `build_variants --kept-indices` | stdout（kept_indices CSV） |
| `x9_compress.py`（新） | **X9 压缩曲线**：sink/window/anchor/anchor+sink × 保留率 → 压缩率 × needle 保留 × 外推 256K prefill；支持真实语料 `--source corpus` | `eval_results/x9-compress.json` |
| `x9_compress_eval_local.py`（新） | **X9 端到端（本地）**：压缩 → 模型真读压缩结果作答 → 判分，对照不压缩 | `eval_results/x9-local-e2e.json` |
| `x9_phone_e2e.py`（新） | **X9 端到端（真机）**：同闭环但走手机 GenieX（127.0.0.1:18181，需手机在线/app 前台） | `eval_results/x9-phone-e2e.json` |
| `lab_bench.py` | 统一入口：`list` / `run --variant X --stages core,capacity,needle,agg,families [--force]` / `report` | `eval_results/LAB_LEADERBOARD.md` |
| `compare_results.py` / `layer_scan.py` / `smoke_test.py` | 配对检验（协议指纹 + McNemar + bootstrap CI）/ 层相似度诊断 / 变体冒烟 | 终端 |

## 用法

```bash
PY=D:/◆/Planability/tmp/kdenv/Scripts/python.exe
cd tools/kd/planix_lab

$PY lab_bench.py list                      # 看有哪些变体/底座 + 结果齐不齐
$PY lab_bench.py run --variant convloop    # 默认 core+capacity
$PY lab_bench.py run --variant convloop --stages core,capacity,needle,agg,families --lengths 8k
$PY lab_bench.py run --std-model lfm2.5-350m --stages capacity,needle,agg,families --lengths 8k
$PY lab_bench.py run --all --stages core --skip-latency --limit 4   # 冒烟
$PY lab_bench.py report                    # -> eval_results/LAB_LEADERBOARD.md

# 新计划变体的构建（loop 壳）：
$PY build_variants.py --variant convloop --plan-mode snake          # 回文循环
$PY build_variants.py --variant convloop --plan-mode ffn_only --loops 2   # FFN 循环
$PY build_variants.py --variant convloop --plan-mode hetero --hetero-conv 3 --hetero-attn 1
$PY build_variants.py --variant convloop --plan-mode attn_only --loops 2
```

## 口径纪律（沿用 eval_bench v2.2 / 卷二 §4）

- **未训练变体不跑全量评测（12-17 硬闸，脚本自己拦）**：`lab_bench.py run` 对没有
  `<variant>/trained/train_state.json`（steps_done>0）的变体**默认拒绝** core/needle/
  agg/families；只有 `--allow-untrained` 才放行、且强制降级为小样（`--limit 4
  --skip-latency`，结果名加 `-untrained` 防与正式结果混淆）。`capacity` 不受限。
  - 背景：12-13 前科是「零训练档判循环变体退化」，12-17 我又给 4 个未训练变体跑了
    全量 core（~30 分钟 GPU）→ 纪律落成上面这道门，不靠记得。
  - 训练产物 `trained/` 已接回评测链路：`planix_train.py` 保存时把 `planix_config.json`
    一并写进 `trained/`，`variant_loader` 检测到 `<variant>/trained/` 即优先用训练后权重。
- **训前只 smoke，训后跑全量**：基线锚点（std 底座）可跑全量；变体先 `smoke_test.py`
  → `planix_train.py` → `layer_scan.py`（第二轮 cos<1.0）→ 才跑 core/needle/agg/families。

## 全流程门清单（12-17 审计，防「靠记得」）

| 环节 | 会踩的坑 | 现在的门 |
|---|---|---|
| 抽层 build | 均匀抽层抽光 attention 层（12-17 两变体加载即炸/loss 13.6） | `build_variants.py` 类型感知抽层 + 抽后断言 `full_attention` 非空 |
| loop 壳语义 | generate 路径被改坏（12-17 三次：past_key_values→prepare_inputs→eos） | `smoke_test.py` **硬判 loop=1 与底座贪心逐字一致**（不一致 exit 1） |
| 未训练变体评测 | 零训练档被当成变体结论（12-13 前科；12-17 又跑全量 core） | `variant_loader.require_trained`：eval_bench / needle_variant / family_bench / lab_bench **四入口统一**默认拒绝；`--allow-untrained` 强制小样 + `-untrained` 结果后缀 |
| 训练产物 | 训完仍评未训练权重（trained/ 接不回） | `planix_train.py` 把 `planix_config.json` 写进 `trained/`；`variant_loader` 优先 loaded trained 权重 |
| 训练后判据 | 没看就有结论 | `lab_bench` 训练后要求 `scan_<name>.json` 存在（`--skip-scan-gate` 可绕） |
| 训练预算 | 不知训了什么 | `train_state.json` 记 steps/lr/bs/seqlen/docs + 语料留出区硬闸 0.8 |
| 报告误读 | 未训练行看成结论 | 排行榜加 `trained` 列（Y/N/-） |
| 结果落盘 | needle/agg 同名互相覆盖 | 已修：`needle-*` / `lcagg-*` 分开 |

**还没做成门的（诚实列，靠人 / 判断）**：

- 同数据同预算的**自动比对**：`train_state.json` 已记 steps/lr/bs/seqlen/docs，但
  compare_results 还没拿它校验「两组变体预算一致」；目前靠人看
- GPU 单重任务锁：没有文件锁/互斥；靠自觉一次只跑一个 GPU 任务
- `--force` 覆盖旧结果没有备份
- 磁盘余量检查（当前 D 盘 ~15G，训练会写 `trained/` 权重）
- 「训练前有没有跑过 smoke」：lab_bench 不检查，只靠流程
- 统计类要求（≥3 seeds、同卷 A/B、rich regime）本质是判断，不是能自动拦的

- **同数据同预算同卷**：跨口径不比较（`compare_results.py` 校验 protocol 指纹）
- **一票否决**：decode tok/s、KV B/token（`latency.kv_bytes_per_token` 是公式口径；`capacity-*.json` 里另有 `kv_bytes_per_token_attn` 仅算 attention 层）
- **有效容量三列**：权重有效秩 / 激活有效维 / DDL
- **长上下文专项**：needle 8K→256K 平坦度衰减 ≤10pp、KV ≤300MB、TTFT ≤60s 是 X2 探索口径；**13 聚合任务**是「不糊涂」的补充信号（单 needle 全对≠聚合对）
- **三族分层**：检索/状态/生成各自报（`families-*.json` 的 `summary.by_family`）
- **训练有效性**：`layer_scan.py` 训练后第二轮 cos 显著 <1.0

## 当前冒烟结果（2026-12-17，全在 `tmp/planixlab/eval_results/`）

| run | 结果 |
|---|---|
| std-lfm2.5-350m | capacity：权重有效秩 94.2 / 激活有效维 3.4 / DDL 5671.7 Mbit；needle 8k HIT 1/1；**agg13 = 5/13**；**三族 = 检索 4/5 · 状态 0/5 · 生成 3/5**；core 用 12-13 旧结果 |
| convloop（重建，未训练） | capacity：权重有效秩 94.2 / 激活有效维 3.8；needle 8k MISS 0/1（未训练 loop=2 退化，预期）；`latency.kv_bytes_per_token` 已补 **65536 B/tok**（32 逻辑层）；decode 32.83 tok/s |
| 计划变体前向冒烟 | 350M 上 `snake`（32 逻辑层）/ `hetero`（36）/ `ffn_only`（48）/ `attn_only`（48）前向均有限、正常返回；loop=1 与底座贪心**逐字一致**（缓存修复验证） |

> 注：`convloop` 的 core 分数（IFEval 0 / MMLU 0.12 / PPL 2069）是**未训练 loop=2** 的退化档，不是变体结论（须过 mini-CPT）。

## 通道 P（LC3 attention 三档）实测结论，2026-12-17

同一条 needle prompt，只改总长与针位（`qwen3-0.6b`，滑窗 W=4096）：

| 条件 | full | sliding |
|---|---|---|
| A 短 2600 tok（窗口未触发），针 55% | HIT | **HIT** |
| B 长 5300 tok，针 55%（**在窗口内**） | HIT | **MISS（空）** |
| C 长 5300 tok，针 90%（窗口内深处，距末端 ~500 tok） | HIT | **MISS（空）** |

- **A** = 滑窗机制本身可用（短序列三档输出逐字一致）；**C** = 针在窗口内仍 MISS
  → **不是「窗口外取不回」的结构性否定**
- **定性：§0.4 第二档否定边界**——零训练换 mask 机制，序列一超窗口就整体退化到
  无法作答，**必须训练才作数**（与 12-10 loop 分布偏移同源）
- agg13(8k)：full **8/13** / sliding 0/13 / hybrid 0/13（hybrid 是实现 bug，待修）
- **KV 墙**：Qwen3-0.6B = 114,688 B/tok → 256K ≈ 28GB（纯 attn 路线必须靠 KV
  共享/量化/内容稀疏；滑窗只解决「看得见」不解决「装得下」）
- **LFM2 系不支持滑窗层类型**（transformers 5.27 `Lfm2Model` 的 `causal_mask_mapping`
  硬编码 full_attention/conv 两种）→ 滑窗三档只能用纯 attn 底座做

**待修**：hybrid 档 decode 时 sliding mask 按窗口宽 4096 生成、cache k 是全长 5332
→ `RuntimeError: expanded size (5332) must match existing size (4096)`。`patch_cache_no_crop()`
已让各层 KV 等长（6000 tok 时 28 层全 6000），还需让滑窗 mask 宽度 = k 长度。

## 还没覆盖（后续按需补）

- 嵌合体（chimera）等自定义句型：写 `variant_loader.register_loader("chimera", fn)` 或变体目录给 `planix_config.json` 指定 kind + 已注册 loader
- 聚合任务为 13 题骨架（非 RULER 原版；同底座变体相对比较用）
- 三族任务为 15 题微基准（短上下文；不替代官方基准、不与 1.7B 场景 pass⁵ 混比）
- 多训练 seed 协议：core 的 `--seed` 只作用于题集抽样；训练 seed 靠变体目录名（`<variant>-s1`…）区分，report 自动汇总
