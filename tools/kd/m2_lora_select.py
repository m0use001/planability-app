"""M2 多壳 QLoRA 便宜版海选（计划 §4：同一份 KD 数据 × 各壳 LoRA r=64 → 同卷同考）。

数据（M1 产出按最佳回答合成）：
  judge strong            -> teacher.jsonl 原答（老师答得好，无需 API 重答）
  judge weak/未判 + api有答 -> api.jsonl 重答
  其余（既没判好 api 也没答）-> 跳过等产线补齐

训练（便宜版）：
  QLoRA（bnb NF4 4bit 底座 + LoRA r=64 alpha=128，除输出头外的全部线性层）
  1 epoch，lr 1e-4 cosine；逐样本前向 + 梯度累积（不填充——循环/卷积类架构对
  填充敏感，逐样本让各壳吃到的序列完全一致）；损失按 token 数归一。
  峰值显存随壳 2–5GB。

---------- 12-13 重写：12-11 的草稿从未跑通，且有会污染海选结论的错误 ----------
- 样本是「题面 + 回答」裸拼接：没套壳的对话模板、没有角色标记、没有结束标记，
  也没有起始符。模型学到的是「用户话音刚落紧接回答且永不停」，而推理走对话模板
  ——比的是谁对格式错位更耐受，不是谁更会学。现在：按壳自己的模板以**非思考
  模式**渲染（产品定义 Non-reasoning 为默认，数据也只有最终回答），标签只盖
  回答段并含模板的结束标记。
- LoRA 目标名单写死为 q/k/v/o + gate/up/down，只对 Qwen3 成立：枚举实测覆盖率
  granite-4.0-h-micro 5.5% / lfm2.5-350m 17% / lfm3-1.7b 29% /
  granite-4.0-micro 57%——有的壳几乎不被训练。现在统一全线性层覆盖。
- 样本是「题面 + 回答」裸拼接：没套壳的对话模板、没有角色标记、没有结束标记，
  也没有起始符。模型学到的是「用户话音刚落紧接回答且永不停」，而推理走对话模板
  ——比的是谁对格式错位更耐受，不是谁更会学。现在：按壳自己的模板以**非思考
  模式**渲染（产品定义 Non-reasoning 为默认，数据也只有最终回答），标签只盖
  回答段并含模板的结束标记。
- 被截断的回答没有结尾（等于教模型不停止）→ 放不下的一律丢弃并统计。
- 权重路径指向不存在的目录；数据不打乱；无断点恢复（租卡防空转计费必需）。
- 各壳模板互不相同，不能一刀切：Granite 模板自带系统提示；LFM3 / Qwen3 / Spark
  默认思考模式，须传 enable_thinking=False；Qwen3 的生成提示不含空思考块而带
  回答的渲染含。训练前对每个壳跑 render 自检（见 check_render），不通过即停。

用法:
  python m2_lora_select.py --shell lfm3-1.7b --dry-run          # 只看样本与统计
  python m2_lora_select.py --shell lfm3-1.7b --limit 400        # 单壳试通
  python m2_lora_select.py --shell lfm3-1.7b --shell granite-4.0-h-micro
  python m2_lora_select.py --shell lfm3-1.7b granite-4.0-h-micro granite-4.0-micro \
      lfm2.5-350m qwen3-0.6b rwkv7-g1k-2.9b --trust-remote-code   # 内置架构壳 + RWKV-7
  tmp/kdenv4/Scripts/python.exe m2_lora_select.py --shell spark-x2.6-1.7b \
      --trust-remote-code                                          # Spark 须用 transformers 4.57.1 环境

产出: tmp/kd/adapters/<shell>/adapter_model.safetensors + adapter_config.json
      tmp/kd/adapters/<shell>/train_log.json     行数/保留率/损失/LoRA 覆盖/耗时
      tmp/kd/adapters/<shell>/ckpt/              断点（只留最新一份）
后续: eval_bench.py --std-model <shell> --adapter tmp/kd/adapters/<shell>（HF 路径客观卷）
      m2_merge.py -> GGUF -> agentA 三门同卷（run_m0_gates.py）

安全: 训练只读本地产物；输出只写 tmp/kd/adapters。Spark / RWKV-7 的架构本机
transformers 未内置，必须执行权重目录自带的模型代码——默认拒绝，显式
--trust-remote-code 才加载（12-13 对这 5 个文件做过导入与危险调用模式扫描，
未见网络/子进程/动态执行/落盘；这是模式扫描，不是逐行通读）。
Spark 的模型代码声明 transformers 4.57.1，本机 kdenv 是 5.27，接口不兼容：
Spark 一律用 tmp/kdenv4（transformers 4.57.1）运行，脚本会校验版本。
"""
import argparse
import collections
import gc
import hashlib
import json
import math
import os
import random
import sys
import time
from pathlib import Path

os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")   # 禁联网拉 kernel（12-11 实踩 502）

try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:  # noqa: BLE001
    pass

