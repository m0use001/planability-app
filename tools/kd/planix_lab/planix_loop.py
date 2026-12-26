"""Planix-Lab 变体一/二：Loop 包装器（nanbeige 式深度复用，权重零改动）。

配方（用户 12-10 拍板：loop 档位 + 杂交；本文件 = 通用 loop 件）：
  底座（LFM2.5-350M 混合骨架 / Qwen3.5-0.8B 纯 attn）权重全复用，
  物理层跑 num_loops 轮 = 逻辑层 n_phys × num_loops：
    - 普通模式 num_loops=1（= 原模型）
    - ultra 模式 num_loops=N（深度翻倍，权重不增，KV/conv 状态按逻辑层展开）
  与 nanbeige.cpp 语义一致：n_layer_all = n_phys × n_loops，每槽独立 KV index。

实现（读 transformers 5.27 lfm2 源码定）：
  attention/conv 的 cache 槽位 = 层对象上的固定 self.layer_idx；
  每轮 loop 改写为 loop*n_phys+li → 单 DynamicCache 大槽位，generate 兼容。

训练侧（loop dropout，把档位学进权重——12-10 分布偏移对策）：
  每步随机 num_loops ∈ {1, N}，权重在两种深度下都被训练；
  推理期改 config.num_loops 即切档，无需改权重。
"""
from __future__ import annotations

import math
import os
import random

import torch
from transformers import PretrainedConfig, PreTrainedModel, GenerationMixin
from transformers.cache_utils import DynamicCache
from transformers.modeling_outputs import CausalLMOutputWithPast


