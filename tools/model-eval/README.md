# 端侧模型评测框架

同一套中文用例，打 **OpenAI 兼容端点**，比较端侧模型的：

- 质量：工具调用 JSON、日程抽取、记忆选择、摘要、拒答、格式遵循、数学、8K/16K 长上下文检索；
- 速度：首 token 延迟（TTFT）、解码 tok/s（字符估算，报告标 `est`）；
- 资源：`:localai` 进程 PSS 峰值（`adb shell dumpsys meminfo`）。

质量检查全部是确定性规则（contains / JSON / regex / 长度），不依赖外部裁判模型，PC 与 CI 结果可复现。

## 1. 手机侧准备

```bash
# 端侧引擎开关打开（App「我的 → 本地模型」），并确认模型已下载
adb -s ◆ forward tcp:18181 tcp:18181
```

模型下载：App「我的 → 本地模型（端侧 NPU）」里点对应行的「下载」。2026-12 新增档位：

| 档位 | 用途 |
|---|---|
| LFM3-1.7B | 端侧首选：1GB 级、256K 上下文、KV 最省 |
| Spark-X2.6-1.7B | 中文/工具调用，1M 架构（手机实用约 128K） |
| MiniCPM5-2B | 综合质量，128K（手机实用约 32K） |
| Spark-X2.6-4B | 4B 质量档，仅保留按钮；手机建议 32K 内 |
| MiniCPM5-15B-A2.5B | 实验：15B/2.5B MoE，4-bit 约 8.7GB，先验证预取/低比特 |

> 自定义架构（LFM3 / Spark / K2）依赖 GenieX 内置 llama.cpp 的模型支持。
> 下载成功但首次加载报架构错误时，说明当前 GenieX 版本还不识别，需升级运行时或走独立 llama.cpp。

### PC 侧预下载 / 校验

```bash
python tools/model-eval/fetch_models.py            # 三款必下
python tools/model-eval/fetch_models.py --only spark4b
python tools/model-eval/fetch_models.py --verify-only
```

文件落在 `tmp/local-models/`（gitignore），带 `manifest.json`（size/sha256）。
4B 与 15B 默认不下载；15B-Q4 约 9.1GB，PLK110 的 4.5GB 可用内存放不下。

手机落盘主路径仍是 App 内「下载」按钮（GenieX 直接从 ModelScope 拉取）；
PC 文件是离线备份/弱网备份，手机在线后走 LOCALFS 侧载导入（导入 UI 与注册表适配待接）。

### MiniCPM5-15B 实验档的优化路线

官方 ModelScope 卡片（2026-12-07 复核）把两条路的要求写得很死：

1. **Q3_gud-LCO（6.35GB）**：`MiniCPM5-15B-A2_5B-Q3_gud-LCO.gguf` 是 repack 包，
   卡片原文「requires llama.cpp-omni and cannot be loaded by stock llama.cpp」。
   它的「Memory saver」模式（专家按需从存储流式加载 + 小专家缓存，预测器内嵌在 GGUF 里）
   才是官方 iPhone 约 3GB / 30 tok/s 的正主，但那是 **llama.cpp-omni（第三方 fork）** 的能力。
2. **Q4_K_M（8.5GB）**：官方要求 **llama.cpp b12847+**；且 stock llama.cpp 没有专家流式加载，
   整文件 mmap 常驻 > PLK110 约 4.5GB 可用内存，必然 OOM。
3. **LiteRT-LM**：官方 `.litertlm` 支持 Android，但 15B 权重与 KV 仍会触碰内存墙。
4. **DSpark 草稿模型**：投机解码可提速，但需要运行时支持，且不降低权重常驻内存。

结论：GenieX 0.10 内置 llama.cpp 跑 15B 两条路都堵（版本不够 + 内存墙 + LCO 需 omni）。
按钮保留作实验档，真要启用得引入 llama.cpp-omni 或等 GenieX 升级内置 llama.cpp。

建议门禁：`PSS < 3.5GB` 且 `decode > 15 tok/s` 才考虑启用；否则只留实验按钮。