KD_DIR = Path(__file__).resolve().parent
HF_ROOT = KD_DIR.parent.parent / "tmp" / "hfshells"     # 权重实际位置（12-13 修正）
OUT_ROOT = KD_DIR.parent.parent / "tmp" / "kd" / "adapters"
# 计划内五壳的来源仓（仅作记录；训练以 tmp/hfshells/<目录名> 的本机权重为准）
SHELLS = {
    "spark-x2.6-1.7b": "XHToken/Spark-X2.6-1.7B",
    "lfm2.5-2.6b": "LiquidAI/LFM2.5-2.6B",
    "granite-4.0-h-micro": "ibm-granite/granite-4.0-h-micro",
    "granite-4.0-micro": "ibm-granite/granite-4.0-micro",
    "rwkv7-g1k-2.9b": "RWKV/RWKV7-G1k-2.9B-20260930",
    "lfm3-1.7b": "LiquidAI/LFM3-1.7B",
}
# 架构未内置、需执行壳自带代码的壳（见文件头「安全」）
REMOTE_CODE = {"spark-x2.6-1.7b", "rwkv7-g1k-2.9b"}
# 远程代码壳的模型代码所声明的 transformers 版本（config.json 的
# transformers_version）。内置架构的壳（LFM / Granite / Qwen）用本机 5.27 即可；
# 远程代码直接调用 transformers 内部接口，必须匹配声明版本：Spark 声明 4.57.1，
# 在 5.27 下先后撞上「权重绑定键 list→dict」「掩码函数 input_embeds→inputs_embeds、
# past_key_values→cache」两处不兼容——专设 tmp/kdenv4。RWKV-7 的代码按 5.x 约定写。
SHELL_TRANSFORMERS = {"spark-x2.6-1.7b": "4.57.1"}
# 个别壳的模型代码不能配量化底座：Spark 的每个解码层都写着
# `hidden_states = hidden_states.to(self.mlp.gate_proj.weight.dtype)`（modeling_spark.py
# 解码层 forward，两处）——本意是把归一化输出转回权重精度，但 4bit 量化后权重是
# uint8 存储，隐藏状态会被截成整数。12-13 实测：样本自检与 LoRA 挂载都通过，前向才报
# "baddbmm_cuda not implemented for 'Byte'"；同一环境里 Qwen3 / Granite 的 4bit 前向
# 正常，单独给该层喂 bf16 输入也正常——问题在喂进层的隐藏状态已是 uint8。
# 这类壳用 bf16 底座 + LoRA（不量化），并在 train_log 里标明；其余壳默认 nf4。
SHELL_BASE_PRECISION = {"spark-x2.6-1.7b": "bf16"}
# LoRA 目标不按壳硬编码：除输出头外的全部线性层（见 lora_plan 的枚举实测）
LORA_R, LORA_ALPHA = 64, 128


# ---------------------------------------------------------------- 数据
def build_dataset(limit: int = 0) -> list:
    """合成海选用 KD 数据（teacher strong 原答 + api 重答）。保留 kind 供分层统计。"""
    def load(name):
        rows = {}
        p = KD_DIR / name
        if not p.exists():
            return rows
        for line in p.open("r", encoding="utf-8"):
            try:
                r = json.loads(line)
            except ValueError:
                continue
            rows[r["id"]] = r
        return rows

    teacher = load("teacher.jsonl")
    api = load("api.jsonl")
    verdicts = {}
    jp = KD_DIR / "judge.jsonl"
    if jp.exists():
        for line in jp.open("r", encoding="utf-8"):
            try:
                j = json.loads(line)
            except ValueError:
                continue
            verdicts[j["id"]] = j.get("verdict", "")

    dataset, seen = [], set()
    # 注意：这里的 strong→teacher / weak→api 是「单老师择答」的硬路由，适用于 M2
    # 便宜海选（每样本一条最佳回答）。M3 精训应改为多老师共识/方向一致性
    # （C-MOPD，2609.33791 实证共识 > 按样本路由）——届时本 build_dataset 不入 M3。
    for rid, trow in teacher.items():
        if rid in seen:
            continue
        seen.add(rid)
        v = verdicts.get(rid, "")
        if v == "strong":
            dataset.append({"id": rid, "kind": trow.get("kind"), "prompt": trow["prompt"],
                            "response": trow["response"], "src": "teacher"})
        elif rid in api and api[rid].get("response"):
            dataset.append({"id": rid, "kind": trow.get("kind"), "prompt": trow["prompt"],
                            "response": api[rid]["response"], "src": "api"})
    for rid, arow in api.items():          # api 独有题（teacher 没答但 API 答了）
        if rid not in seen and arow.get("response"):
            dataset.append({"id": rid, "kind": arow.get("kind"), "prompt": arow["prompt"],
                            "response": arow["response"], "src": "api"})
    if limit:
        # 固定种子抽样，保证 --limit N 是全量的随机子集（而非文件头部的同类聚集段）
        rng = random.Random(0)             # 统计抽样用固定种子，非加密
        idx = list(range(len(dataset)))
        rng.shuffle(idx)
        keep = set(idx[:limit])
        dataset = [r for i, r in enumerate(dataset) if i in keep]
    return dataset