class PlanixLoopConfig(PretrainedConfig):
    model_type = "planix_loop"

    def __init__(self, base_config: dict | None = None, num_loops: int = 1,
                 loop_choices: list | None = None, loop_range=None,
                 dwa: bool = False, kv_share: bool = False,
                 plan_mode: str = "full", hetero_counts: list | None = None,
                 loop_input_inject: bool = False,
                 loop_input_inject_mode: str = "add",
                 loop_gate: bool = False,
                 loop_round_pos: bool = False,
                 loop_round_pos_offset: int = 0,
                 sandwich_norm: bool = False,
                 loop_depth_emb: bool = False,
                 depth_prior: str = "none",
                 truncate_bp: int = 0,
                 loop_round_scale: str = "none",
                 identity_penalty: float = 0.0,
                 loop_token_gate: bool = False,
                 asym_decode_loops: int = 0,
                 early_exit_conf: float = 0.0,
                 noise_ensemble: float = 0.0,
                 halt_head: bool = False,
                 halt_weight: float = 0.05,
                 layer_mask: bool = False,
                 workspace_tokens: int = 0,
                 bottleneck_latents: int = 0,
                 mla_latent_dim: int = 0,
                 loop_summary_tokens: int = 0,
                 fast_weights_rank: int = 0,
                 fast_weights_vdim: int = 64,
                 fast_weights_decay: float = 0.95,
                 fast_weights_gate_init: float = -4.0,
                 fast_weights_out_scale: float = 1.0,
                 memory_slots: int = 0,
                 memory_vdim: int = 64,
                 memory_topk: int = 8,
                 memory_layers: str = "7,11",
                 pool_embed_stride: int = 0,
                 **kwargs):
        super().__init__(**kwargs)
        self.base_config = base_config or {}
        self.num_loops = num_loops
        self.dwa = bool(dwa)   # DenseFormer DWA：跨迭代学习加权平均（2402.02622）
        # 12-18 配方 A：loop 输入注入（Universal Transformer / looped transformer 常见做法）。
        # 每轮开始把原始输入 embedding 加回隐藏态 —— 给第二轮一个「必须处理」的信号，
        # 对抗「第二轮学成恒等」（12-17/18 实测：dropout 0.9953 / fixed 0.9954 均 REJECT）。
        # 无新增参数（固定强度 1.0）→ 不引入 dw/pt 之外的参数保存问题。
        self.loop_input_inject = bool(loop_input_inject)
        # 注入方式：add=hidden+inputs_embeds（我们第一版，实测无效）；
        # concat_adapter=Linear([hidden, inputs_embeds])（Huginn arXiv:2502.05171 的
        # s_i = R(A([s_{i-1}, e]))，容量更大、初始恒等 → 训练友好）
        self.loop_input_inject_mode = loop_input_inject_mode or "add"
        # 12-19 CM-15 asym-prefill-decode：**推理期** decode 步（单 token + 已有 cache）
        # 改用 asym_decode_loops 轮（默认 0=关；如 2 → prefill loop=2, decode loop=1）。
        # 训练仍按 num_loops 正常走（fixed）。"读重写轻，KV 按 decode 档付"。
        self.asym_decode_loops = int(asym_decode_loops or 0)
        # 12-19 CM-16 early-exit-loop：推理期按第一轮 logits 置信度早退——
        # 第一轮 softmax top-1 概率 > early_exit_conf 的 token 直接用 h1（不跟第二轮），
        # 其余 token 用 h2（默认 0=关）。训练配 aux_first_pass 让第一轮 logits 可用。
        self.early_exit_conf = float(early_exit_conf or 0.0)
        # 12-19 CM-18 noisy-ensemble-loop：训练时每轮输入 hidden 加 N(0, σ²) 噪声
        # （σ = 该值，如 0.05；>0 启用）；推理时把各轮 logits 取平均（隐式自集成）。
        self.noise_ensemble = float(noise_ensemble or 0.0)
        # 12-19 CM-17 mor-lite：逐 token halt 头（PonderNet/ACT 简版）——
        # 训练时用「per-token 比较第一轮/第二轮 NLL，谁小选谁」作监督（BCE），
        # 推理时 g=h1 概率：hidden = g*h1 + (1-g)*h2（难 token 才用第二轮）。
        # 12-19 CM-19 learned-perm-lite：第二轮起每层一个可学习开关
        # g=sigmoid(mask_logits[r, li]) 缩放该层更新量（init -4 → ≈恒等起点）。
        self.layer_mask = bool(layer_mask)
        self.halt_head = bool(halt_head)
        self.halt_weight = float(halt_weight or 0.05)
        # 12-23 CM-35 workspace-tokens：序列前插 k 个可学习 token（模型自带草稿纸）。
        # 前插后 token 在后继每层都能通过因果注意力读到它们（读）；
        # 每层末尾再让这 k 个槽位对全序列做一次 cross-attention 写回（写）。
        # k=0 关闭（默认，不影响任何既有变体）。
        self.workspace_tokens = int(workspace_tokens or 0)
        # 12-24 CM-37 mla-latent-kv：Qwen3 全注意层的 KV 降到低秩潜空间
        # （每 token 缓存 1 个 latent_dim 维向量 + 1 维占位，8× KV 压缩）。
        # 0 关闭（默认，不影响既有变体）；仅 Qwen3 系底座支持。
        self.mla_latent_dim = int(mla_latent_dim or 0)
        # 12-25 CM-38 loop-summary-feedback（M4）：每轮 loop 结束把全序列 hidden
        # 汇成 m 个 summary token（cross-attn Q=learnable summary, KV=hidden），
        # 下一轮开始前让 hidden 反读（Q=hidden, KV=summary，gate init -2≈恒等）。
        # 0 关闭（默认，不影响既有变体）。
        self.loop_summary_tokens = int(loop_summary_tokens or 0)
        # 12-25 CM-39 fast-weights（M5 0.5B mock）：会话级低秩联想记忆——
        # 每层一个因果快权重记忆 S_t = Σ_{s≤t} λ^{t-s} k_s v_sᵀ（rank r，）
        # 读出 o_t = q_t S_t / C_t，λ=decay 做遗忘；序列结束即丢（用完即焚）。
        self.fast_weights_rank = int(fast_weights_rank or 0)
        self.fast_weights_vdim = int(fast_weights_vdim or 64)
        self.fast_weights_decay = float(fast_weights_decay or 0.95)
        self.fast_weights_gate_init = float(fast_weights_gate_init)
        self.fast_weights_out_scale = float(fast_weights_out_scale or 1.0)
        # 12-25 CM-40 memory-layer（M6）：1–2 个超大稀疏 product-key 记忆槽层
        # （Memory Layers 2412.09764）——加参数不加 FLOPs，知识卸载进权重。
        # memory_slots=每轴槽数 n（总 n² 个 product slots），0 关闭。
        self.memory_slots = int(memory_slots or 0)
        self.memory_vdim = int(memory_vdim or 64)
        self.memory_topk = int(memory_topk or 8)
        self.memory_layers = str(memory_layers or "7,11")
        # 12-25 CM-41 pooled-embedding（M7）：输入 embedding 固定步长 S 因果池化
        # （块内位置共用块首 embedding，无未来泄漏）；0 关闭。
        self.pool_embed_stride = int(pool_embed_stride or 0)
        # 12-23 CM-36 bottleneck-compress（Perceiver 式信息瓶颈）：
        # 在「中间层」的 hidden 通过 k 个 learnable latent 做一次
        # cross-attention 压缩（读），再用其对 hidden 做 cross-attention 解压写回。
        # 0 关闭（默认）；decode 步复用 prefill 存下的 latent。
        self.bottleneck_latents = int(bottleneck_latents or 0)
        # CM-12 门控循环：每轮一个**可学习乘性增益**（零初始化 → 训练前完全等价原样）。
        # 与 dropout/fixed/输入注入不同：它直接给「第二轮该放大还是抑制」一个可学旋钮，
        # 是唯一还没试过的结构性激励。
        self.loop_gate = bool(loop_gate)
        # 12-18 CM-65：每轮位置嵌入偏移 —— 「权重共享 + 同一输入 = 恒等不动点」
        # 的结构性解法：第 r 轮的 rope/position 整体平移 r×offset，让第二轮看到的
        # **位置分布与第一轮不同** → 「什么都不做」不再是最优解（输入分布变了，
        # 恒等会算错）。这与「加回输入」「换执行顺序」不同：它改的是位置坐标系，
        # 而不是改输入内容或顺序。
        self.loop_round_pos = bool(loop_round_pos)
        self.loop_round_pos_offset = int(loop_round_pos_offset or 0)
        if self.loop_round_pos and self.loop_round_pos_offset <= 0:
            # 没给偏移量就用序列长度当默认（第二轮相当于接在第一轮后面读）
            self.loop_round_pos_offset = 4096
        # 12-18 CM-67：sandwich norm（防状态坍缩，Huginn 论文）
        self.sandwich_norm = bool(sandwich_norm)
        # 12-18 CM-68：每轮**可学习深度嵌入**（UT「时间嵌入」的可学习版本）。
        # 为什么不用 CM-65 的位置偏移：rope position_ids 平移 4096 → 训练前
        # loop=2 直接崩成退化串（实测 'Economykol acebeebe…'）→ 训练要从
        # 一个坏掉的起点救回来，风险太高。深度嵌入**零初始化** → 训练前
        # 完全等价底座（冒烟门照过），训练中由梯度自己学出「第几轮」的差异，
        # 这正是 UT 每轮重加时间正弦嵌入想达到的效果。
        self.loop_depth_emb = bool(loop_depth_emb)
        # 12-18 CM-69：**深度采样先验**（Huginn arXiv:2502.05171）
        # 「训练每条序列从一个对数正态泊松深度先验采样 R，标准 next-token CE
        # 对所有深度共用」—— 这是「学会用循环」的核心杠杆：固定 R 会让模型
        # 错位记忆轮数，测试改 R 就分布外；采样覆盖多深度 → 深度鲁棒。
        # none=用 loop_choices 均匀/固定；log_normal_poisson=对数正态泊松。
        self.depth_prior = depth_prior or "none"
        if self.depth_prior not in ("none", "log_normal_poisson", "uniform"):
            raise ValueError(f"未知 depth_prior={self.depth_prior}")
        # 12-18 CM-70：**截断反传**（Huginn 只反传最后 k=8 轮）
        # 前面的轮次在 no_grad 下跑 → 省显存（激活不存）+ 避免远处轮次的
        # 长程信用干扰。0=关闭（全程反传）。
        self.truncate_bp = int(truncate_bp or 0)
        # 12-18 CM-71：**每轮残差缩放**（arXiv:2604.15259 / OpenReview 残差缩放条）
        # 权重共享下残差方差会**二次增长**，标准 1/√L 不够 → 需按 **1/L** 缩放。
        # 没有它时：第二轮的更新幅度压不住 → 训练不稳；模型为求稳会把第二轮
        # 学成「不动」（恒等偷懒的一种隐藏推手）。
        #   none    = 不缩放（原样）
        #   inv_l   = 每轮把「该层的更新量」× (1/L_c)，L_c = 核心块层数
        #   learnable = 每轮一个可学习标量（零初始化 → 训练前等价原样）
        self.loop_round_scale = loop_round_scale or "none"
        if self.loop_round_scale not in ("none", "inv_l", "learnable"):
            raise ValueError(f"未知 loop_round_scale={self.loop_round_scale}")
        # 12-19 CM-78：恒等惩罚系数（0=关；0.1~1.0 有效）
        self.identity_penalty = float(identity_penalty or 0.0)
        # 12-19 CM-79：**第二轮 token 级门控**（自研，诊断二 round2_help 直接指向）。
        # 实测（§9.6）：第二轮在 39% token 上正功、但伤害集中在最难的一档 token
        # （q3 +0.62 nats）——问题不是「第二轮不动」而是「第二轮无差别重算」，
        # 缺一个「哪些 token 别碰」的路由。
        # 机制：第一轮结束时对每个 token 的 hidden 算一个标量「难度分」
        #   gate = sigmoid(w·rms(h1) + b)，h = h1 + gate·(h2 − h1)。
        # w 零初始化 + b=-8（sigmoid≈0.0003）→ 训练前≈恒等（冒烟门照过）；
        # b=-4 实测不够：未训练时 h2−h1 巨大，0.018 的混合就把 logits 推飞 5.19。
        # 训练中 w 学出「范数 ↔ 难度」的映射，b 整体调第二轮介入强度。
        self.loop_token_gate = bool(loop_token_gate)
        if self.loop_input_inject_mode not in ("add", "concat_adapter"):
            raise ValueError(f"未知 loop_input_inject_mode="
                             f"{self.loop_input_inject_mode}")
        # 执行计划形态（12-17 扩展）：full=全循环；range=部分循环（同 loop_range）；
        # snake=回文/蛇形循环（偶数轮正序、奇数轮逆序）；
        # hetero=逐层循环次数表（如 conv 层 ×3、attn 层 ×1）；
        # ffn_only=attention 只跑 1 遍、各层 FFN 循环 N 遍；
        # attn_only=FFN 只跑 1 遍、各层 attention/conv 循环 N 遍。
        self.plan_mode = plan_mode or "full"
        if self.plan_mode not in ("full", "range", "snake", "hetero",
                                  "ffn_only", "attn_only"):
            raise ValueError(f"未知 plan_mode={self.plan_mode}")
        self.hetero_counts = list(hetero_counts) if hetero_counts else None
        # 推理期跨迭代 KV 共享：第二轮 attention 读第一轮同物理层 KV、不写入
        # （层扫描实证 attnloop 第二轮 26/28 层恒等、KV 冗余；仅全循环支持）
        self.kv_share = bool(kv_share)
        if self.kv_share and (loop_range or self.plan_mode not in ("full",)):
            self.kv_share = False
            print("[planix_loop] kv_share 仅支持全循环 full，已禁用")
        # 训练时每步从 loop_choices 随机抽（默认 [1, num_loops]）
        self.loop_choices = loop_choices or sorted({1, num_loops})
        # 循环范围：None=全循环（nanbeige 原生：n_phys×N）；
        # [start,end)=部分循环（只循环该段，其余层跑一次）——KV 账可控，12-11 用户问后加
        self.loop_range = list(loop_range) if loop_range else None
        if self.loop_range and self.plan_mode == "full":
            self.plan_mode = "range"
        if self.loop_range or self.plan_mode in ("snake", "hetero",
                                                 "ffn_only", "attn_only"):
            # 部分循环/特殊计划固定档位：DynamicCache 类型表按逻辑层序展开（固定 N），
            # 动态切 loop=1 会让 attention 层接到 conv 型槽位（12-11 实踩
            # 'LinearAttentionLayer has no attribute update'）——先锁死档位。
            self.loop_choices = [num_loops]
        bc = self.base_config
        self.vocab_size = bc.get("vocab_size", 65536)
        self.hidden_size = bc.get("hidden_size", 1024)
        # 12-17 修：**必须继承底座的生成终止字段**——之前 PlanixLoopConfig 连
        # eos_token_id 属性都没有（AttributeError），generate 永远识别不到 EOS →
        # 输出跑满 max_new_tokens（实测：底座 11 token 就 EOS 停、loop1 跑满 48），
        # 所有 loop 变体的 IFEval/MMLU/needle 输出长度与停止行为全错。
        for k in ("eos_token_id", "bos_token_id", "pad_token_id",
                  "sep_token_id", "max_position_embeddings",
                  "tie_word_embeddings", "is_encoder_decoder"):
            if k in bc:
                setattr(self, k, bc[k])
        n_phys = bc.get("num_hidden_layers", 16)
        self.num_hidden_layers = len(self.build_plan(n_phys, num_loops))
        # 逻辑层类型按执行计划展开——DynamicCache 按此建 conv/attn 槽位
        # （缺这个属性 generate 会把 conv 层建成普通 attention cache 直接炸，12-11 实踩）
        bt = bc.get("layer_types")
        if bt:
            self.layer_types = [bt[li] for li, _ in
                                self.build_plan(n_phys, num_loops)]

    def build_steps(self, n_phys: int, n_loops: int):
        """执行步骤 [(物理层号, 逻辑槽位号, part)]；part ∈ full/attn/ffn。

        全循环：0..n_phys 重复 N 轮；部分循环：前段一次 + [start,end) 跑 N 轮 + 后段一次；
        snake：偶数轮正序、奇数轮逆序；hetero：按 hetero_counts 逐层循环不同次数；
        ffn_only / attn_only：一层内 attn 与 ffn 分开跑（一个 1 遍、另一个 N 遍）。
        """
        mode = getattr(self, "plan_mode", "full") or "full"
        steps = []

        def _add(li, part="full"):
            steps.append((li, len(steps), part))

        if self.loop_range is not None or mode == "range":
            s, e = self.loop_range if self.loop_range is not None else (0, n_phys)
            for li in range(s):
                _add(li)
            for _ in range(n_loops):
                for li in range(s, e):
                    _add(li)
            for li in range(e, n_phys):
                _add(li)
            return steps
        if mode == "full":
            for _loop in range(n_loops):
                for li in range(n_phys):
                    _add(li)
            return steps
        if mode == "snake":
            for loop in range(n_loops):
                order = (range(n_phys) if loop % 2 == 0
                         else range(n_phys - 1, -1, -1))
                for li in order:
                    _add(li)
            return steps
        if mode == "hetero":
            counts = self.hetero_counts or [n_loops] * n_phys
            counts = (list(counts) + [1] * n_phys)[:n_phys]
            maxc = max(counts) if counts else 1
            for p in range(max(1, maxc)):
                for li in range(n_phys):
                    if counts[li] > p:
                        _add(li)
            return steps
        if mode in ("ffn_only", "attn_only"):
            reps = max(1, n_loops)
            for li in range(n_phys):
                if mode == "ffn_only":
                    _add(li, "attn")
                    for _ in range(reps):
                        _add(li, "ffn")
                else:
                    _add(li, "ffn")
                    for _ in range(reps):
                        _add(li, "attn")
            return steps
        raise ValueError(f"未知 plan_mode={mode}")

    def build_plan(self, n_phys: int, n_loops: int):
        """执行计划 [(物理层号, 逻辑槽位号)]，槽位=逻辑层序（=build_steps 去掉 part）。"""
        return [(li, lg) for li, lg, _p in self.build_steps(n_phys, n_loops)]


def _wrap_share_cache(cache, n_phys: int):
    """给 DynamicCache 挂跨迭代共享拦截：第二轮（layer_idx>=n_phys）update 时
    返回第一轮同物理层的既有 KV、不写入（层扫描实证：第二轮 KV 冗余）。"""
    if getattr(cache, "_planix_share_wrapped", False):
        return
    orig_update = cache.update

    def update(key_states, value_states, layer_idx, *args, **kwargs):
        if getattr(cache, "_planix_share", False) and layer_idx >= n_phys:
            layer = cache.layers[layer_idx - n_phys]
            return layer.keys, layer.values
        return orig_update(key_states, value_states, layer_idx, *args, **kwargs)

    cache.update = update
    cache._planix_share_wrapped = True
    cache._planix_share = False