## 2. 跑评测

```bash
python tools/model-eval/run_eval.py --allow-local \
  --base-url http://127.0.0.1:18181/v1 \
  --models LiquidAI/LFM3-1.7B-GGUF \
           XHToken/Spark-X2.6-1.7B-GGUF \
           OpenBMB/MiniCPM5-2B-GGUF \
  --adb-serial ◆ \
  --out tools/model-eval/results/2026-12-07
```

- `--allow-local`：本机 adb forward 必须显式开启；默认拒绝环回/私网/保留地址，且禁止重定向。
- `--models` 省略时默认跑上面三款 1.7–2B。
- `--no-select`：模型由 App 手动切换（适合只测当前模型）。
- `--thinking off|on`：端侧思考 A/B。off 显式发 `thinking.type=disabled`，on 发 enabled；
  省略时保持 Spec 默认。端侧只有布尔开关，low/high/max 由客户端退化为 enabled；
  SDK 无 reasoning 独立流，思考文本会混在正文里，JSON/正则类检查要按原始输出解读。
- `--fake`：不连手机，用预设答案自测 runner/grader。

输出：

```
results/2026-12-07/
  results.csv     # 每模型每用例一行（含原始输出）
  report.md       # 汇总 + 明细（失败检查项）
```

## 3. 用 case 扩展

`cases.json` 每条：

```json
{
  "id": "todo_tool_call",
  "category": "agent",
  "prompt": "……",
  "max_tokens": 160,
  "checks": [
    {"type": "json_valid"},
    {"type": "json_keys", "keys": ["tool", "arguments"]},
    {"type": "json_field_equals", "path": "tool", "value": "todo_add"},
    {"type": "contains_all", "all": ["周报"]}
  ]
}
```

长上下文用例用 `context` 现场拼：

```json
"context": {
  "seed": "中性材料……",
  "target_chars": 16000,
  "needle": "唯一线索……",
  "question": "……？"
}
```

支持的检查：`contains_all`、`contains_any`、`not_contains`、`regex`、`max_chars`、
`min_chars`、`json_valid`、`json_keys`、`json_field_equals`。

## 4. 自测

```bash
python -m unittest discover -s tools/model-eval/tests -v
python tools/model-eval/run_eval.py --fake --out tmp/model-eval-fake
```

## 5. nCtx 升档复测（2026-12-07 真机，results/2026-12-07-*-32k / -16k-needle）

默认值从 Spec 调到真机验证过的档位后（LFM3/Spark=32K、MiniCPM=16K，见 §6）：

| 模型 | nCtx | 通过率 | needle_8k | needle_16k | 峰值 PSS | 平均 TTFT | 平均解码 tok/s(est) |
|---|---|---:|---|---|---:|---:|---:|
| LFM3-1.7B | 32K | 6/10 | ✓ 1961ms | ✓ 5077ms | 441MB | 968ms | 41 |
| Spark-X2.6-1.7B | 32K | 7/10 | ✓ 1738ms | ✓ 3745ms | 678MB | 847ms | 36 |
| MiniCPM5-2B | 16K | 5/8（短集） | ✓ 2832ms | ✓ 8416ms | 314MB | 392ms（短集） | 36（短集）/20（needle） |

- 上一轮（N_CTX=4096）三个 needle 全 SKIP；本轮**全部真跑通过**。
- **MiniCPM 的 SIGABRT 根因坐实**：不是长 prompt 本身，是 nCtx 小于 prompt Token 数时
  `llama_kv_cache::update` 直接 abort。16K 下 needle_8k/16k 稳定 2/2，进程零崩溃。
- 长上下文 TTFT 明显变长（16K prompt 3.7–8.4s），短会话不受影响；
  32K 常驻 KV 只让 LFM3 PSS 从 383MB 升到 441MB、Spark 到 678MB。
- Spark 16K decode 掉到 20 tok/s(est) 是字符估算噪声（该轮只跑了两条 needle），只作参考。