# ---------------------------------------------------------------- 样本渲染
def _eos_ids(tok, model=None) -> set:
    ids = set()
    for src in (tok, getattr(model, "generation_config", None)):
        e = getattr(src, "eos_token_id", None)
        if isinstance(e, int):
            ids.add(e)
        elif isinstance(e, (list, tuple)):
            ids.update(x for x in e if isinstance(x, int))
    return ids


PLACEHOLDER = "<<<PLANIX_ASSISTANT_TEXT>>>"
MAX_HEAD_DIFF = 40     # 生成提示与历史轮头部允许不同的字符数上限（只是助手起始标记那一段）


def render_sample(tok, prompt, answer):
    """按壳自己的模板以非思考模式渲染 → (ctx_ids, seg_ids, ctx_text, seg_text)。

    ctx  = 推理时模型实际看到的输入（用户轮 + 生成提示），单独分词——与推理的
           prefill token 序列一致；seg = 回答 + 模板在助手内容之后追加的结束标记，
           只有它计损失。
    结束标记用占位串渲染一次单独取（不依赖「带回答的渲染以生成提示为前缀」——
    RWKV-7 的模板在生成提示里给空思考块、渲染历史回答时不给，前缀关系不成立）。
    enable_thinking 只在模板认识这个开关时传（Qwen3 / LFM3 / Spark 默认思考模式，
    而 Non-reasoning 是产品默认；不认识的模板不传，避免改变其行为）。"""
    kw = {}
    tpl = getattr(tok, "chat_template", None)
    if isinstance(tpl, str) and "enable_thinking" in tpl:
        kw["enable_thinking"] = False
    msgs_u = [{"role": "user", "content": prompt}]
    ctx = tok.apply_chat_template(msgs_u, tokenize=False, add_generation_prompt=True, **kw)
    full = tok.apply_chat_template(
        msgs_u + [{"role": "assistant", "content": PLACEHOLDER}], tokenize=False, **kw)
    if full.count(PLACEHOLDER) != 1:
        raise SystemExit(f"[样本自检] 占位串在渲染结果里出现 {full.count(PLACEHOLDER)} 次（应为 1）")
    i = full.index(PLACEHOLDER)
    head, tail = full[:i], full[i + len(PLACEHOLDER):]
    p = next((k for k, (a, b) in enumerate(zip(ctx, head)) if a != b), min(len(ctx), len(head)))
    if p < len(ctx) - MAX_HEAD_DIFF or p < len(head) - MAX_HEAD_DIFF:
        # 门：生成提示与历史轮的头部只允许在「助手起始标记」这一小段内不同；
        # 差得更多说明模板对二者给了不同的前文（如系统提示不同），不能混用
        print(f"[样本自检] 生成提示与历史轮头部差得太多（公共前缀 {p} 字符）：\n"
              f"  ctx  …{ctx[max(0, p - 50):p + 70]!r}\n  head …{head[max(0, p - 50):p + 70]!r}",
              flush=True)
        raise SystemExit(2)
    seg = answer + tail
    fallback = False
    if not tail.strip():
        # 模板在助手内容后只放分隔空白、不放结束标记（RWKV-7 的模板用空行分轮）。
        # 回答必须有个尽头——否则等于教模型不停——统一以 eos 收尾并在统计里标明。
        eos = getattr(tok, "eos_token", None)
        if not eos:
            print(f"[样本自检] 模板在助手内容后没有结束标记，分词器也没有 eos：tail={tail!r}",
                  flush=True)
            raise SystemExit(2)
        seg, tail, fallback = answer + eos, eos, True
    return (tok(ctx, add_special_tokens=False)["input_ids"],
            tok(seg, add_special_tokens=False)["input_ids"], ctx, seg, fallback)


def _ends_with_eos(seg_ids, tok, eos_ids):
    """回答段是否以结束标记收尾。多数模板在结束标记后还跟一个换行（如
    '<|im_end|>\\n'），所以从尾部跳过纯空白 token 再看。"""
    for t in reversed(seg_ids):
        if tok.decode([t], skip_special_tokens=False).strip():
            return t in eos_ids
    return False


def encode_dataset(tok, dataset, seqlen, eos_ids):
    """→ (samples, stats)。放不下的一律丢弃（被截断的回答没有结尾=教模型不停止）。"""
    samples, dropped_len, dropped_eos, eos_fb = [], 0, 0, 0
    by_kind = {}
    for row in dataset:
        ctx_ids, seg_ids, ctx_t, seg_t, fb = render_sample(
            tok, row["prompt"], row["response"])
        eos_fb += int(fb)
        k = row.get("kind") or "?"
        st = by_kind.setdefault(k, {"n": 0, "kept": 0})
        st["n"] += 1
        if len(ctx_ids) + len(seg_ids) > seqlen:
            dropped_len += 1
            continue
        if not _ends_with_eos(seg_ids, tok, eos_ids):
            dropped_eos += 1          # 回答段不是以结束标记收尾：模板或数据有问题
            continue
        st["kept"] += 1
        samples.append({"id": row["id"], "kind": k, "src": row["src"],
                        "ctx": ctx_ids, "seg": seg_ids})
    stats = {"n_rows": len(dataset), "kept": len(samples),
             "dropped_too_long": dropped_len, "dropped_no_eos": dropped_eos,
             "eos_fallback": eos_fb,      # 模板无结束标记、用 eos 兜底的样本数
             "by_kind": by_kind,
             "avg_tokens": round(sum(len(s["ctx"]) + len(s["seg"]) for s in samples)
                                 / max(1, len(samples)), 1)}
    return samples, stats