class PlanixLoopForCausalLM(PreTrainedModel, GenerationMixin):
    """loop 壳：内部持有完整底座 ForCausalLM，forward 时把 backbone 层跑 N 轮。

    权重路径 base.*（保存时整个底座打包，from_pretrained 恢复即用）。
    """
    config_class = PlanixLoopConfig
    _supports_sdpa = False

    def __init__(self, config: PlanixLoopConfig, base_model):
        super().__init__(config)
        self.base = base_model          # Lfm2ForCausalLM / Qwen*ForCausalLM
        self.config = config
        # concat_adapter 注入模式：Linear([s, e]) —— Huginn 论文的做法
        # （s_i = R(A([s_{i-1}, e]))）。初始化成「取 s 那一半」的恒等映射，
        # 训练从恒等出发、靠梯度学出「如何使用 e」。
        if getattr(config, "loop_gate", False):
            import torch as _t
            # 每轮一个增益：训练前 0 → 乘 (1+0)=1，完全等价原行为
            self.loop_gate_logits = _t.nn.Parameter(
                _t.zeros(max(1, int(config.num_loops))))
        if getattr(config, "loop_input_inject_mode", "add") == "concat_adapter":
            import torch as _t
            h = getattr(config, "hidden_size", 0) or base_model.config.hidden_size
            self.inject_adapter = _t.nn.Linear(2 * h, h, bias=True)
            with _t.no_grad():
                self.inject_adapter.weight.zero_()
                self.inject_adapter.weight[:, :h].copy_(_t.eye(h))
                self.inject_adapter.bias.zero_()
        if getattr(config, "dwa", False):
            # DWA 跨迭代权重：每轮 loop 一个 logit，仅 num_loops 个标量）。
            # init 只在最后一轮有质量（softmax 恒等），训练前行为不变。
            import torch as _t
            init = _t.full((max(2, config.num_loops),), -100.0)
            init[-1] = 0.0
            self.dwa_logits = _t.nn.Parameter(init)
        if getattr(config, "sandwich_norm", False):
            # 12-18 CM-67：sandwich normalization（Huginn arXiv:2502.05171）
            # —— 论文明确指出「归一化/注入不合适 → token 间隐藏相关快速趋近 1，
            # 发生**状态坍缩**」，解法就是 sandwich norm（norm → core → norm）。
            # 我们的实现：**每轮内每层输出后再过一个 RMSNorm**（per-layer，
            # 16×hidden 参数 ≈ 16K，可忽略）。
            # **只在第二轮起生效** → loop=1 仍逐字等价底座（冒烟门照过）。
            import torch as _t
            import torch.nn as _nn

            class _RMSNorm(_nn.Module):
                def __init__(self, dim, eps=1e-6):
                    super().__init__()
                    self.weight = _nn.Parameter(_t.ones(dim))
                    self.eps = eps

                def forward(self, x):
                    dt = x.dtype
                    xf = x.float()
                    xf = xf * _t.rsqrt(xf.pow(2).mean(-1, keepdim=True) + self.eps)
                    return (self.weight.float() * xf).to(dt)

            _h = getattr(base_model.config, "hidden_size", 0)
            _n = len(getattr(base_model.model, "layers", []) or [])
            self.sandwich_norms = _nn.ModuleList(
                [_RMSNorm(_h) for _ in range(max(1, _n))])
        if getattr(config, "loop_depth_emb", False):
            # 12-18 CM-68：每轮一个 hidden 维的可学习深度嵌入（零初始化）
            import torch as _t
            _h = getattr(config, "hidden_size", 0) or base_model.config.hidden_size
            self.depth_embeddings = _t.nn.Embedding(max(1, int(config.num_loops)),
                                                   _h)
            with _t.no_grad():
                self.depth_embeddings.weight.zero_()
        if getattr(config, "loop_round_scale", "none") == "learnable":
            # 12-18 CM-71：每轮一个可学习更新幅度标量（零初始化 → 训练前等价原样）
            import torch as _t
            self.round_scale_logits = _t.nn.Parameter(
                _t.zeros(max(1, int(config.num_loops))))
        if getattr(config, "loop_token_gate", False):
            # 12-19 CM-79：token 级门控 head —— 从第一轮 hidden 的范数预测
            # 「这个 token 的第二轮该做多大幅度的更新」。
            # w 零初始化 + b=-4 → 训练前 gate≈0.018 ≈ 恒等（冒烟门照过）；
            # 训练中 w 学出「范数 ↔ 难度」的映射，b 整体调第二轮介入强度。
            import torch as _t
            _h = getattr(config, "hidden_size", 0) or base_model.config.hidden_size
            self.token_gate_w = _t.nn.Parameter(_t.zeros(_h))
            # 12-19 14:10：b 初值 -8 → 门控在 2000 步训练后几乎没打开（b 只动
            # -0.0006、w norm 0.026 → gate≈0.0003，第二轮被完全抑制）：
            # sigmoid 在 -8 处导数只有 0.0003，梯度被压没了（vanishing）。
            # 改 -2（gate≈0.12、导数 0.105）→ 从接近关闭起步但梯度健康。
            self.token_gate_b = _t.nn.Parameter(_t.tensor(-2.0))
        if getattr(config, "halt_head", False):
            # 12-19 CM-17：halt 头参数（w 零初始化,b=0 → 初始 g=0.5 混一半）
            import torch as _t
            _h = getattr(config, "hidden_size", 0) or base_model.config.hidden_size
            self.halt_w = _t.nn.Parameter(_t.zeros(_h))
            self.halt_b = _t.nn.Parameter(_t.tensor(0.0))
        if getattr(config, "layer_mask", False):
            # 12-19 CM-19：每轮每层可学习开关（n_loops × n_layers）
            import torch as _t
            _n_lay = len(getattr(base_model.model, "layers", []) or [])
            _nl = max(1, int(getattr(config, "num_loops", 2)))
            self.layer_mask_logits = _t.nn.Parameter(
                _t.full((_nl, max(1, _n_lay)), -4.0))
        if getattr(config, "workspace_tokens", 0):
            # 12-23 CM-35 workspace-tokens（草稿纸）：k 个可学习 token。
            # - ws_embed: k×H 初值（小随机）
            # - ws_attn : 每层末尾 ws→全序列 cross-attention（写回方向，8 头）
            # - ws_gate : 写回强度 sigmoid 门，init -2（≈0.12，接近关闭但梯度健康）
            import torch as _t
            import torch.nn as _nn
            _h = getattr(config, "hidden_size", 0) or base_model.config.hidden_size
            _k = int(config.workspace_tokens)
            self.ws_embed = _nn.Parameter(_t.randn(_k, _h) * 0.02)
            _nh = max(1, _h // 128)
            self.ws_attn = _nn.MultiheadAttention(_h, _nh, batch_first=True)
            self.ws_gate = _nn.Parameter(_t.tensor(-2.0))
        if getattr(config, "bottleneck_latents", 0):
            # 12-23 CM-36 bottleneck-compress（Perceiver 式）：
            # 中间层把整段 hidden 压成 k 个 latent（cross-attn Q=latent,KV=hidden），
            # 再用 latent 解压写回 hidden（cross-attn Q=hidden,KV=latent），
            # gate 初值 -2≈0.12 接近关闭但梯度健康。
            import torch as _t
            import torch.nn as _nn
            _h = getattr(config, "hidden_size", 0) or base_model.config.hidden_size
            _kl = int(config.bottleneck_latents)
            self.bn_latents = _nn.Parameter(_t.randn(_kl, _h) * 0.02)
            _nh = max(1, _h // 128)
            self.bn_compress = _nn.MultiheadAttention(_h, _nh, batch_first=True)
            self.bn_expand = _nn.MultiheadAttention(_h, _nh, batch_first=True)
            self.bn_gate = _nn.Parameter(_t.tensor(-2.0))
        if getattr(config, "mla_latent_dim", 0):
            # 12-24 CM-37 mla-latent-kv：把 Qwen3 每层 self_attn 的低秩潜空间
            # KV（down/up_k/up_v，SVD 暖启动）挂在 loop 壳上 → 自动进
            # loop_extra.pt；base 的 safetensors 仍是标准 Qwen3 布局。
            from mla_latent import install_mla_on_qwen3
            self.mla_layers = install_mla_on_qwen3(
                base_model, int(config.mla_latent_dim))
        if getattr(config, "loop_summary_tokens", 0):
            # 12-25 CM-38 loop-summary-feedback：每轮结束把全序列压成 m 个
            # summary token；下一轮每个 token 通过 cross-attn 读它。
            # gate init -2≈0.12 接近关闭但梯度健康（训练前近似等价底座）。
            import torch as _t
            import torch.nn as _nn
            _h = getattr(config, "hidden_size", 0) or base_model.config.hidden_size
            _m = int(config.loop_summary_tokens)
            self.ls_embed = _nn.Parameter(_t.randn(_m, _h) * 0.02)
            _nh = max(1, _h // 128)
            self.ls_compress = _nn.MultiheadAttention(_h, _nh, batch_first=True)
            self.ls_read = _nn.MultiheadAttention(_h, _nh, batch_first=True)
            self.ls_gate = _nn.Parameter(_t.tensor(-2.0))
        if getattr(config, "fast_weights_rank", 0):
            # 12-25 CM-39 fast-weights（M5 mock）：每物理层一套 q/k/v/o 低秩投影
            # + 门控（init -4≈0.018，训练前近似等价底座）；q/k 低秩 r、value
            # 低秩 vdim → 联想记忆是 r×vdim 的低秩矩阵，序列结束即丢。
            import torch as _t
            import torch.nn as _nn
            _h = getattr(config, "hidden_size", 0) or base_model.config.hidden_size
            _n = len(getattr(base_model, "model", base_model).layers)
            _fr = int(config.fast_weights_rank)
            _fv = int(getattr(config, "fast_weights_vdim", 64) or 64)
            self.fw_q = _nn.ModuleList([_nn.Linear(_h, _fr, bias=False)
                                       for _ in range(_n)])
            self.fw_k = _nn.ModuleList([_nn.Linear(_h, _fr, bias=False)
                                       for _ in range(_n)])
            self.fw_v = _nn.ModuleList([_nn.Linear(_h, _fv, bias=False)
                                       for _ in range(_n)])
            self.fw_o = _nn.ModuleList([_nn.Linear(_fv, _h, bias=False)
                                       for _ in range(_n)])
            with _t.no_grad():
                # 12-26 修（关键）：早先 q/k/v/o 四组投影全 ×0.02 → 复合缩放 1.6e-7，
                # 实测 fw_o 输出 RMS 仅 1.3e-14（bf16 下等于常数零），ON/OFF logits 差 0，
                # 梯度恒零 → CM-39/40 与记忆线首轮的「门没开」全是数值死区假阴性。
                # q/k/v 保留标准初始化，fw_o 仅缩 0.1（配合 gate≈0.12 仍有近恒等起点但可学）。
                for _lin in self.fw_o:
                    _lin.weight.mul_(0.1)
            self.fw_gate = _nn.Parameter(
                _t.full((_n,), float(getattr(config, "fast_weights_gate_init", -4.0))))
        if int(getattr(config, "memory_slots", 0) or 0):
            # 12-25 CM-40 memory-layer（M6 0.5B mock）：稀疏 product-key 记忆表。
            # 指定物理层各一套 k1/k2 查询投影 + e1/e2 子键表 + n² 槽 value 表；
            # 每 token 两轴各取 top-k（共 k² 个 product slots）稀疏读数，
            # 加参数几乎不加 FLOPs，prefill/decode 逐 token 同数学（无缓存）。
            import math as _math
            import torch as _t
            import torch.nn as _nn
            _h = getattr(config, "hidden_size", 0) or base_model.config.hidden_size
            _nslot = int(config.memory_slots)
            _vd = int(getattr(config, "memory_vdim", 64) or 64)
            _kd = 64
            _ml = [int(x) for x in str(getattr(config, "memory_layers", "7,11"))
                   .split(",") if x.strip()]
            _np = len(_ml)
            self.mem_layers = _ml
            self.mem_k1 = _nn.ModuleList([_nn.Linear(_h, _kd, bias=False)
                                          for _ in range(_np)])
            self.mem_k2 = _nn.ModuleList([_nn.Linear(_h, _kd, bias=False)
                                          for _ in range(_np)])
            self.mem_e1 = _nn.ParameterList([
                _nn.Parameter(_t.randn(_nslot, _kd) * 0.02)
                for _ in range(_np)])
            self.mem_e2 = _nn.ParameterList([
                _nn.Parameter(_t.randn(_nslot, _kd) * 0.02)
                for _ in range(_np)])
            self.mem_v = _nn.ParameterList([
                _nn.Parameter(_t.randn(_nslot * _nslot, _vd) * 0.02)
                for _ in range(_np)])
            self.mem_o = _nn.ModuleList([_nn.Linear(_vd, _h, bias=False)
                                         for _ in range(_np)])
            with _t.no_grad():
                # 12-26 同 CM-39 修：k1/k2/o 早先全 ×0.02（叠加 e1/e2/v 的 ×0.02）
                # 使稀疏记忆读数落进 bf16 死区；k1/k2 保留标准初始化，o 仅缩 0.1。
                for _lin in self.mem_o:
                    _lin.weight.mul_(0.1)
            # gate init -2（sigmoid 0.12）：吸取 CM-39 门 init -4 梯度消失、
            # 训后仍为初值的教训，保留近恒等起点但梯度健康。
            self.mem_gate = _nn.Parameter(_t.full((_np,), -2.0))

    # ---- 从现成底座暖启动（权重全复用，零新增参数） ----
    @classmethod
    def from_base_pretrained(cls, base_cls, path: str, num_loops: int = 2,
                             loop_choices: list | None = None,
                             loop_range=None, dwa: bool = False,
                             kv_share: bool = False, plan_mode: str = "full",
                             hetero_counts: list | None = None,
                             loop_input_inject: bool = False,
                             loop_input_inject_mode: str = "add",
                             loop_gate: bool = False,
                             loop_round_pos: bool = False,
                             loop_round_pos_offset: int = 0,
                             sandwich_norm: bool = False,
                             loop_depth_emb: bool = False,
                             depth_prior: str = "none",
                             truncate_bp: int = 0,
                             loop_round_scale: str = "none",
                             identity_penalty: float = 0.0,
                             loop_token_gate: bool = False,
                             asym_decode_loops: int = 0,
                             early_exit_conf: float = 0.0,
                             noise_ensemble: float = 0.0,
                             halt_head: bool = False,
                             halt_weight: float = 0.05,
                             layer_mask: bool = False,
                             workspace_tokens: int = 0,
                             bottleneck_latents: int = 0,
                             mla_latent_dim: int = 0,
                             loop_summary_tokens: int = 0,
                             fast_weights_rank: int = 0,
                             fast_weights_vdim: int = 64,
                             fast_weights_decay: float = 0.95,
                             fast_weights_gate_init: float = -4.0,
                             fast_weights_out_scale: float = 1.0,
                             memory_slots: int = 0,
                             memory_vdim: int = 64,
                             memory_topk: int = 8,
                             memory_layers: str = "7,11",
                             pool_embed_stride: int = 0, **kw):
        base = base_cls.from_pretrained(path, **kw)
        cfg = PlanixLoopConfig(base_config=base.config.to_dict(),
                               num_loops=num_loops, loop_choices=loop_choices,
                               loop_range=loop_range, dwa=dwa,
                               kv_share=kv_share, plan_mode=plan_mode,
                               hetero_counts=hetero_counts,
                               loop_input_inject=loop_input_inject,
                               loop_input_inject_mode=loop_input_inject_mode,
                               loop_gate=loop_gate,
                               loop_round_pos=loop_round_pos,
                               loop_round_pos_offset=loop_round_pos_offset,
                               sandwich_norm=sandwich_norm,
                               loop_depth_emb=loop_depth_emb,
                               depth_prior=depth_prior,
                               truncate_bp=truncate_bp,
                               loop_round_scale=loop_round_scale,
                               identity_penalty=identity_penalty,
                               loop_token_gate=loop_token_gate,
                               asym_decode_loops=asym_decode_loops,
                               early_exit_conf=early_exit_conf,
                               noise_ensemble=noise_ensemble,
                               halt_head=halt_head,
                               halt_weight=halt_weight,
                               layer_mask=layer_mask,
                               workspace_tokens=workspace_tokens,
                               bottleneck_latents=bottleneck_latents,
                               mla_latent_dim=mla_latent_dim,
                               loop_summary_tokens=loop_summary_tokens,
                               fast_weights_rank=fast_weights_rank,
                               fast_weights_vdim=fast_weights_vdim,
                               fast_weights_decay=fast_weights_decay,
                               fast_weights_gate_init=fast_weights_gate_init,
                               fast_weights_out_scale=fast_weights_out_scale,
                               memory_slots=memory_slots,
                               memory_vdim=memory_vdim,
                               memory_topk=memory_topk,
                               memory_layers=memory_layers,
                               pool_embed_stride=pool_embed_stride)
        return cls(cfg, base)

    @property
    def _backbone(self):
        return self.base.model          # Lfm2Model / Qwen*Model

    def _set_layer_idx(self, layer, logical: int):
        """改写 cache 槽位 idx 为逻辑层号（lfm2: self_attn/conv；qwen 系: self_attn）。"""
        for attr in ("self_attn", "conv", "attention"):
            sub = getattr(layer, attr, None)
            if sub is not None and hasattr(sub, "layer_idx"):
                sub.layer_idx = logical

    @staticmethod
    def _forward_part(layer, hidden, part, attention_mask=None,
                      position_embeddings=None, position_ids=None,
                      cache=None, **kwargs):
        """单跑层内一个子块（FFN-only / Attn-only 循环用）；保持层内残差结构。"""
        if hasattr(layer, "feed_forward"):          # LFM2 系
            if part == "attn":
                residual = hidden
                if getattr(layer, "is_attention_layer", True):
                    out = layer.self_attn(
                        hidden_states=layer.operator_norm(hidden),
                        position_embeddings=position_embeddings,
                        attention_mask=attention_mask,
                        position_ids=position_ids, cache=cache, **kwargs)
                else:
                    out = layer.conv(
                        hidden_states=layer.operator_norm(hidden), cache=cache,
                        attention_mask=attention_mask, **kwargs)
                out = out[0] if isinstance(out, tuple) else out
                return residual + out
            if part == "ffn":
                return hidden + layer.feed_forward(layer.ffn_norm(hidden))
        if hasattr(layer, "mlp"):                   # Qwen3 系
            if part == "attn":
                residual = hidden
                h = layer.input_layernorm(hidden)
                out = layer.self_attn(
                    hidden_states=h, attention_mask=attention_mask,
                    position_ids=position_ids, cache=cache,
                    position_embeddings=position_embeddings, **kwargs)
                out = out[0] if isinstance(out, tuple) else out
                return residual + out
            if part == "ffn":
                return hidden + layer.mlp(
                    layer.post_attention_layernorm(hidden))
        raise RuntimeError(f"层类型不支持 part={part}: {type(layer).__name__}")

    def forward(self, input_ids=None, attention_mask=None, position_ids=None,
                cache=None, past_key_values=None, inputs_embeds=None,
                labels=None, use_cache=None, num_loops: int | None = None,
                aux_first_pass: bool = False, aux_weight: float = 0.5,
                **kwargs) -> CausalLMOutputWithPast:
        bb = self._backbone
        base_cfg = self.base.config
        # 12-17 修：eval_bench.gen / HF 老口径用 past_key_values 传缓存；
        # 之前没接这个别名 → 每步新建 DynamicCache 丢掉上下文（loop 变体解码
        # 变成「只看最后一个 token」）。这里把别名接到 cache。
        if cache is None and past_key_values is not None:
            cache = past_key_values
        n_loops = num_loops or self.config.num_loops
        _mode = getattr(self.config, "plan_mode", "full") or "full"
        if self.config.loop_range or _mode not in ("full",):
            # 部分循环/特殊执行计划只有单一档位（cache 类型表锁死），忽略一切请求档位
            n_loops = self.config.num_loops
        elif self.training and self.config.loop_choices:
            n_loops = random.choice(self.config.loop_choices)   # loop dropout
        # 12-18 CM-69：**深度采样先验**（Huginn）——优先级高于 loop dropout：
        # 均匀抽 R 会让浅深度拿到过多梯度；论文用对数正态泊松（均值远大于 1）
        # 把预算集中在常用小深度、同时保留少量大深度。
        if self.training and getattr(self.config, "depth_prior", "none") != "none":
            _nmax = int(self.config.num_loops)
            if _nmax >= 2:
                _prior = getattr(self.config, "depth_prior", "none")
                if _prior == "uniform":
                    n_loops = random.randint(1, _nmax)
                else:  # log_normal_poisson
                    # R ~ Poisson(λ) 后取 log-normal 形状；实现上用
                    # 「几何均值 + 对数正态抖动」近似，保持 R∈[1, nmax]
                    _mu = math.log(max(1.0, _nmax * 0.5))
                    _sigma = 0.5
                    _r = int(round(math.exp(random.gauss(_mu, _sigma))))
                    n_loops = max(1, min(_nmax, _r))

        # 12-19 CM-15 asym-prefill-decode：推理期 decode 步（单 token + 已有
        # cache）改用 asym_decode_loops 轮（如 1）→ prefill 仍 num_loops 轮。
        # 只对 full 模式有效（其它模式 cache 槽位锁死）。
        _asym = int(getattr(self.config, "asym_decode_loops", 0) or 0)
        if os.environ.get("PLANIX_ASYM_DECODE", "1") == "0":
            _asym = 0                      # 消融对照用：关掉 asym（恢复全 loop）
        if _asym > 0 and not self.training and cache is not None:
            _seq = (inputs_embeds.shape[1] if inputs_embeds is not None
                    else (input_ids.shape[1] if input_ids is not None else 0))
            if _seq == 1:
                try:
                    _past_len = int(cache.get_seq_length())
                except Exception:  # noqa: BLE001
                    _past_len = 1
                if _past_len > 0:
                    n_loops = _asym

        if inputs_embeds is None:
            inputs_embeds = bb.embed_tokens(input_ids)

        # 12-25 CM-41 pooled-embedding（M7 下界对照）：输入按固定步长 S 因果池化——
        # 每 S 个 token 一组，块内所有位置共用块首 embedding（只用 ≤i 的信息，
        # 无未来泄漏）；无门、不可关闭，直接测「输入分辨率粗化」的能力下界。
        # 不改序列长度/labels/position_ids/KV 账；decode（T=1）用 _pe_cache 续块首，
        # 与 prefill 同数学。真省算力需序列缩短（第二阶段），本探针只测信息保真。
        _pe_s = int(getattr(self.config, "pool_embed_stride", 0) or 0)
        if _pe_s > 1 and inputs_embeds is not None:
            _past_len = 0
            if cache is not None:
                try:
                    _past_len = int(cache.get_seq_length())
                except Exception:  # noqa: BLE001
                    _past_len = 0
            if inputs_embeds.shape[1] > 1:
                _t = inputs_embeds.shape[1]
                _dev = inputs_embeds.device
                _starts = torch.arange(0, _t, _pe_s, device=_dev)
                _blk = torch.arange(_t, device=_dev) // _pe_s
                _heads = inputs_embeds[:, _starts, :]
                inputs_embeds = _heads[:, _blk, :]
                if not hasattr(self, "_pe_cache"):
                    object.__setattr__(self, "_pe_cache", {})
                self._pe_cache["heads"] = _heads.detach()
            elif _past_len > 0:
                _heads = getattr(self, "_pe_cache", {}).get("heads")
                _pos = _past_len
                if _pos % _pe_s == 0:
                    if _heads is not None:
                        _heads = torch.cat(
                            [_heads.to(inputs_embeds.dtype), inputs_embeds], dim=1)
                    else:
                        _heads = inputs_embeds.detach()
                    if not hasattr(self, "_pe_cache"):
                        object.__setattr__(self, "_pe_cache", {})
                    self._pe_cache["heads"] = _heads.detach()
                elif _heads is not None and (_pos // _pe_s) < _heads.shape[1]:
                    inputs_embeds = _heads[:, _pos // _pe_s:_pos // _pe_s + 1, :] \
                        .to(inputs_embeds.dtype)

        # 12-23 CM-35 workspace-tokens：prefill/整序列前向时把 k 个可学习 token
        # 前插到序列最前（labels 对应位补 -100）；自回归 decode 步（cache 已有
        # 长度）不重复前插——ws 的 K/V 已在 prefill 时缓存，decode 自然读到。
        _ws_k = int(getattr(self.config, "workspace_tokens", 0) or 0)
        _ws_prepend = 0
        if _ws_k > 0 and inputs_embeds is not None and inputs_embeds.shape[1] > 0:
            _past0 = 0
            if cache is not None:
                try:
                    _past0 = int(cache.get_seq_length())
                except Exception:  # noqa: BLE001
                    _past0 = 0
            if _past0 == 0:
                _ws_tok = self.ws_embed.to(dtype=inputs_embeds.dtype)
                _ws_tok = _ws_tok.unsqueeze(0).expand(inputs_embeds.shape[0], -1, -1)
                inputs_embeds = torch.cat([_ws_tok, inputs_embeds], dim=1)
                _ws_prepend = _ws_k
                if labels is not None:
                    labels = torch.cat([
                        torch.full((labels.shape[0], _ws_k), -100,
                                   dtype=labels.dtype, device=labels.device),
                        labels], dim=1)
                # position_ids 若由调用方传入（generate 会按原始长度传 21）→
                # 与前插后的 29 维不匹配 → 弃用调用方的，让下面按 embeds 长度重建。
                if position_ids is not None:
                    position_ids = None

        if use_cache and cache is None:
            cache = DynamicCache(config=self.config)   # 逻辑层类型在 self.config
        if getattr(self.config, "kv_share", False) and cache is not None:
            _wrap_share_cache(cache, len(bb.layers))
        if position_ids is None:
            past = cache.get_seq_length() if cache is not None else 0
            position_ids = torch.arange(inputs_embeds.shape[1],
                                        device=inputs_embeds.device) + past
            position_ids = position_ids.unsqueeze(0)

        # 12-23 CM-35：外部传入的 2D attention_mask 长度按原 ids 算，
        # 前插 ws 后总长变了 →
        #   · 形状正好是原长 → 左补 _ws_prepend 个可见位（ws 对所有后续位置都可见）
        #   · 其余情况（dict / 4D / 形状对不上）→ 置空，由内部按 embeds 形状重建因果 mask
        if _ws_prepend and attention_mask is not None:
            if (torch.is_tensor(attention_mask) and attention_mask.dim() == 2
                    and attention_mask.shape[-1] == inputs_embeds.shape[1] - _ws_prepend):
                _left = torch.ones(attention_mask.shape[0], _ws_prepend,
                                   dtype=attention_mask.dtype,
                                   device=attention_mask.device)
                attention_mask = torch.cat([_left, attention_mask], dim=1)
            else:
                attention_mask = None
        # mask/position 全部轮共享（同一 token 序列）
        from transformers.masking_utils import create_causal_mask
        if not isinstance(attention_mask, dict):
            mask_kwargs = {"config": base_cfg, "inputs_embeds": inputs_embeds,
                           "attention_mask": attention_mask, "cache": cache,
                           "position_ids": position_ids}
            # 12-18 修：**全 conv 变体**（CM-26 残体）不能建 full_attention mask ——
            # cache 里只有 recurrent/LinearAttention 层，create_causal_mask 调
            # cache.get_mask_sizes 会抛「Cache seem to only contain LinearAttention
            # layers」。只有存在非 conv 层时才建全注意 mask。
            _lt = list(getattr(base_cfg, "layer_types", None) or [])
            _has_attn = any(str(t) != "conv" for t in _lt)
            masks = {}
            if _has_attn:
                masks["full_attention"] = create_causal_mask(**mask_kwargs)
            else:
                masks["full_attention"] = None
            if hasattr(bb, "layers") and _lt:
                from transformers.masking_utils import create_recurrent_attention_mask
                masks["conv"] = create_recurrent_attention_mask(**mask_kwargs)
            else:
                masks["conv"] = masks["full_attention"]
        else:
            masks = attention_mask

        hidden = inputs_embeds
        pos_emb = bb.rotary_emb(hidden, position_ids=position_ids) \
            if hasattr(bb, "rotary_emb") else None
        # 12-18 CM-65：每轮位置偏移（第二轮起 position_ids + r×offset）
        _round_pos = bool(getattr(self.config, "loop_round_pos", False))
        _round_off = int(getattr(self.config, "loop_round_pos_offset", 0) or 0)
        _sandwich = bool(getattr(self.config, "sandwich_norm", False)) \
            and hasattr(self, "sandwich_norms")
        _depth_emb = bool(getattr(self.config, "loop_depth_emb", False)) \
            and hasattr(self, "depth_embeddings")
        _tok_gate = bool(getattr(self.config, "loop_token_gate", False)) \
            and hasattr(self, "token_gate_w")
        _trunc_k = int(getattr(self.config, "truncate_bp", 0) or 0)
        _rs_mode = getattr(self.config, "loop_round_scale", "none") or "none"
        if _rs_mode == "learnable" and not hasattr(self, "round_scale_logits"):
            _rs_mode = "none"
        _round_scale = 1.0
        n_phys = len(bb.layers)
        steps = self.config.build_steps(n_phys, n_loops)
        _bn_k = int(getattr(self.config, "bottleneck_latents", 0) or 0)
        _bn_at = max(0, len(steps) // 2 - 1)   # 中间层（最后一步的前一步）之后
        # 12-25 CM-38 loop-summary-feedback：每轮边界（区间/全循环都支持）
        _ls_k = int(getattr(self.config, "loop_summary_tokens", 0) or 0)
        _ls_starts, _ls_bounds = set(), set()
        if _ls_k > 0:
            if getattr(self.config, "loop_range", None):
                _ls_s, _ls_e = (int(self.config.loop_range[0]),
                                int(self.config.loop_range[1]))
                _ls_span = max(1, _ls_e - _ls_s)
                for _r_i in range(n_loops - 1):
                    _ls_bounds.add(_ls_s + (_r_i + 1) * _ls_span - 1)
                    _ls_starts.add(_ls_s + (_r_i + 1) * _ls_span)
            else:
                for _r_i in range(n_loops - 1):
                    _ls_bounds.add((_r_i + 1) * n_phys - 1)
                    _ls_starts.add((_r_i + 1) * n_phys)
        _ls_z = None
        # 12-25 CM-39 fast-weights（会话级低秩联想记忆，decode 用缓存状态）
        _fw_r = int(getattr(self.config, "fast_weights_rank", 0) or 0)
        _fw_decay = float(getattr(self.config, "fast_weights_decay", 0.95) or 0.95)
        _fw_out_scale = float(getattr(self.config, "fast_weights_out_scale", 1.0) or 1.0)
        _fw_off = os.environ.get("PLANIX_FW_OFF", "0") == "1"
        if _fw_r > 0 and not hasattr(self, "_fw_cache"):
            object.__setattr__(self, "_fw_cache", {})
        _fw_cache = getattr(self, "_fw_cache", {}) if _fw_r > 0 else {}
        # 12-25 CM-40 memory-layer：稀疏 product-key 记忆层（逐 token 独立，无缓存）
        _mem_slots = int(getattr(self.config, "memory_slots", 0) or 0)
        _mem_topk = int(getattr(self.config, "memory_topk", 8) or 8)
        _mem_map = ({int(p): i for i, p in enumerate(self.mem_layers)}
                    if _mem_slots > 0 and hasattr(self, "mem_layers") else {})
        use_dwa = (getattr(self.config, "dwa", False)
                   and _mode == "full"
                   and self.config.loop_range is None and n_loops > 1)
        loop_outs = []
        _round_end = []   # 12-19 CM-78：每轮结束的 final hidden（算恒等惩罚）
        _ne_conf = float(getattr(self.config, "noise_ensemble", 0.0) or 0.0)
        if os.environ.get("PLANIX_NOISE_ENSEMBLE", "1") == "0":
            _ne_conf = 0.0   # 消融对照：关 ensemble/噪声
        _ne_rounds = []   # 12-19 CM-18：推理期收集每轮 final hidden 做 logits 平均
        _hh_on = bool(getattr(self.config, "halt_head", False))             and hasattr(self, "halt_w")             and os.environ.get("PLANIX_HALT_HEAD", "1") != "0"
        _lm_on = bool(getattr(self.config, "layer_mask", False))             and hasattr(self, "layer_mask_logits")             and os.environ.get("PLANIX_LAYER_MASK", "1") != "0"
        _hh_h1 = None
        _hh_h2 = None
        _halt_aux = None
        aux_loss = None   # 12-17：第一轮辅助损失（--aux-first-pass）
        inject = bool(getattr(self.config, "loop_input_inject", False))
        for exec_i, (li, logical, part) in enumerate(steps):
            # 12-18 CM-65：按轮换位置坐标（第 r 轮 position_ids + r×offset）
            _r = exec_i // max(1, n_phys)
            if _round_pos and _r > 0 and _round_off:
                pos_ids_r = position_ids + _r * _round_off
                pos_emb_r = (bb.rotary_emb(hidden, position_ids=pos_ids_r)
                             if hasattr(bb, "rotary_emb") else None)
            else:
                pos_ids_r, pos_emb_r = position_ids, pos_emb
            # 12-18 配方 A：loop 输入注入——每轮起点把输入 embedding 加回隐藏态
            # （固定强度 1.0，无新参数；给第二轮「必须处理」的信号，对抗恒等）
            if getattr(self.config, "loop_gate", False) and exec_i > 0 and                     exec_i % n_phys == 0:
                _li = exec_i // n_phys
                _g = self.loop_gate_logits[min(_li, self.loop_gate_logits.numel() - 1)]
                hidden = hidden * (1.0 + _g)
            if inject and exec_i > 0 and exec_i % n_phys == 0:
                if getattr(self.config, "loop_input_inject_mode", "add") ==                         "concat_adapter":
                    # dtype 防御：adapter 与 base 可能不同精度（12-18 CPU 冒烟撞到
                    # BFloat16 vs Float）→ 输入 cast 到 adapter 精度、输出 cast 回
                    _cat = torch.cat([hidden, inputs_embeds], dim=-1).to(
                        self.inject_adapter.weight.dtype)
                    hidden = self.inject_adapter(_cat).to(hidden.dtype)
                else:
                    hidden = hidden + inputs_embeds
            # 12-19 CM-18 noisy-ensemble：训练时每轮输入 hidden 加高斯噪声
            if (_ne_conf > 0 and self.training and exec_i > 0
                    and exec_i % n_phys == 0):
                hidden = hidden + _ne_conf * torch.randn_like(hidden)
            # 12-25 CM-38 loop-summary-feedback：新一轮开始，hidden 反读上一轮
            # 压出的 summary（cross-attn Q=hidden, KV=summary；gate init≈关闭）
            if (_ls_k > 0 and exec_i in _ls_starts and _ls_z is not None
                    and _ls_z.shape[0] == hidden.shape[0]):
                _lso = self.ls_read(hidden.float(), _ls_z, _ls_z,
                                    need_weights=False)[0]
                _lsg = torch.sigmoid(self.ls_gate.float())
                hidden = (hidden.float() + _lsg * _lso).to(hidden.dtype)
            layer = bb.layers[li]
            self._set_layer_idx(layer, logical)
            if getattr(self.config, "kv_share", False) and cache is not None:
                # 全循环：执行位 >= n_phys 即第二轮，开共享读
                cache._planix_share = exec_i >= n_phys
            ltype = base_cfg.layer_types[li] \
                if getattr(base_cfg, "layer_types", None) else "full_attention"
            # 12-18 CM-71：每轮残差缩放（权重共享 → 残差方差二次增长 → 需 1/L）
            # 只缩放「这一层的更新量」（out - in），残差主干保持不变。
            _h_in = hidden
            _rs = _round_scale
            if (_rs_mode != "none" and _r > 0):
                if _rs_mode == "inv_l":
                    _rs = 1.0 / max(1, n_phys)
                elif _rs_mode == "learnable":
                    _rs = 1.0 + torch.tanh(
                        self.round_scale_logits[min(_r,
                                                   self.round_scale_logits.numel() - 1)])
            # 12-18 CM-70：**截断反传**（Huginn 只反传最后 k 轮）——
            # 前 (n_loops-k) 轮在 no_grad 下跑：激活不存 → 省显存，
            # 同时避免远处轮次的长程信用干扰后面的轮次。
            _no_grad_round = (_trunc_k > 0 and n_loops > _trunc_k
                              and _r < n_loops - _trunc_k)
            if _no_grad_round:
                with torch.no_grad():
                    if part == "full":
                        hidden = layer(hidden, attention_mask=masks[ltype],
                                       position_embeddings=pos_emb_r,
                                       position_ids=pos_ids_r, cache=cache,
                                       **kwargs)
                    else:
                        hidden = self._forward_part(
                            layer, hidden, part, attention_mask=masks[ltype],
                            position_embeddings=pos_emb_r,
                            position_ids=pos_ids_r, cache=cache, **kwargs)
            elif part == "full":
                hidden = layer(hidden, attention_mask=masks[ltype],
                               position_embeddings=pos_emb_r,
                               position_ids=pos_ids_r, cache=cache, **kwargs)
            else:
                hidden = self._forward_part(
                    layer, hidden, part, attention_mask=masks[ltype],
                    position_embeddings=pos_emb_r, position_ids=pos_ids_r,
                    cache=cache, **kwargs)
            # lfm2 层直接返回 Tensor；qwen 系可能返回 tuple
            if isinstance(hidden, tuple):
                hidden = hidden[0]
            # 12-18 CM-71：把这一层的更新量按 1/L 缩放（残差主干不动）
            if (_rs_mode != "none" and _r > 0 and _rs != 1.0
                    and hidden.shape == _h_in.shape):
                hidden = _h_in + (hidden - _h_in) * _rs
            # 12-19 CM-19：第二轮起每层按可学习开关缩放该层更新量
            if (_lm_on and _r > 0 and hidden.shape == _h_in.shape):
                _lml = self.layer_mask_logits[
                    min(_r, self.layer_mask_logits.shape[0] - 1), li]
                _lm_g = torch.sigmoid(_lml.float()).to(hidden.dtype)
                hidden = _h_in + (hidden - _h_in) * _lm_g
            # 12-18 CM-67：sandwich norm —— **第二轮起**每层输出再过 RMSNorm。
            # 第一轮不碰 → loop=1 逐字等价底座（冒烟门不变）。
            if (_sandwich and _r > 0 and li < len(self.sandwich_norms)):
                hidden = self.sandwich_norms[li](hidden)
            # 12-18 CM-68：每轮深度嵌入（零初始化 → 训练前等价；训练中学习轮次差异）
            if (_depth_emb and _r > 0 and _r < self.depth_embeddings.num_embeddings):
                _de = self.depth_embeddings.weight[_r].to(hidden.dtype)
                hidden = hidden + _de.view(1, 1, -1)
            # 12-19 CM-79：token 级门控 —— 第一轮结束时记录 h1；第二轮结束的
            # 更新量按 per-token gate 缩放 h = h1 + gate·(h2 − h1)。
            # gate = sigmoid((h1/rms(h1))·w + b)：w/b 从第一轮的隐状态学出
            # 「哪些 token 该动」。b=-8 起 → 训练前 ≈ 恒等（冒烟门照过）。
            # 12-19 13:05 修广播 bug：早先写 (rms 标量 * w 向量) 形状不匹配
            # （T=512 vs H=1024 报错）→ 改成单位 RMS 化 hidden 的线性探针。
            if (_tok_gate and (exec_i + 1) % n_phys == 0):
                if _r == 0:
                    _gate_h1 = hidden.float()
                else:
                    _gn = _gate_h1.pow(2).mean(-1, keepdim=True).sqrt()
                    _x = _gate_h1 / _gn.clamp_min(1e-6)
                    _gate = torch.sigmoid(
                        (_x * self.token_gate_w).sum(-1, keepdim=True)
                        + self.token_gate_b).to(hidden.dtype)
                    _h1g = _gate_h1.to(hidden.dtype)
                    hidden = _h1g + _gate * (hidden - _h1g)
                    # 诊断用：暴露最近一次 gate（gate_probe.py 读它）
                    self._last_gate = _gate.detach().squeeze(-1)
                    # 门控结果作为下一轮的新基准
                    _gate_h1 = hidden.float()
            # 12-25 CM-39 fast-weights（M5 0.5B mock）：每步一次会话级低秩联想
            # 记忆——S_t = λ S_{t-1} + k_t v_tᵀ（rank r × vdim，λ=decay 遗忘），
            # 读出 o_t = q_t S_t / C_t（C 为衰减计数），gate init -4≈0.018。
            # prefill 用因果衰减权重一次性算完并留末态（_fw_cache[logical]），
            # decode 步（T=1）用留的态增量更新——同一数学，跨调用缓存。
            if (_fw_r > 0 and hidden.dim() == 3 and hasattr(self, "fw_q")
                    and not _fw_off):
                _x = hidden.float()
                _fq = self.fw_q[li](_x)
                _fk = self.fw_k[li](_x)
                _fv = self.fw_v[li](_x)
                _T = hidden.shape[1]
                _fsc = 1.0 / math.sqrt(_fw_r)
                if _T > 1:
                    _sc = torch.einsum("btd,bsd->bts", _fq, _fk) * _fsc
                    _idx = torch.arange(_T, device=hidden.device)
                    _diff = (_idx[:, None] - _idx[None, :]).float()
                    _lam = torch.tensor(_fw_decay, device=hidden.device,
                                        dtype=torch.float32)
                    _D = torch.where(_diff >= 0,
                                     torch.pow(_lam, _diff.clamp(min=0)),
                                     torch.zeros((), device=hidden.device))
                    _o = torch.einsum("bts,bsh->bth", _sc * _D, _fv) \
                        / _D.sum(-1).clamp(min=1.0)[None, :, None]
                    _w = torch.pow(_lam, (_T - 1 - _idx).float())
                    # S = Σ_s λ^{T-1-s} k_s v_sᵀ（对所有 s 求和 → (b,r,vdim)），
                    # 12-25 修：早先写 "btd,bsh->btdh" 把 s 求和、t 保留，
                    # 存成 (b,T,r,vdim)，decode 读出把 hidden 从 1 token 膨胀回 T
                    # → 自回归状态污染（IFE 12.1%/degen28 的假负结果根因）。
                    _S = torch.einsum("bsd,bsh->bdh",
                                      _fk * _w[None, :, None], _fv)
                    _fw_cache[logical] = (_S.detach(),
                                          float(_w.sum().item()))
                else:
                    _st = _fw_cache.get(logical)
                    if (_st is None or _st[0].shape[0] != hidden.shape[0]
                            or _st[0].device != hidden.device):
                        _S = torch.einsum("bsd,bsh->bdh", _fk, _fv)
                        _C = 1.0
                    else:
                        _S = _fw_decay * _st[0] + torch.einsum(
                            "bsd,bsh->bdh", _fk, _fv)
                        _C = _fw_decay * _st[1] + 1.0
                    _fw_cache[logical] = (_S.detach(), _C)
                    _o = torch.einsum("btd,bdh->bth", _fq, _S) \
                        / max(1.0, _C)
                _fo = self.fw_o[li](_o)
                _fg = _fw_out_scale * torch.sigmoid(self.fw_gate[li].float())
                hidden = (hidden.float() + _fg * _fo).to(hidden.dtype)
            # 12-25 CM-40 memory-layer（M6）：稀疏 product-key 记忆读数。
            # 两轴各 top-k → k² 个 product slots；score=s1+s2，softmax 加权 gather
            # value 表，逐 token 独立（prefill/decode 同数学，无需缓存）。
            if (_mem_slots > 0 and li in _mem_map
                    and os.environ.get("PLANIX_MEM_OFF", "0") != "1"):
                _mi = _mem_map[li]
                _mx = hidden.float()
                _b, _t, _ = _mx.shape
                _mk1 = self.mem_k1[_mi](_mx)
                _mk2 = self.mem_k2[_mi](_mx)
                _ms1 = torch.matmul(_mk1, self.mem_e1[_mi].t()) / 8.0
                _ms2 = torch.matmul(_mk2, self.mem_e2[_mi].t()) / 8.0
                _mv1, _mi1 = torch.topk(_ms1, _mem_topk, dim=-1)
                _mv2, _mi2 = torch.topk(_ms2, _mem_topk, dim=-1)
                _msc = (_mv1.unsqueeze(-1) + _mv2.unsqueeze(-2)) \
                    .reshape(_b, _t, _mem_topk * _mem_topk)
                _mw = torch.softmax(_msc, dim=-1)
                _midx = (_mi1.unsqueeze(-1) * _mem_slots + _mi2.unsqueeze(-2)) \
                    .reshape(_b, _t, _mem_topk * _mem_topk)
                _mvals = self.mem_v[_mi][_midx]
                _mo = torch.einsum("bts,btsd->btd", _mw, _mvals)
                _mfo = self.mem_o[_mi](_mo)
                _mg = torch.sigmoid(self.mem_gate[_mi].float())
                hidden = (hidden.float() + _mg * _mfo).to(hidden.dtype)
            # 12-23 CM-35 workspace-tokens：每层末尾「写回」——ws 槽位对全序列做
            # 一次 cross-attention，更新后的 ws 供下一层（及后续轮）读取。
            # decode 步（hidden 只有新 token，shape[1] <= _ws_k）自然跳过。
            if _ws_k > 0 and hidden.dim() == 3 and hidden.shape[1] > _ws_k:
                _wsh = hidden[:, :_ws_k].float()
                _txh = hidden[:, _ws_k:].float()
                _wo = self.ws_attn(_wsh, _txh, _txh, need_weights=False)[0]
                _wg = torch.sigmoid(self.ws_gate.float())
                _wn = _wsh + _wg * _wo
                hidden = torch.cat(
                    [_wn.to(hidden.dtype), hidden[:, _ws_k:]], dim=1)
            # 12-23 CM-36 bottleneck-compress（Perceiver 式信息瓶颈）：
            # 在整步序列的「中间层」之后做一次：序列→k latent（压）→序列（解压写回）。
            # decode 步（hidden 只有新 token）复用 prefill 存下的 latent。
            if _bn_k > 0 and hidden.dim() == 3 and exec_i == _bn_at:
                if hidden.shape[1] > 1:
                    _z = self.bn_latents.to(hidden.dtype).unsqueeze(0) \
                        .expand(hidden.shape[0], -1, -1).float()
                    _hh = hidden.float()
                    _za = self.bn_compress(_z, _hh, _hh, need_weights=False)[0]
                    _z = _z + _za
                    self._bn_zsaved = _z.detach()
                else:
                    _z = getattr(self, "_bn_zsaved", None)
                if _z is not None and _z.shape[0] == hidden.shape[0]:
                    _bg = torch.sigmoid(self.bn_gate.float())
                    _bo = self.bn_expand(hidden.float(), _z, _z,
                                         need_weights=False)[0]
                    hidden = (hidden.float() + _bg * _bo).to(hidden.dtype)
            # 12-25 CM-38 loop-summary-feedback：本轮结束，把全序列 hidden 压成
            # m 个 summary token（只有还有下一轮才压）；decode 步（单 token）
            # 复用 prefill 存下的 summary（`_ls_zsaved`，同 CM-36 做法）。
            if _ls_k > 0 and exec_i in _ls_bounds and hidden.dim() == 3:
                if hidden.shape[1] > 1:
                    _le = self.ls_embed.to(hidden.dtype).unsqueeze(0) \
                        .expand(hidden.shape[0], -1, -1).float()
                    _lh = hidden.float()
                    _la = self.ls_compress(_le, _lh, _lh,
                                           need_weights=False)[0]
                    _ls_z = _le + _la
                    self._ls_zsaved = _ls_z.detach()
                else:
                    _ls_z = getattr(self, "_ls_zsaved", None)
                    if (_ls_z is not None
                            and _ls_z.shape[0] != hidden.shape[0]):
                        _ls_z = None
            # DWA（DenseFormer，2402.02622）：每轮 loop 结束与历史轮输出加权平均
            if use_dwa and (exec_i + 1) % n_phys == 0:
                loop_outs.append(hidden)
                if len(loop_outs) > 1:
                    w = torch.softmax(self.dwa_logits[:len(loop_outs)], dim=0)
                    hidden = sum(w[i] * loop_outs[i]
                                 for i in range(len(loop_outs)))
                    loop_outs[-1] = hidden
            # 12-17：第一轮辅助损失（LayerSkip 式，--aux-first-pass）——第一轮结束
            # 就接 LM head 出 loss，逼第一轮就能出好结果；与 loop-schedule=fixed 配合
            # 给第二轮做功压力（dropout 下模型学会把第二轮做成恒等=忽略第二轮，
            # 实测 convloop 训后 loop2 cos 0.9144→0.9953，见 §9.5 批1）
            if (aux_first_pass and labels is not None
                    and (exec_i + 1) == n_phys):
                _fn = getattr(bb, "embedding_norm", None) or getattr(bb, "norm", None)
                _lg = self.base.lm_head(_fn(hidden))
                aux_loss = self.base.loss_function(logits=_lg, labels=labels,
                                                   vocab_size=base_cfg.vocab_size,
                                                   **kwargs)
            # 12-19 01:05 CM-78：**显式惩罚恒等**——每轮结束记下 final hidden，
            # 训练时加 penalty = β·mean(cos(h_round_i, h_round_{i+1})) → 直接
            # 逼第二轮「不能与第一轮一样」。动机：实测两个消融（rslearnable
            # −24pp / demb −21pp）都是 loop=2 比 loop=1 差 → 问题不在结构而在
            # **目标函数不奖励第二轮做功**（恒等也能降 next-token loss）。
            if (getattr(self.config, "identity_penalty", 0.0) or 0.0) > 0 \
                    and labels is not None and (exec_i + 1) % n_phys == 0:
                _round_end.append(hidden)
            # 12-19 CM-16 early-exit：记第一轮结束 hidden（推理期算置信度用）
            if (getattr(self.config, "early_exit_conf", 0.0) or 0.0) > 0 \
                    and not self.training and (exec_i + 1) % n_phys == 0 \
                    and _r == 0:
                _ee_h1 = hidden
            # 12-19 CM-18：推理期收集每轮 final hidden（做 logits 平均）
            if (_ne_conf > 0 and not self.training
                    and (exec_i + 1) % n_phys == 0):
                _ne_rounds.append(hidden)
            # 12-19 CM-17 mor-lite：记第一轮/最后一轮 hidden
            if _hh_on and (exec_i + 1) % n_phys == 0:
                if _r == 0:
                    _hh_h1 = hidden
                else:
                    _hh_h2 = hidden
        # 12-19 CM-16：按第一轮 logits 置信度早退（token 级）
        _ee_conf = float(os.environ.get(
            "PLANIX_EARLY_EXIT_CONF",
            getattr(self.config, "early_exit_conf", 0.0) or 0.0))
        if _ee_conf > 0 and not self.training and '_ee_h1' in locals() \
                and _ee_h1 is not None and _ee_h1.shape == hidden.shape:
            _fn_ee = getattr(bb, "embedding_norm", None) or getattr(bb, "norm", None)
            _l1 = self.base.lm_head(_fn_ee(_ee_h1.to(hidden.dtype)))
            _conf = torch.softmax(_l1.float(), dim=-1).max(dim=-1).values
            _use2 = (_conf <= _ee_conf).unsqueeze(-1).to(hidden.dtype)
            hidden = _ee_h1.to(hidden.dtype) * (1.0 - _use2) + hidden * _use2
        # 12-19 CM-17 mor-lite：逐 token halt（g = sigmoid(x·w+b)，x=h1/rms）
        if (_hh_on and _hh_h1 is not None and _hh_h2 is not None
                and _hh_h1.shape == _hh_h2.shape):
            _hn = _hh_h1.float().pow(2).mean(-1, keepdim=True).sqrt().clamp_min(1e-6)
            _hx = _hh_h1.float() / _hn
            _hgz = (_hx * self.halt_w.float()).sum(-1, keepdim=True) + self.halt_b.float()
            _hg = torch.sigmoid(_hgz)
            _h1t = _hh_h1.to(hidden.dtype)
            _h2t = _hh_h2.to(hidden.dtype)
            hidden = _hg.to(hidden.dtype) * _h1t + (1.0 - _hg.to(hidden.dtype)) * _h2t
            if labels is not None:
                import torch.nn.functional as _F
                _fn_hh = getattr(bb, "embedding_norm", None) or getattr(bb, "norm", None)
                _lg1 = self.base.lm_head(_fn_hh(_h1t))
                _lg2 = self.base.lm_head(_fn_hh(_h2t))
                _tgt = labels[:, 1:].reshape(-1)
                _n1 = _F.cross_entropy(_lg1[:, :-1].float().reshape(-1, _lg1.size(-1)),
                                       _tgt, reduction="none").view(labels.shape[0], -1)
                _n2 = _F.cross_entropy(_lg2[:, :-1].float().reshape(-1, _lg2.size(-1)),
                                       _tgt, reduction="none").view(labels.shape[0], -1)
                _halt_tgt = (_n2 >= _n1).float()
                _halt_aux = _F.binary_cross_entropy_with_logits(
                    _hgz[:, :-1, 0].float(), _halt_tgt)
        final_norm = getattr(bb, "embedding_norm", None) or getattr(bb, "norm", None)
        hidden = final_norm(hidden)

        # 12-19 CM-18：推理期多轮 logits 平均（隐式自集成）
        if (_ne_conf > 0 and not self.training and len(_ne_rounds) >= 2):
            logits = torch.stack(
                [self.base.lm_head(final_norm(h.to(hidden.dtype)))
                 for h in _ne_rounds], 0).mean(0)
        else:
            logits = self.base.lm_head(hidden)
        loss = None
        if labels is not None:
            loss = self.base.loss_function(logits=logits, labels=labels,
                                           vocab_size=base_cfg.vocab_size, **kwargs)
            if aux_loss is not None:
                loss = loss + aux_weight * aux_loss
            if _halt_aux is not None:
                loss = loss + float(getattr(self.config, "halt_weight", 0.05)) * _halt_aux
            # 12-19 CM-78：恒等惩罚（相邻两轮的 final hidden 余弦 → 越高罚越重）
            _ip = float(getattr(self.config, "identity_penalty", 0.0) or 0.0)
            if _ip > 0 and len(_round_end) >= 2:
                _cs = []
                for _i in range(1, len(_round_end)):
                    _a = _round_end[_i - 1].float()
                    _b = _round_end[_i].float()
                    _c = torch.nn.functional.cosine_similarity(
                        _a.reshape(-1, _a.shape[-1]),
                        _b.reshape(-1, _b.shape[-1]), dim=-1).mean()
                    _cs.append(_c)
                loss = loss + _ip * sum(_cs) / len(_cs)
        return CausalLMOutputWithPast(loss=loss, logits=logits, cache=cache)

    # 12-17 修：**删掉自定义 prepare_inputs_for_generation，改用 GenerationMixin 默认**。
    # 之前的自定义版本没接收 transformers 5.x 的 `next_sequence_length`、也不裁剪
    # input_ids → 第二步把全长序列又追加进已有的 cache（9 token prompt 追加 10）→
    # 位置/长度错乱 → generate 解码与底座在第 3 个 token 就分叉（手动逐步 forward
    # 5 步 max|dlogits|=0 完全一致，只有 generate 路径不一致 → 定位到这里）。
    # 默认实现会做 input_ids[:, -next_sequence_length:] 裁剪并以 `cache` 键传缓存，
    # 与本类 forward 的 cache / past_key_values 双形参兼容。


def load_loop_variant(vdir, dtype=None, base_dir=None):
    """从变体目录统一加载（planix_config.json + base/ + dwa.pt）。

    12-17：`base_dir` 可指到训练产物（planix_train 把 model.base 存到
    <variant>/trained/，权重直接在该目录而非 base/ 子目录）——trained/ 接回评测链路用。
    smoke_test / planix_train / eval_bench / layer_scan 共用；返回 (model, meta)。
    """
    import json as _json
    from pathlib import Path as _P

    import transformers as _tf
    import torch as _t

    vdir = _P(vdir)
    meta = _json.loads((vdir / "planix_config.json").read_text(encoding="utf-8"))
    cls = getattr(_tf, meta["base"])
    bd = _P(base_dir) if base_dir is not None else (vdir / "base")
    # 12-22 长训存档点：PLANIX_CKPT=<步数> 时优先读 <variant>/ckpts/step_XXXXXX/
    import os as _os
    _ck = _os.environ.get("PLANIX_CKPT", "").strip()
    if _ck:
        try:
            _cand = vdir / "ckpts" / f"step_{int(_ck):06d}"
        except ValueError:
            _cand = None
        if _cand is not None and (_cand / "config.json").exists():
            bd = _cand
    model = PlanixLoopForCausalLM.from_base_pretrained(
        cls, str(bd), num_loops=meta["num_loops"],
        loop_range=meta.get("loop_range"), dwa=meta.get("dwa", False),
        kv_share=meta.get("kv_share", False), torch_dtype=dtype,
        plan_mode=meta.get("plan_mode", "full"),
        hetero_counts=meta.get("hetero_counts"),
        loop_input_inject=meta.get("loop_input_inject", False),
        loop_input_inject_mode=meta.get("loop_input_inject_mode", "add"),
        loop_gate=meta.get("loop_gate", False),
        loop_round_pos=meta.get("loop_round_pos", False),
        loop_round_pos_offset=meta.get("loop_round_pos_offset", 0),
        sandwich_norm=meta.get("sandwich_norm", False),
        loop_depth_emb=meta.get("loop_depth_emb", False),
        depth_prior=meta.get("depth_prior", "none"),
        truncate_bp=meta.get("truncate_bp", 0),
        loop_round_scale=meta.get("loop_round_scale", "none"),
        identity_penalty=meta.get("identity_penalty", 0.0),
        loop_token_gate=meta.get("loop_token_gate", False),
        asym_decode_loops=meta.get("asym_decode_loops", 0),
        early_exit_conf=meta.get("early_exit_conf", 0.0),
        noise_ensemble=meta.get("noise_ensemble", 0.0),
        halt_head=meta.get("halt_head", False),
        halt_weight=meta.get("halt_weight", 0.05),
        layer_mask=meta.get("layer_mask", False),
        workspace_tokens=meta.get("workspace_tokens", 0),
        bottleneck_latents=meta.get("bottleneck_latents", 0),
        mla_latent_dim=meta.get("mla_latent_dim", 0),
        loop_summary_tokens=meta.get("loop_summary_tokens", 0),
        fast_weights_rank=meta.get("fast_weights_rank", 0),
        fast_weights_vdim=meta.get("fast_weights_vdim", 64),
        fast_weights_decay=meta.get("fast_weights_decay", 0.95),
        fast_weights_gate_init=meta.get("fast_weights_gate_init", -4.0),
        fast_weights_out_scale=meta.get("fast_weights_out_scale", 1.0),
        memory_slots=meta.get("memory_slots", 0),
        memory_vdim=meta.get("memory_vdim", 64),
        memory_topk=meta.get("memory_topk", 8),
        memory_layers=meta.get("memory_layers", "7,11"),
        pool_embed_stride=meta.get("pool_embed_stride", 0))
    dwa_p = vdir / "dwa.pt"
    if meta.get("dwa") and dwa_p.exists():
        sd = _t.load(dwa_p, map_location="cpu")
        with _t.no_grad():
            model.dwa_logits.copy_(sd["dwa_logits"])
    # 12-18：训练产物里的 loop 壳额外参数（dwa_logits 等）随 trained/ 一起加载
    extra_p = bd / "loop_extra.pt"
    if extra_p.exists():
        sd = _t.load(extra_p, map_location="cpu")
        own = model.state_dict()
        upd = {k: v for k, v in sd.items() if k in own and own[k].shape == v.shape}
        if upd:
            with _t.no_grad():
                for k, v in upd.items():
                    model.state_dict()[k].copy_(v)
            print(f"[planix_loop] 载入 loop 额外参数 {sorted(upd)} ← {extra_p.name}")
    return model, meta