## 6. 端侧统一档位（LocalProfile）

| 档位 | 思考 | nCtx | 用途 |
|---|---|---:|---|
| Non-reasoning | 关 | 模型推荐值 | 默认：工具调用、JSON、日常对话 |
| Low | 开 | 4K | 短问题、少量推理 |
| Medium | 开 | 8K | 通用推理 |
| High | 开 | 16K | 长材料分析 |
| Ultra | 开 | 32K | 已验证的最大实用推理档 |

Non-reasoning 的推荐值：LFM3/Spark=32K、MiniCPM=16K、Qwen 系=8K（2026-12-08 上调：
4K 装不下主对话系统提示，真机报 Input prompt too long）。
首版 LFM3/Spark 开放五档；MiniCPM 只开放到 High，Ultra 必须经 32K 稳定性验证后开放；
旧 Qwen/QAIRT 未验证思考能力前只开放 Non-reasoning。**不支持的档位显式拒绝，不静默降级。**

```bash
python tools/model-eval/run_eval.py --allow-local --profile medium \
  --models LiquidAI/LFM3-1.7B-GGUF XHToken/Spark-X2.6-1.7B-GGUF OpenBMB/MiniCPM5-2B-GGUF
```

`--profile` 与 `--thinking` 互斥；前者测完整档位，后者只做底层思考开关 A/B。

### 6.1 五档真机矩阵（2026-12-07~08，results/2026-12-07-profile-*）

| 档位 | LFM3-1.7B | Spark-X2.6-1.7B | MiniCPM5-2B |
|---|---|---|---|
| Non-reasoning（全量） | 6/10 · 43tok/s · 387MB | 7/10 · 33tok/s · 647MB | 7/10 · 33tok/s · 284MB |
| Low（4K，8 短用例） | 1/8 | 3/8 | 2/8 |
| Medium（8K，8 短用例） | 2/8 | 3/8 | 3/8 |
| High（16K，8 短用例） | 2/8 | 2/8 | 3/8 |
| Ultra（32K，全量） | 2/10（needle 全过） | **7/10（needle 全过）** | HTTP 400 锁档 ✓ |

- MiniCPM Ultra 服务端 400（`maxContext=16384`），不静默降档——锁档契约生效。
- 思考档普遍损伤严格 JSON/格式任务（推理文本混入正文，与 §A/B 一致）；
  **例外：Spark Ultra 7/10 与 Non-reasoning 同分**（needle_8k/16k 1.82s/3.93s 全过）。
- 默认档 Non-reasoning 的推荐场景（工具调用/JSON）不变；思考档给长材料分析用。

## 7. 解读注意

- 官方综合均分来自不同 benchmark 集（Spark 63.3/49.6、MiniCPM5 53.9、LFM3 49.37），
  **不能直接横比**；本框架只比较同一组用例。
- tok/s 是字符估算，不是 tokenizer 真值；同一轮横向比较可用，跨轮次不要当绝对指标。
- 长上下文用例主要测“模型能否在 8K/16K 内找到 needle”，不代表 1M 可用；
  手机实用上下文受 4.5GB 可用内存和 KV 缓存限制。
- PSS 采样依赖 `run-as`/debug 包；daily 机上只读 `dumpsys`，不改变设备数据。
- 当前版本统一使用 §6 的 LocalProfile；`files/local-profile.txt` 跨进程同步档位。
  `files/local-nctx.txt` 只保留为开发/验收高级覆盖，设置它会退出产品档位；
  在 UI 选择任一档位会清除该覆盖。
- 旧版 GenieX 引擎 `N_CTX=4096` 时，超限的 needle 用例标 **SKIP**（不算质量失败）。
- MiniCPM5-2B 在 GenieX 0.10 的 KV-cache 路径上，**nCtx 小于 prompt Token 数会 SIGABRT**
  （表现为后续请求 RemoteDisconnected）；16K 下实测 2/2 通过、零崩溃，所以默认档封在 16K。
  若再遇到：重启 `:localai`，用 `cases-short.json`（无长用例）复测。