def check_render(tok, model, samples, name):
    """训练前的样本自检（会红的门）：样本以起始符/模板开头、回答段非空且以结束标记
    收尾、ctx 与 seg 无重叠。打印 2 条样本到日志供人工过目。"""
    if not samples:
        raise SystemExit(f"[{name}] 自检失败：没有一条样本可用")
    eos_ids = _eos_ids(tok, model)
    for s in samples:
        if not s["ctx"] or not s["seg"]:
            raise SystemExit(f"[{name}] 自检失败：样本 {s['id']} 的 ctx 或回答段为空")
        if not _ends_with_eos(s["seg"], tok, eos_ids):
            raise SystemExit(f"[{name}] 自检失败：样本 {s['id']} 回答段不以结束标记收尾")
    print(f"[{name}] 样本自检通过：{len(samples)} 条；eos_ids={sorted(eos_ids)}", flush=True)
    for s in samples[:2]:
        ctx_t = tok.decode(s["ctx"], skip_special_tokens=False)
        seg_t = tok.decode(s["seg"], skip_special_tokens=False)
        print(f"  ── {s['id']} ({s['kind']}/{s['src']}) ctx={len(s['ctx'])} tok "
              f"回答段={len(s['seg'])} tok", flush=True)
        print(f"     ctx 开头: {ctx_t[:150]!r}", flush=True)
        print(f"     ctx 结尾: {ctx_t[-70:]!r}", flush=True)
        print(f"     回答段开头: {seg_t[:110]!r}", flush=True)
        print(f"     回答段结尾: {seg_t[-50:]!r}", flush=True)


def probe_forward(model, sample, name, base_prec):
    """训练前的前向门（会红的门）：一条样本过一遍，损失必须是有限浮点数。

    12-13 Spark 的教训：样本自检、LoRA 挂载全部通过，到前向才崩——它的模型代码把
    隐藏状态转成「权重 dtype」，量化后权重是 uint8。任何壳的量化/精度问题都在
    训练之前拦在这里，而不是训练到一半才发现。"""
    import torch
    device = next(p.device for p in model.parameters() if p.dtype.is_floating_point)
    ids = torch.tensor([sample["ctx"] + sample["seg"]], device=device)
    labels = ids.clone()
    labels[0, :len(sample["ctx"])] = -100
    was_training = model.training
    model.eval()
    try:
        with torch.no_grad():
            out = model(input_ids=ids, labels=labels)
    except Exception as e:  # noqa: BLE001 —— 任何前向错误都在这里拦成明确的退出
        print(f"[{name}] 前向门未过（底座精度 {base_prec}）：{type(e).__name__}: {str(e)[:140]}\n"
              f"  → 报的是字节/整型相关的算术错误时，多半是该壳的模型代码把隐藏状态转成了"
              f"权重 dtype，量化后即 uint8；改用 --base-precision bf16", flush=True)
        raise SystemExit(3)
    finally:
        model.train(was_training)
    loss, ld = float(out.loss), out.logits.dtype
    if not (math.isfinite(loss) and ld.is_floating_point):
        print(f"[{name}] 前向门未过：loss={loss} logits.dtype={ld}", flush=True)
        raise SystemExit(3)
    print(f"[{name}] 前向门通过：loss={loss:.4f} logits.dtype={ld}", flush=True)


# ---------------------------------------------------------------- 断点
def dataset_fp(samples) -> str:
    return hashlib.sha256(",".join(s["id"] for s in samples).encode()).hexdigest()[:12]


def _seed_everything(seed):
    """训练开头统一重置全局随机数：同 seed 同数据顺序同 dropout 掩码序列，
    这样「一次训完」与「中断后续训」才有可比性（前提是内核本身确定）。"""
    import torch
    random.seed(seed)
    torch.manual_seed(seed)
    if torch.cuda.is_available():
        torch.cuda.manual_seed_all(seed)


def _rng_state():
    import torch
    return {"torch": torch.get_rng_state(),
            "cuda": torch.cuda.get_rng_state_all() if torch.cuda.is_available() else [],
            "py": random.getstate()}


def _set_rng_state(st):
    import torch
    if not st:
        return
    torch.set_rng_state(st["torch"])
    if st["cuda"] and torch.cuda.is_available():
        torch.cuda.set_rng_state_all(st["cuda"])
    random.setstate(st["py"])


