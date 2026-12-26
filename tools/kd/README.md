# tools/kd — 端侧蒸馏 KD 数据管线（M1）

立项文档：`◆/planability-ondevice-distill-plan.md`

## 流程

```
make_seeds.py  →  seeds.jsonl（种子语料，确定性可复现）
llama-server   →  老师推理服务（Nanbeige4.3-3B Q4_K_M，127.0.0.1:8080）
gen_teacher.py →  teacher.jsonl（KD 数据：prompt + 老师回答）
```

## 一次性准备

1. llama.cpp b13098+（**原生支持 nanbeige 架构**，上游 llama-arch.cpp 已实测含 NANBEIGE）：
   - Windows Vulkan/CPU 构建：`tmp/kd/llama/llama-server.exe`
   - 老师权重：ModelScope `Nanbeige/Nanbeige4.3-3B-GGUF` → `tmp/kd/teacher-q4km.gguf`（2.79GB）
2. 启动服务（须在 tmp/kd 目录，权重文件在旁）：
   ```
   llama-server --model teacher-q4km.gguf -c 8192 --port 8080
   ```

## 运行

```
cd tools/kd
python make_seeds.py            # 2700 条种子（2000 指令 + 400 拒答 + 300 长上下文）
python gen_teacher.py --limit 20   # 冒烟；去掉 limit = 全量（断点续跑，按 id 去重）
```

## 种子设计要点

- **refusal 两半**（防 LFM3 式拒答刷分）：`must_answer`（有确定答案，拒答=错）/
  `honest_uncertain`（无依据，裸拒=错、给理由作答=对）；
- **longctx 全自合成**（无版权问题）：针测/摘要/多跳，答案可程序验证；
- SplitMix64 确定性 PRNG：同 seed 必产同一批，扩产可复现。

## 规模目标

0.5~1 亿 token（立项 §3.1）。当前种子 2700 条是冒烟规模，正式扩产调
`--n-instruction/--n-refusal/--n-longctx`（模板组合上限约 10×20×6=1200 独特组合，
扩产需向模板池加料——下一步工作）。