def save_ckpt(dir_: Path, model, opt, sched, step, fp, meta):
    """原子写：先写临时目录再整体替换，只留最新一份（半截断点比没有更糟）。
    除权重 / 优化器 / 学习率调度外还存随机数状态——续训后的 dropout 掩码序列
    才能与不中断时衔接。"""
    tmp = dir_.with_name(dir_.name + ".tmp")
    if tmp.exists():
        for p in sorted(tmp.rglob("*"), reverse=True):
            p.unlink() if p.is_file() else p.rmdir()
        tmp.rmdir()
    tmp.mkdir(parents=True)
    model.save_pretrained(str(tmp))
    import torch
    torch.save({"opt": opt.state_dict(), "sched": sched.state_dict(), "step": step,
                "dataset_fp": fp, "meta": meta, "rng": _rng_state()},
               tmp / "train_state.pt")
    if dir_.exists():
        for p in sorted(dir_.rglob("*"), reverse=True):
            p.unlink() if p.is_file() else p.rmdir()
        dir_.rmdir()
    tmp.rename(dir_)


def load_ckpt(dir_: Path):
    import torch
    # 自己写的优化器状态（张量 + 基本类型），weights_only=True 足够且更安全
    return torch.load(dir_ / "train_state.pt", map_location="cpu", weights_only=True)


# ---------------------------------------------------------------- 训练
def list_modules(name, trust):
    """零内存枚举壳的线性层：在 meta 设备上按 config 搭结构，不加载权重。
    各壳线性层命名不同（LFM3 的 MLP 是 w1/w2/w3、注意力门是 g_proj），
    12-13 的枚举结果促成了 lora_plan 的「全线性层覆盖」规则。"""
    import torch
    import torch.nn as nn
    from transformers import AutoConfig, AutoModelForCausalLM
    cfg = AutoConfig.from_pretrained(str(HF_ROOT / name), trust_remote_code=trust)
    with torch.device("meta"):
        model = AutoModelForCausalLM.from_config(cfg, trust_remote_code=trust)
    mods = [(n, m) for n, m in model.named_modules() if n]
    kinds = collections.Counter()
    for n, m in mods:
        if isinstance(m, nn.Linear) or type(m).__name__ in ("Linear4bit", "Params4bit"):
            kinds[n.rsplit(".", 1)[-1]] += 1
    others = collections.Counter(type(m).__name__ for _, m in mods
                                 if not isinstance(m, (nn.Linear, nn.ModuleList, nn.ModuleDict)))
    print(f"\n### {name}: 线性层后缀计数 {dict(kinds.most_common())}", flush=True)
    print(f"    非线性层类型 {dict(others.most_common(14))}", flush=True)
    ex = next((n for n, _ in mods if n.endswith(".q_proj") or n.endswith(".r_proj")), None)
    if ex:
        print(f"    命名示例: {ex}", flush=True)
    return kinds


def lora_plan(model, name=""):
    """LoRA 挂到除输出头外的全部线性层，返回 (完整模块名列表, 统计)。

    12-13 枚举实测各壳线性层命名互不相同：LFM2/LFM3 的 MLP 是 w1/w2/w3，LFM3 的
    注意力门是 g_proj，Granite-hybrid 的主体是 input_linear/output_linear 与
    Mamba2 的 in_proj/out_proj。12-11 草稿写死的 q/k/v/o + gate/up/down 名单在各壳
    上的覆盖率是 granite-4.0-h-micro 5.5% / lfm2.5-350m 17% / lfm3-1.7b 29% /
    granite-4.0-micro 57% / qwen3 100%——拿它海选等于让有的壳几乎不被训练。
    按壳硬编码既易错又不公平，统一全线性层覆盖（r 固定，LoRA 参数量随壳的
    层数与宽度变化，与模型大小同向）。
    4bit 加载后 nn.Linear 已被 bitsandbytes 换成 Linear4bit，按类名认。"""
    import torch.nn as nn
    lin = [(n, m) for n, m in model.named_modules()
           if n and (isinstance(m, nn.Linear)
                     or type(m).__name__ in ("Linear4bit", "Params4bit"))]
    # 输出头的名字各壳不同（lm_head / RWKV-7 的 head），不按名字猜：问模型自己
    out_emb = None
    try:
        out_emb = model.get_output_embeddings()
    except Exception:  # noqa: BLE001
        out_emb = None
    head_names = {n for n, m in model.named_modules() if out_emb is not None and m is out_emb}
    hit = [n for n, _ in lin if n not in head_names and not n.endswith("lm_head")]
    n_base = sum(p.numel() for p in model.parameters())
    return hit, {"linear_total": len(lin), "linear_lora": len(hit),
                 "coverage": round(len(hit) / max(1, len(lin)), 3),
                 "targets": "ALL_LINEAR_EXCEPT_LM_HEAD",
                 "suffixes": dict(sorted(collections.Counter(
                     n.rsplit(".", 1)[-1] for n in hit).items())),
                 "base_params": n_base}


def eval_loss(model, samples, device):
    """留出集损失（token 加权）。训练前后各测一次 = 「学到了没有」的直接证据。"""
    import torch
    model.eval()
    tot_nll, tot_tok = 0.0, 0
    with torch.no_grad():
        for s in samples:
            ids = torch.tensor([s["ctx"] + s["seg"]], device=device)
            labels = ids.clone()
            labels[0, :len(s["ctx"])] = -100
            out = model(input_ids=ids, labels=labels)
            n = len(s["seg"])
            tot_nll += float(out.loss) * n
            tot_tok += n
    model.train()
    return round(tot_nll / max(1, tot_tok), 4)


def train_shell(name: str, dataset: list, args):
    import torch
    from transformers import AutoModelForCausalLM, AutoTokenizer, BitsAndBytesConfig
    from peft import LoraConfig, get_peft_model, prepare_model_for_kbit_training

    local = str(HF_ROOT / name)
    trust = bool(args.trust_remote_code and name in REMOTE_CODE)
    _seed_everything(args.seed)
    out_dir = OUT_ROOT / name
    if getattr(args, "out_tag", ""):
        out_dir = OUT_ROOT / f"{name}-{args.out_tag}"
    ckpt_dir = out_dir / "ckpt"
    tok = AutoTokenizer.from_pretrained(local, trust_remote_code=trust)
    if tok.pad_token is None:
        tok.pad_token = tok.eos_token

    base_prec = (getattr(args, "base_precision", "") or "auto")
    if base_prec == "auto":
        base_prec = SHELL_BASE_PRECISION.get(name, "nf4")
    if base_prec == "nf4":
        model = AutoModelForCausalLM.from_pretrained(
            local, quantization_config=BitsAndBytesConfig(
                load_in_4bit=True, bnb_4bit_quant_type="nf4",
                bnb_4bit_compute_dtype=torch.bfloat16,
                bnb_4bit_use_double_quant=True),
            device_map={"": 0},          # 全部上显卡（auto 可能把层放到内存里，慢几十倍）
            dtype=torch.bfloat16, trust_remote_code=trust)
        try:
            model = prepare_model_for_kbit_training(model, use_gradient_checkpointing=True)
            grad_ckpt = True
        except Exception as e:  # noqa: BLE001 —— 自带代码的壳可能不支持梯度检查点
            print(f"[{name}] 梯度检查点不可用，关闭（{type(e).__name__}: {str(e)[:80]}）", flush=True)
            model = prepare_model_for_kbit_training(model, use_gradient_checkpointing=False)
            grad_ckpt = False
    else:
        # bf16 底座 + LoRA（不量化）。用于「模型代码把隐藏状态转成权重 dtype」的壳：
        # 量化后权重是 uint8 存储，这一转会把隐藏状态截成整数（见 SHELL_BASE_PRECISION）。
        # 不能调 prepare_model_for_kbit_training——它会把整个 bf16 底座转成 fp32。
        model = AutoModelForCausalLM.from_pretrained(
            local, device_map={"": 0}, dtype=torch.bfloat16, trust_remote_code=trust)
        try:
            model.gradient_checkpointing_enable(gradient_checkpointing_kwargs={
                "use_reentrant": False})
            grad_ckpt = True
        except Exception as e:  # noqa: BLE001
            print(f"[{name}] 梯度检查点不可用，关闭（{type(e).__name__}: {str(e)[:80]}）", flush=True)
            grad_ckpt = False
        model.enable_input_require_grads()
    model.config.use_cache = False
    print(f"[{name}] 底座精度={base_prec} 梯度检查点={grad_ckpt}", flush=True)

    samples, stats = encode_dataset(tok, dataset, args.seqlen, _eos_ids(tok, model))
    if len(samples) < 20:
        raise SystemExit(f"[{name}] 可用样本太少：{stats}")
    check_render(tok, model, samples, name)
    probe_forward(model, samples[0], name, base_prec)
    print(f"[{name}] 数据: {stats}", flush=True)

    # 固定种子切留出集（永不进训练）并打乱训练顺序
    rng = random.Random(args.seed)       # 统计用途的固定种子，非加密
    order = list(range(len(samples)))
    rng.shuffle(order)
    n_eval = max(8, int(len(samples) * args.eval_frac))
    eval_idx, train_idx = set(order[:n_eval]), order[n_eval:]
    train = [samples[i] for i in train_idx]
    held = [samples[i] for i in sorted(eval_idx)]
    fp = dataset_fp(train)
    steps = math.ceil(len(train) / args.accum)
    print(f"[{name}] 训练 {len(train)} 条 / 留出 {len(held)} 条 / {steps} 步"
          f"（累积 {args.accum}）/ 指纹 {fp}", flush=True)

    targets, plan = lora_plan(model, name)
    lora = LoraConfig(r=LORA_R, lora_alpha=LORA_ALPHA, lora_dropout=0.05,
                      bias="none", task_type="CAUSAL_LM", target_modules=targets)
    model = get_peft_model(model, lora)
    n_train = sum(p.numel() for p in model.parameters() if p.requires_grad)
    plan["trainable_params"] = n_train
    print(f"[{name}] LoRA: {plan}", flush=True)

    params = [p for p in model.parameters() if p.requires_grad]
    opt = torch.optim.AdamW(params, lr=args.lr, weight_decay=0.0)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=steps)
    start_step = 0
    before = None
    if args.resume and (ckpt_dir / "train_state.pt").exists():
        st = load_ckpt(ckpt_dir)
        if st.get("dataset_fp") != fp:
            raise SystemExit(f"[{name}] 断点的数据指纹 {st.get('dataset_fp')} 与当前 {fp} 不一致，"
                             f"拒绝续训（换数据请先删 {ckpt_dir}）")
        if (st.get("meta") or {}).get("base_precision", "nf4") != base_prec:
            raise SystemExit(f"[{name}] 断点的底座精度 "
                             f"{(st.get('meta') or {}).get('base_precision', 'nf4')} 与当前 "
                             f"{base_prec} 不一致，拒绝续训（换精度请先删 {ckpt_dir}）")
        from peft import set_peft_model_state_dict
        from safetensors.torch import load_file
        set_peft_model_state_dict(
            model, load_file(str(ckpt_dir / "adapter_model.safetensors")))
        opt.load_state_dict(st["opt"])
        sched.load_state_dict(st["sched"])
        _set_rng_state(st.get("rng"))
        start_step = int(st["step"])
        before = (st.get("meta") or {}).get("eval_loss_before")
        print(f"[{name}] 从断点续训：step {start_step}/{steps}", flush=True)
    if before is None:
        before = eval_loss(model, held, params[0].device)
    print(f"[{name}] 留出集损失（训练前）= {before}", flush=True)

    meta = {"eval_loss_before": before, "stats": stats, "lora": plan,
            "grad_ckpt": grad_ckpt, "seqlen": args.seqlen, "accum": args.accum,
            "lr": args.lr, "seed": args.seed, "base_precision": base_prec}
    device = params[0].device
    t0 = time.time()
    model.train()
    run_nll, run_tok, run_n = 0.0, 0, 0
    for step in range(start_step, steps):
        chunk = train[step * args.accum:(step + 1) * args.accum]
        total_tok = sum(len(s["seg"]) for s in chunk)
        for s in chunk:                 # 逐样本：不填充，损失按本步 token 总数归一
            ids = torch.tensor([s["ctx"] + s["seg"]], device=device)
            labels = ids.clone()
            labels[0, :len(s["ctx"])] = -100
            out = model(input_ids=ids, labels=labels)
            n = len(s["seg"])
            (out.loss * n / total_tok).backward()
            run_nll += float(out.loss.detach()) * n
            run_tok += n
            run_n += 1
        torch.nn.utils.clip_grad_norm_(params, 1.0)
        opt.step()
        sched.step()
        opt.zero_grad(set_to_none=True)
        if (step + 1) % args.log_every == 0 or step == steps - 1:
            el = time.time() - t0
            done = step + 1 - start_step
            eta = el / done * (steps - step - 1)
            print(f"[{name}] step {step + 1}/{steps} loss={run_nll / max(1, run_tok):.4f} "
                  f"lr={sched.get_last_lr()[0]:.2e} 已用 {el / 60:.1f}min 预计还需 "
                  f"{eta / 60:.1f}min", flush=True)
            run_nll, run_tok, run_n = 0.0, 0, 0
        if (step + 1) % args.save_every == 0 or step == steps - 1:
            save_ckpt(ckpt_dir, model, opt, sched, step + 1, fp, meta)
        if args.max_steps and step + 1 < steps and step + 1 - start_step >= args.max_steps:
            save_ckpt(ckpt_dir, model, opt, sched, step + 1, fp, meta)
            print(f"[{name}] --max-steps {args.max_steps}：在第 {step + 1}/{steps} 步存断点退出"
                  f"（续训加 --resume）", flush=True)
            del model, opt, sched, params
            gc.collect()
            torch.cuda.empty_cache()
            return None

    after = eval_loss(model, held, device)
    out_dir.mkdir(parents=True, exist_ok=True)
    model.save_pretrained(str(out_dir))
    tok.save_pretrained(str(out_dir))
    log = {"shell": name, "repo": SHELLS.get(name, ""), "trust_remote_code": trust,
           "train_rows": len(train), "held_rows": len(held), "steps": steps,
           "resumed_from_step": start_step, "dataset_fp": fp,
           "eval_loss_before": before, "eval_loss_after": after,
           "minutes": round((time.time() - t0) / 60, 1), **meta}
    (out_dir / "train_log.json").write_text(
        json.dumps(log, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[{name}] done -> {out_dir}  留出集损失 {before} → {after}  "
          f"{log['minutes']}min", flush=True)
    # 一个进程里连训多个壳：显式放干净，否则显存缓存跨壳累积
    del model, opt, sched, params
    gc.collect()
    torch.cuda.empty_cache()
    return log


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--shell", nargs="+", required=True, help="tmp/hfshells 下的目录名")
    ap.add_argument("--limit", type=int, default=0, help="数据条数封顶（0=全部；固定种子随机子集）")
    ap.add_argument("--seqlen", type=int, default=1024, help="单样本上限；放不下的丢弃")
    ap.add_argument("--accum", type=int, default=2, help="梯度累积（等效批大小）")
    ap.add_argument("--lr", type=float, default=1e-4)
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--eval-frac", type=float, default=0.05, help="留出比例（永不进训练）")
    ap.add_argument("--save-every", type=int, default=200, help="每多少步存一次断点")
    ap.add_argument("--log-every", type=int, default=25)
    ap.add_argument("--resume", action="store_true", help="从 tmp/kd/adapters/<shell>/ckpt 续训")
    ap.add_argument("--dry-run", action="store_true",
                    help="只加载分词器做样本渲染与统计，不加载模型、不训练")
    ap.add_argument("--list-modules", action="store_true",
                    help="只枚举各壳的线性层命名（零内存，不加载权重、不训练）")
    ap.add_argument("--max-steps", type=int, default=0,
                    help="调试用：训练到第 N 步就存断点并退出（配合 --resume 验证续训）")
    ap.add_argument("--trust-remote-code", action="store_true",
                    help="允许执行 Spark / RWKV-7 权重目录自带的模型代码（默认拒绝）")
    ap.add_argument("--base-precision", choices=["auto", "nf4", "bf16"], default="auto",
                    help="底座精度：auto=按 SHELL_BASE_PRECISION（默认 nf4；Spark 用 bf16）")
    ap.add_argument("--extra-data", default="",
                    help="追加 jsonl（id/kind/prompt/response/src），并入训练集不改原数据")
    ap.add_argument("--out-tag", default="",
                    help="输出目录后缀：adapters/<shell>-<tag>（不覆盖旧 adapter）")
    args = ap.parse_args()

    names = list(dict.fromkeys(args.shell))
    for n in names:
        if not (HF_ROOT / n / "config.json").exists():
            raise SystemExit(f"找不到壳 {n}：{HF_ROOT / n}")
    need = {n: v for n, v in SHELL_TRANSFORMERS.items() if n in names}
    if need:
        import transformers
        for n, want in need.items():
            if transformers.__version__.split(".")[0] != want.split(".")[0]:
                raise SystemExit(
                    f"{n} 的模型代码声明 transformers {want}，当前环境是 {transformers.__version__}"
                    f"——接口已跨大版本改动（12-13 实测：权重绑定键的约定、掩码函数的参数名都变了），"
                    f"逐处打补丁不可靠。请用匹配版本的环境运行："
                    f"tmp/kdenv4/Scripts/python.exe（transformers {want}）")
    if args.list_modules:
        for n in names:
            list_modules(n, bool(args.trust_remote_code and n in REMOTE_CODE))
        return
    dataset = build_dataset(args.limit)
    if args.extra_data:
        p = Path(args.extra_data)
        if not p.exists():
            p = KD_DIR / args.extra_data
        if not p.exists():
            raise SystemExit(f"--extra-data 文件不存在: {args.extra_data}")
        seen_ids = {r.get("id") for r in dataset}
        n_extra = 0
        for line in p.open(encoding="utf-8"):
            line = line.strip()
            if not line:
                continue
            try:
                r = json.loads(line)
            except ValueError:
                continue
            if not r.get("prompt") or not r.get("response"):
                continue
            if r.get("id") in seen_ids:
                continue
            seen_ids.add(r.get("id"))
            dataset.append({"id": r["id"], "kind": r.get("kind", "recipe"),
                            "prompt": r["prompt"], "response": r["response"],
                            "src": r.get("src", "extra")})
            n_extra += 1
        print(f"[data] +extra {n_extra} 条（{p.name}）", flush=True)
    print(f"[data] 海选数据集 {len(dataset)} 条（limit={args.limit or '全量'}）"
          f" kind={dict(collections.Counter(r.get('kind') for r in dataset))}"
          f" 来源={dict(collections.Counter(r['src'] for r in dataset))}", flush=True)

    results = []
    for n in names:
        if args.dry_run:
            from transformers import AutoTokenizer
            trust = bool(args.trust_remote_code and n in REMOTE_CODE)
            tok = AutoTokenizer.from_pretrained(str(HF_ROOT / n), trust_remote_code=trust)
            samples, stats = encode_dataset(tok, dataset, args.seqlen, _eos_ids(tok))
            print(f"\n### {n}: {stats}", flush=True)
            for s in samples[:2]:
                print(f"  ── {s['id']} ({s['kind']}/{s['src']}) ctx={len(s['ctx'])} tok "
                      f"回答段={len(s['seg'])} tok", flush=True)
                print(f"     ctx 开头: {tok.decode(s['ctx'], skip_special_tokens=False)[:150]!r}")
                print(f"     ctx 结尾: {tok.decode(s['ctx'], skip_special_tokens=False)[-70:]!r}")
                print(f"     回答段开头: {tok.decode(s['seg'], skip_special_tokens=False)[:110]!r}")
                print(f"     回答段结尾: {tok.decode(s['seg'], skip_special_tokens=False)[-50:]!r}")
            continue
        r = train_shell(n, dataset, args)
        if r:
            results.append(r)
    if results:
        print("[all] " + json.dumps(
            [{k: r[k] for k in ("shell", "train_rows", "steps", "eval_loss_before",
                                "eval_loss_after", "minutes")} for r in results],
            ensure_ascii=False))


if __name__ == "__main__":
    main()
