"""Planix-Lab 迷你继续预训练：loop dropout 把档位学进权重（12-10 分布偏移对策）。

数据：tmp/kd/public_corpus.jsonl（334 万条 OpenAI messages 格式）——取 content 拼纯文本，
      序列打包到 seqlen（continue-pretrain 语义，不加 chat 模板）。
模型：build_variants 产出的 loop 变体（tmp/planixlab/<variant>/base + planix_config.json）。
训练：全参 bf16 + gradient checkpointing + 每步随机 loop ∈ {1, N}（loop dropout）
      → 同一套权重在普通/ultra 两档都被训练，推理改 config.num_loops 即切档。
显存：350M 变体 ~3GB，与老师线服务(3.8GB)可共存但会互拖——大批量建议等老师线跑完。

用法:
  python planix_train.py --variant convloop --steps 2000 --bs 4 --seqlen 1024
产出: tmp/planixlab/<variant>/trained/（训练后完整权重+config）
      训练日志行打印 loss/step（无第三方日志依赖）
"""
import os

# 12-18 15:55 事故：宿舍停电 → 外部散热器断电 → 笔记本过热自动关机 →
# 训练进程被硬杀。故训练侧自带**温度熔断**：自己先察觉、存盘、优雅退出。
import subprocess  # noqa: E402

# transformers 5.x 加载时默认联网拉优化 kernel（hf.co 本机不可达，12-11 实踩 502）——
# 本地权重已齐全，全离线加载
os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")   # 禁 liger-kernels 联网/缓存校验（12-11 实踩 502+digest 崩）

import argparse
import json
import math
import random
import re
import sys
import time
from pathlib import Path

import torch

try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass

sys.path.insert(0, str(Path(__file__).resolve().parent))
from planix_loop import PlanixLoopForCausalLM  # noqa: E402

KD = Path(r"D:\◆\Planability\tools\kd")
TMP = Path(r"D:\◆\Planability\tmp\kd")   # public_corpus 在这里（13.73GB）
LAB = Path(r"D:\◆\Planability\tmp\planixlab")
# 12-13 留出区硬闸：语料按来源分块存放，eval_bench 把**每个来源块的后 20%** 当
# PPL 留出集。训练取数伸进任何来源的后 20%，PPL 就不再是留出集——这里直接拒。
TRAIN_SOURCE_CAP = 0.8


def source_rows():
    """各来源总行数 {source: rows}。优先读 eval_bench.ppl_picks 建的索引；没有就
    现扫（逐行取 source，约 20 秒）。"""
    idx = TMP / "ppl_index.json"
    if idx.exists():
        try:
            c = json.loads(idx.read_text(encoding="utf-8"))
            rows = c.get("layout_rows") or {}
            st = (TMP / "public_corpus.jsonl").stat()
            if rows and c.get("size") == st.st_size and c.get("mtime") == int(st.st_mtime):
                return rows
        except (ValueError, KeyError, TypeError, OSError):
            pass
    rows, src = {}, re.compile(rb'"source"\s*:\s*"([^"]{1,120})"')
    with (TMP / "public_corpus.jsonl").open("rb") as f:
        for line in f:
            m = src.search(line[:300])
            k = m.group(1).decode("utf-8", "replace") if m else "<unknown>"
            rows[k] = rows.get(k, 0) + 1
    return rows


def check_train_range(scanned, budget=None):
    """纯函数闸：scanned = {source: 本次顺序读到的行数}。任一来源读进其后 20% 即拒。
    返回越界列表 [(source, 读到行数, 该来源总行数, 上限)]，空=通过。
    来源不在预算表里时 fail-closed（总行数记 None）：不知道有多少行就无从判断
    是否伸进留出区，拒绝并提示重建索引。"""
    budget = budget or source_rows()
    bad = []
    for src, n in scanned.items():
        if not budget.get(src):
            bad.append((src, n, None, None))
            continue
        total = int(budget[src])
        if n > int(total * TRAIN_SOURCE_CAP):
            bad.append((src, n, total, int(total * TRAIN_SOURCE_CAP)))
    return bad


def load_texts(limit_docs: int, skip_docs: int = 0, as_messages: bool = False):
    """从 public_corpus 抽纯文本（assistant+user content 拼接）。

    12-13：加留出区硬闸——读到哪里都按来源计数，伸进任一来源的后 20% 直接拒。

    12-18 19:05：**加 as_messages 模式**——根因级修复。
    public_corpus.jsonl 本来是 **messages 格式**（带 role 的多轮对话），
    而旧实现把每条消息的 content **拼成纯文本** → **对话/指令结构被整个丢掉**
    → 模型只学会「连续文本续写」→ 指令能力灾难性遗忘
    （实测：底座 std-lfm2.5-350m 未训 IFEval 72.7%，用同一配方续训 2000 步
      后 IFEval 3.0% / MMLU 0/100 —— **与循环结构无关**，纯训练配方的锅）。
    as_messages=True → 保留原始 messages，交 pack_sequences 用 **chat template**
    渲染成带角色标记的序列。
    """
    texts = []
    scanned = {}
    p = TMP / "public_corpus.jsonl"
    with p.open("r", encoding="utf-8") as f:
        for i, line in enumerate(f):
            try:
                row = json.loads(line)
            except ValueError:
                continue
            src = row.get("source") or "<unknown>"
            scanned[src] = scanned.get(src, 0) + 1
            if i < skip_docs:
                continue
            if len(texts) >= limit_docs:
                break
            if as_messages:
                msgs = []
                for m in row.get("messages") or []:
                    c = m.get("content")
                    r = m.get("role")
                    if isinstance(c, str) and c.strip() and r:
                        msgs.append({"role": r, "content": c})
                if msgs:
                    texts.append(msgs)
            else:
                parts = []
                for m in row.get("messages") or []:
                    c = m.get("content")
                    if isinstance(c, str) and c.strip():
                        parts.append(c)
                if parts:
                    texts.append("\n".join(parts))
    bad = check_train_range(scanned)
    if bad:
        raise SystemExit(
            "[留出区闸] 训练取数被拒（PPL 留出集 = 每个来源块的后 20%）：\n  "
            + "\n  ".join(
                f"{s}: 读到第 {n} 行，但该来源不在行数预算里——索引可能过期，"
                f"先跑 eval_bench.ppl_picks 重建 tmp/kd/ppl_index.json"
                if t is None else
                f"{s}: 读到第 {n} 行 > 上限 {cap}（该来源共 {t} 行）"
                for s, n, t, cap in bad)
            + "\n训练数据碰过留出区，PPL 就不再是留出指标。减小 --docs/--skip，"
              "或显式说明并重建设计（eval_bench.PPL_TAIL_DEFAULT）。")
    return texts


def load_corpus_file(path: str, limit_docs: int = 0, as_messages: bool = False):
    """12-20：读「预混合语料」（build_mix_corpus.py 产出的 mix_*.jsonl）。

    与 load_texts 的区别：不做「按文件顺序前 N 行」取数、不要留出区闸
    （混合语料只从各来源头部 80% 构建，留出区从未碰过）；limit_docs=0 全读。
    """
    texts = []
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            if limit_docs and len(texts) >= limit_docs:
                break
            try:
                row = json.loads(line)
            except ValueError:
                continue
            msgs = row.get("messages") or []
            if as_messages:
                mm = [{"role": m.get("role"), "content": m.get("content")}
                      for m in msgs
                      if m.get("role") in ("system", "user", "assistant", "tool")
                      and isinstance(m.get("content"), str) and m["content"].strip()]
                if mm:
                    texts.append(mm)
            else:
                parts = [str(m.get("content")) for m in msgs
                         if isinstance(m.get("content"), str) and m["content"].strip()]
                if parts:
                    texts.append("\n".join(parts))
    return texts


def pack_sequences(tok, texts, seqlen: int, as_messages: bool = False):
    """把文本（或 messages）打包成 (N, seqlen) 的 long 张量。

    12-18：改成分块转 tensor 再 cat —— 原实现把 29 万条序列全存成 Python int
    list（每 int 28B → 峰值 ~4.2GB），训练进程内存压力一大就引发页文件抖动。
    现在常驻内存只有张量本身（40k docs ≈ 1.2GB）。

    12-18 19:05：as_messages=True → 用 **chat template** 渲染，保留角色结构
    （根因级修复：纯文本拼接会丢掉全部对话/指令格式 → 指令能力灾难性遗忘）。
    """
    chunks, buf = [], []

    def _flush(force=False):
        nonlocal buf
        if not buf:
            return
        n = len(buf) // seqlen
        if n == 0 and not force:
            return
        take = n * seqlen
        if n:
            chunks.append(torch.tensor(buf[:take], dtype=torch.long).view(-1, seqlen))
        buf = buf[take:]

    for t in texts:
        if as_messages:
            try:
                s = tok.apply_chat_template(t, tokenize=False,
                                            add_generation_prompt=False)
            except Exception:  # noqa: BLE001
                # 无 chat template 或渲染失败 → 退回纯文本（宁可弱一点也别报错）
                s = "\n".join(str(m.get("content", "")) for m in t)
        else:
            s = t
        ids = tok(s, add_special_tokens=False)["input_ids"]
        buf.extend(ids)
        while len(buf) >= seqlen * 4096:   # 每 ~4096 条转一次 tensor，控住峰值
            _flush()
    if len(buf) > seqlen // 2:
        buf = buf + [tok.eos_token_id] * (seqlen - len(buf))
    _flush(force=True)
    if not chunks:
        return torch.zeros((0, seqlen), dtype=torch.long)
    return torch.cat(chunks, dim=0)


def _gpu_temp_c():
    """当前 GPU 温度（℃）；读不到返回 None。"""
    try:
        r = subprocess.run(["nvidia-smi", "--query-gpu=temperature.gpu",
                            "--format=csv,noheader,nounits"],
                           capture_output=True, text=True, timeout=20)
        if r.returncode == 0 and r.stdout.strip():
            return float(r.stdout.strip().splitlines()[0])
    except Exception:  # noqa: BLE001
        pass
    return None


def _cpu_perf_pct():
    """CPU 处理器性能%（<100 表示已降频 → 散热压力的信号）；读不到返回 None。"""
    try:
        r = subprocess.run(
            ["powershell", "-NoProfile", "-Command",
             "(Get-Counter '\\Processor Information(_Total)\\% Processor Performance'"
             " -ErrorAction SilentlyContinue).CounterSamples[0].CookedValue"],
            capture_output=True, text=True, timeout=30)
        if r.returncode == 0 and r.stdout.strip():
            return float(r.stdout.strip().splitlines()[0])
    except Exception:  # noqa: BLE001
        pass
    return None


def _check_thermal(max_gpu_c, min_cpu_perf):
    """返回 (是否过热, 说明, 温度日志)。过热 = GPU 超温，或接近超温且 CPU 已降频。

    12-18 15:55 事故：宿舍停电 → 外部散热器断电 → 笔记本过热**自动关机**，
    训练进程被硬杀（该跑完的 inject-core4 刚好在关机前存盘，运气好）。
    → 训练必须**自己先察觉**，存盘后优雅退出，而不是等机器替我们决定。

    12-18 16:15 用户反馈：停电是小概率事件，**熔断不能限速、不能日常误触发**
    （他一直用外部散热器）→ 于是：
      · 阈值放宽到 85℃（真危险才触发）
      · **平时只查轻量的 GPU 温度**（nvidia-smi ~0.3s/20 步 ≈ 1% 开销）；
        只有 GPU 接近阈值（≤8℃ 余量）才去查 CPU 降频（PowerShell ~1.5s）
      · 步间空隙默认 0（不限速）
    """
    t = _gpu_temp_c()
    if t is not None and t >= max_gpu_c:
        return True, f"GPU 温度 {t:.0f}℃ ≥ 阈值 {max_gpu_c}℃", f"gpu={t:.0f}℃"
    p = None
    if t is not None and t >= max_gpu_c - 8:
        # 接近阈值 → 再看 CPU 是否已降频（双重确认，避免单点误判）
        p = _cpu_perf_pct()
        if p is not None and p < min_cpu_perf:
            return True, (f"GPU {t:.0f}℃ 接近阈值且 CPU 处理器性能 {p:.0f}% "
                          f"< {min_cpu_perf}%（已降频→散热吃紧）"), \
                f"gpu={t:.0f}℃ cpu_perf={p:.0f}%"
    _tlog = (f"gpu={t:.0f}℃" if t is not None else "gpu=?")
    if p is not None:
        _tlog += f" cpu_perf={p:.0f}%"
    return False, "", _tlog


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--variant", required=True)
    ap.add_argument("--steps", type=int, default=2000)
    ap.add_argument("--bs", type=int, default=4)
    ap.add_argument("--seqlen", type=int, default=1024)
    ap.add_argument("--lr", type=float, default=1e-4)
    ap.add_argument("--docs", type=int, default=40000, help="抽多少文档拼序列")
    ap.add_argument("--skip", type=int, default=0)
    ap.add_argument("--corpus-file", default="",
                    help="12-20：读预混合语料 jsonl（build_mix_corpus.py 产出），"
                         "替代 public_corpus 顺序前 --docs 行；--docs 0 = 全读；"
                         "缓存 key 含其大小+mtime")
    ap.add_argument("--allow-narrow-corpus", action="store_true",
                    help="12-20 数据成分门（data_gate.py）：默认拒绝单来源 >85% 或"
                         "无通用来源的窄语料训练；确需窄语料对照时才加此开关并在台账记原因")
    ap.add_argument("--extra-corpus", default="",
                    help="12-19 自研混合数据：额外合成语料 jsonl（messages 格式，"
                         "如 depth_synth.jsonl）——按比例混入训练文本，给循环一个"
                         "「不重算就赢不了」的梯度源；缓存 key 含其指纹")
    ap.add_argument("--extra-docs", type=int, default=0,
                    help="从 --extra-corpus 取多少条混入（0=全取；40k 主语料配 "
                         "4000~8000 ≈ 10-20%）")
    ap.add_argument("--save-every", type=int, default=500)
    ap.add_argument("--checkpoint-every", type=int, default=0,
                    help="12-22 长训存档点：每 N 步额外存一份只增不改快照到 "
                         "<variant>/ckpts/step_XXXXXX/（评测设 PLANIX_CKPT=XXXXXX）；"
                         "0=不存。建议 4000（每个 ~0.7GB）")
    ap.add_argument("--resume", action="store_true",
                    help="从 <variant>/trained/ 续训（权重+train_state 的 steps_done）"
                         "—— 12-18 加：训练可被中途停掉（如用户要收回 GPU），"
                         "续训不必从头")
    ap.add_argument("--loop-schedule", choices=["dropout", "fixed"],
                    default="dropout",
                    help="dropout=每步随机 {1,N}（多档弹性，L11）；"
                         "fixed=只训 N 档（12-17：dropout 下模型学会把第二轮做成"
                         "恒等=忽略第二轮，convloop 训后 loop2 cos 0.9144→0.9953，"
                         "fixed 去掉退路、给第二轮做功压力）")
    ap.add_argument("--aux-first-pass", action="store_true",
                    help="第一轮也接 LM head 出辅助损失（逼第一轮就能出好结果，"
                         "LayerSkip 式；与 loop-schedule=fixed 可叠加）")
    ap.add_argument("--grad-accum", type=int, default=1,
                    help="梯度累积档数：有效 bs = micro_bs × accum 保持不变，"
                         "显存降到约 1/accum（12-18：用户日用机在满载训练时卡顿，"
                         "实测 7889/8151 MiB + GPU 98% 会卡；accum=4 → micro_bs=1 "
                         "→ 显存 ~2.5GB，优化语义与 bs4/512 等价）")
    ap.add_argument("--thermal-guard", action="store_true",
                    help="温度熔断：定期查 GPU 温度与 CPU 降频信号，过热就**存盘后"
                         "优雅退出**（12-18 宿舍停电→散热器断电→笔记本过热关机，"
                         "训练被硬杀）")
    ap.add_argument("--thermal-max-gpu", type=int, default=85,
                    help="GPU 温度熔断阈值（℃，默认 85；用户一直用外部散热器，"
                         "阈值放宽以免日常误触发）")
    ap.add_argument("--thermal-min-cpu-perf", type=int, default=50,
                    help="CPU 处理器性能低于此值视为降频（仅在 GPU 接近阈值时才查）")
    ap.add_argument("--thermal-check-every", type=int, default=20,
                    help="每多少步查一次温度（默认 20）")
    ap.add_argument("--train-format", default="plain",
                    choices=["plain", "chat"],
                    help="训练数据格式：plain=把每条 messages 的 content 拼成纯文本"
                         "（旧默认，**丢掉全部对话/指令结构** → 指令能力灾难性遗忘："
                         "底座 IFEval 72.7% → 同配方续训 2000 步后 3.0%）；"
                         "chat=用 tokenizer 的 chat template 渲染 messages，保留角色结构")
    ap.add_argument("--step-gap-ms", type=int, default=0,
                    help="每步之间插入的毫秒空隙：让 GPU 有喘息 → 利用率/功耗/温度"
                         "下降（笔记本无外部散热器时用；0=不插空隙）")
    ap.add_argument("--mla-lr-mult", type=float, default=1.0,
                    help="12-24 CM-37：mla_layers 低秩投影参数的学习率倍数（相对 "
                         "--lr；默认 1=同主 lr）。首轮 8k@lr3e-6 实测投影几乎没动"
                         "（最大相对变化 5%、多数 <0.01%）→ 用 10 把新参数单独放大")
    ap.add_argument("--fast-weights-lr-mult", type=float, default=1.0,
                    help="12-26 记忆线：fw_q/k/v/o 快权重参数的学习率倍数（相对 --lr；"
                         "默认 1=同主 lr；新模块从零学路由需独立放大 lr）")
    ap.add_argument("--plain-base", action="store_true",
                    help="12-22 CM-20/21：非 loop 变体（lfm3-lite/granite-lite 抽层档）"
                         "直训裸 HF base —— 目录无 planix_config.json，"
                         "AutoModelForCausalLM 直接加载（Planix 壳对这两家前向不兼容："
                         "Lfm3 rope 要 layer_type、granite-hybrid 无 rotary_emb）")
    args = ap.parse_args()

    vdir = LAB / args.variant
    from transformers import AutoTokenizer
    _bd = None
    _start_step = 0
    if args.resume:
        _td = vdir / "trained"
        if not (_td / "config.json").exists():
            raise SystemExit(f"--resume 需要 {_td} 里有权重（先训过至少一个存档）")
        _bd = _td
        _ts = _td / "train_state.json"
        if _ts.exists():
            try:
                _start_step = int(json.loads(_ts.read_text(encoding="utf-8"))
                                  .get("steps_done", 0) or 0)
            except Exception:  # noqa: BLE001
                _start_step = 0
    if args.plain_base:
        # 非 loop 变体：目录根就是 HF 权重（无 base/ 子目录、无 planix_config）
        from transformers import AutoModelForCausalLM as _AM
        _src = str(_bd) if _bd is not None else str(vdir)
        model = _AM.from_pretrained(_src, torch_dtype=torch.bfloat16)
        meta = {"num_loops": 1, "plain_base": True, "base": type(model).__name__}
        _tok_dir = _src
    else:
        from planix_loop import load_loop_variant
        model, meta = load_loop_variant(vdir, dtype=torch.bfloat16, base_dir=_bd)
        _tok_dir = str(vdir / "base")
    dev = "cuda" if torch.cuda.is_available() else "cpu"
    model.to(dev)
    tok = AutoTokenizer.from_pretrained(_tok_dir)

    print(f"[data] load {args.docs} docs...", flush=True)
    # 12-18：打包结果缓存 —— tokenize 40k 文档要 5 分钟，接力链 11 个候选每个
    # 都重打一次 = 白烧近 1 小时。用 **safetensors** 存（纯二进制张量，不是
    # pickle → 无反序列化执行风险；键含 tokenizer 身份，避免不同底座串缓存）。
    cache_dir = LAB / "pack_cache"
    cache_dir.mkdir(parents=True, exist_ok=True)
    corpus = Path(args.corpus_file) if args.corpus_file else (TMP / "public_corpus.jsonl")
    if args.corpus_file:
        print(f"[data] corpus-file = {args.corpus_file}", flush=True)
    try:
        cst = corpus.stat()
        ckey = f"{cst.st_size}_{int(cst.st_mtime)}"
    except OSError:
        ckey = "nocorpus"
    # 12-18 16:45 修缓存 key 缺陷：原来用 `tok.name_or_path`（**含变体目录路径**）
    # → 每个变体生成一份 key → 同一份打包数据在 pack_cache 里存了 9 遍（9.0GB！），
    # D 盘被吃光。改成**与路径无关的 tokenizer 身份**：类名 + vocab_size +
    # 采样 token 的 md5 → 同一 tokenizer 必同、不同 tokenizer 必异。
    import hashlib as _hashlib
    try:
        _sample = tuple(tok("测试 hello world 123", add_special_tokens=False)
                        .input_ids[:16])
    except Exception:  # noqa: BLE001
        _sample = ()
    _sd = _hashlib.sha256(str(_sample).encode("utf-8")).hexdigest()[:12]
    tok_id = (f"{type(tok).__name__}_{getattr(tok, 'vocab_size', '?')}_{_sd}")
    tok_id = "".join(c if c.isalnum() or c in "-_." else "_" for c in tok_id)[-80:]
    _fmt = "chat" if args.train_format == "chat" else "plain"
    _extra_tag = ""
    if args.extra_corpus:
        try:
            _est = Path(args.extra_corpus).stat()
            _extra_tag = f"_x{_est.st_size}_{int(_est.st_mtime)}"
        except OSError:
            _extra_tag = "_xnofile"
        if args.extra_docs:
            _extra_tag += f"_{args.extra_docs}"
    cache_path = cache_dir / (f"pack_{ckey}_{args.docs}_{args.skip}_{args.seqlen}"
                              f"_{tok_id}_{_fmt}{_extra_tag}.safetensors")
    seqs = None
    if cache_path.exists():
        try:
            from safetensors.torch import load_file
            seqs = load_file(str(cache_path))["seqs"].contiguous()
            print(f"[data] packed tensor (cache hit) {tuple(seqs.shape)} "
                  f"({seqs.numel() * 8 / 1e9:.2f} GB long)", flush=True)
        except Exception as e:  # noqa: BLE001
            print(f"[data] 缓存读取失败（重建）: {e}", flush=True)
            seqs = None
    _gate_done = False
    if seqs is None:
        _as_msgs = (args.train_format == "chat")
        if args.corpus_file:
            texts = load_corpus_file(args.corpus_file, args.docs, as_messages=_as_msgs)
            print(f"[data] mix corpus: {len(texts)} docs", flush=True)
        else:
            texts = load_texts(args.docs, args.skip, as_messages=_as_msgs)
        if args.extra_corpus:
            # 12-19 自研混合数据：把合成深度任务按均匀步长插入主语料
            # （文档级混入 → pack 后自然分布到各序列）
            _extra = []
            with open(args.extra_corpus, "r", encoding="utf-8") as _f:
                for _line in _f:
                    try:
                        _row = json.loads(_line)
                    except ValueError:
                        continue
                    _msgs = _row.get("messages") or []
                    if _as_msgs and _msgs:
                        _extra.append(_msgs)
                    elif not _as_msgs:
                        _extra.append("\n".join(
                            str(m.get("content", "")) for m in _msgs if m.get("content")))
                    if args.extra_docs and len(_extra) >= args.extra_docs:
                        break
            if _extra:
                _merged = []
                _stride = max(1, len(texts) // max(1, len(_extra)))
                _ei = 0
                for _i, _t in enumerate(texts):
                    if _ei < len(_extra) and _i % _stride == 0:
                        _merged.append(_extra[_ei])
                        _ei += 1
                    _merged.append(_t)
                _merged.extend(_extra[_ei:])
                texts = _merged
                print(f"[data] extra-corpus 混入 {len(_extra)} docs "
                      f"（主语料 {args.docs}）", flush=True)
        # 12-20 数据成分门（根治「--docs 40000 全是 agent 语料」这类低级错误）：
        # 装载后立刻核成分，窄语料直接红（除非显式 --allow-narrow-corpus）。
        try:
            import data_gate as _dg
            _gate_done = True
            if args.corpus_file:
                _rep = _dg.audit_corpus_file(args.corpus_file)
                _issues = _rep["issues"]
                _counts = _rep["counts"]
                _ntot = _rep["docs"]
            else:
                _counts, _ntot = _dg.provenance_public(args.docs, args.skip)
                if args.extra_corpus:
                    _counts = dict(_counts)
                    _counts["extra_synth"] = len(texts) - _ntot
                    _ntot = len(texts)
                _issues = _dg.check_gate(_counts, _ntot)
            _top = sorted(_counts.items(), key=lambda kv: -kv[1])
            print(f"[data][GATE] 成分：{_top}（共 {_ntot} 条）", flush=True)
            if _issues:
                print("[data][GATE] 未过门：", flush=True)
                for _x in _issues:
                    print(f"  - {_x}", flush=True)
                if not args.allow_narrow_corpus:
                    raise SystemExit(
                        "[data][GATE] 拒绝训练：数据成分不合格（见上）。"
                        "改用 build_mix_corpus.py 生成的混合语料 --corpus-file；"
                        "如确为窄语料对照，显式加 --allow-narrow-corpus 并在台账写明。")
            else:
                print("[data][GATE] 通过", flush=True)
        except SystemExit:
            raise
        except Exception as _ge:  # noqa: BLE001
            print(f"[data][GATE] 检查异常（不阻断，但请排查）: {_ge}", flush=True)
        seqs = pack_sequences(tok, texts, args.seqlen, as_messages=_as_msgs)
        print(f"[data] {seqs.shape[0]} packed sequences x {args.seqlen}", flush=True)
        # 12-18：pack_sequences 已直接返回 long 张量 → 常驻内存只有张量本身
        # （40k docs ≈ 1.2GB），不再有 Python int list 的 ~4.2GB 峰值。
        texts = None
        print(f"[data] packed tensor {tuple(seqs.shape)} "
              f"({seqs.numel() * 8 / 1e9:.2f} GB long) + 文本已释放", flush=True)
        try:
            from safetensors.torch import save_file
            tmp = cache_path.with_suffix(".tmp.safetensors")
            save_file({"seqs": seqs.contiguous()}, str(tmp))
            tmp.replace(cache_path)
            print(f"[data] packed cache saved -> {cache_path.name}", flush=True)
        except Exception as e:  # noqa: BLE001
            print(f"[data] 缓存写入失败（忽略）: {e}", flush=True)

    # 12-21 修：pack cache 命中时文本没装载，原数据成分门被整段跳过（verify_run
    # 抓到 convloop-core2-mix4-lr3e6 日志里没有 [data][GATE] 通过）→ 这里补检。
    if args.corpus_file and not _gate_done:
        try:
            import data_gate as _dg
            _rep = _dg.audit_corpus_file(args.corpus_file)
            _top = sorted(_rep["counts"].items(), key=lambda kv: -kv[1])
            print(f"[data][GATE] 成分：{_top}（共 {_rep['docs']} 条，cache-hit 补检）",
                  flush=True)
            if _rep["issues"]:
                print("[data][GATE] 未过门：", flush=True)
                for _x in _rep["issues"]:
                    print(f"  - {_x}", flush=True)
                if not args.allow_narrow_corpus:
                    raise SystemExit("[data][GATE] 拒绝训练：数据成分不合格（见上）")
            else:
                print("[data][GATE] 通过", flush=True)
        except SystemExit:
            raise
        except Exception as _ge:  # noqa: BLE001
            print(f"[data][GATE] 检查异常（不阻断，但请排查）: {_ge}", flush=True)

    n_loops_max = meta["num_loops"]
    model.train()
    _special = []
    if args.mla_lr_mult != 1.0 and hasattr(model, "mla_layers"):
        # 12-24 CM-37：mla 低秩投影单独给高 lr（新参数/暖启动近似误差大）
        _special.append(("mla", {id(p) for p in model.mla_layers.parameters()},
                         args.mla_lr_mult))
    if args.fast_weights_lr_mult != 1.0 and hasattr(model, "fw_q"):
        # 12-26 记忆线：快权重新模块从零学路由，独立放大 lr（含 gate）
        _fw_ids = set()
        for _mod in (model.fw_q, model.fw_k, model.fw_v, model.fw_o):
            _fw_ids.update(id(p) for p in _mod.parameters())
        _fw_ids.add(id(model.fw_gate))
        _special.append(("fw", _fw_ids, args.fast_weights_lr_mult))
    if _special:
        _all_special = set().union(*(x[1] for x in _special))
        _base_p = [p for p in model.parameters()
                   if id(p) not in _all_special and p.requires_grad]
        _groups = [{"params": _base_p, "lr": args.lr, "weight_decay": 0.01}]
        for _name, _ids, _mult in _special:
            _sp = [p for p in model.parameters()
                   if id(p) in _ids and p.requires_grad]
            _groups.append({"params": _sp, "lr": args.lr * _mult,
                            "weight_decay": 0.01})
            print(f"[train] {_name}_lr_mult={_mult}: base lr={args.lr} "
                  f"{_name} lr={args.lr * _mult} "
                  f"({len(_sp)} tensors, {len(_base_p)} base tensors)",
                  flush=True)
        opt = torch.optim.AdamW(_groups, lr=args.lr, weight_decay=0.01)
    else:
        opt = torch.optim.AdamW(model.parameters(), lr=args.lr,
                                weight_decay=0.01)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=args.steps)
    t0 = time.time()
    loss_acc, n_acc = 0.0, 0
    _thermal_trip = False
    # resume：steps 是「总目标步数」→ 从 _start_step 续到 args.steps
    print(f"[train] resume={args.resume} start_step={_start_step} "
          f"target={args.steps}", flush=True)
    if args.thermal_guard:
        print(f"[train] 温度熔断已开：GPU ≥ {args.thermal_max_gpu}℃ 或 "
              f"CPU 性能 < {args.thermal_min_cpu_perf}% → 存盘后优雅退出"
              f"（每 {args.thermal_check_every} 步查一次）", flush=True)
    for step in range(_start_step, args.steps):
        # 12-18：seqs 已转张量 → 用 randperm 取不重复 batch（等价 random.sample）
        n_take = min(args.bs, seqs.shape[0])
        sel = torch.randperm(seqs.shape[0])[:n_take]
        batch = seqs[sel]
        # 梯度累积：有效 batch 不变、显存降到约 1/accum（12-18 日用机卡顿对策）
        micro_bs = max(1, args.bs // max(1, args.grad_accum))
        n_micro = max(1, math.ceil(len(batch) / micro_bs))
        # loop dropout：普通/ultra 两档每步随机（--loop-schedule fixed 则只训 N 档，
        # 12-17：dropout 下模型学会把第二轮做成恒等=忽略第二轮，见 §9.5 批1）
        # 注意：档位按**步**选，不按 micro-batch 选 → 保持「一步一档」原语义
        if args.loop_schedule == "fixed":
            n_loops = n_loops_max
        else:
            # 12-19 CM-11 elastic：若变体配置了 loop_choices（如 [1,2,3,4]）→
            # 每步从这些档均匀抽（一份权重多档）；否则退回旧的 [1, num_loops]
            _choices = meta.get("loop_choices") or [1, n_loops_max]
            n_loops = random.choice(_choices)
        opt.zero_grad(set_to_none=True)
        step_loss = 0.0
        for i in range(n_micro):
            mb = batch[i * micro_bs:(i + 1) * micro_bs]
            if mb.shape[0] == 0:
                continue
            ids = mb.to(dev, non_blocking=True)
            if args.plain_base:
                out = model(input_ids=ids, labels=ids, use_cache=False)
            else:
                out = model(input_ids=ids, labels=ids, use_cache=False,
                            num_loops=n_loops,
                            aux_first_pass=args.aux_first_pass)
            (out.loss / n_micro).backward()
            step_loss += out.loss.item() / n_micro
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        opt.step(); sched.step()
        loss_acc += step_loss; n_acc += 1
        # 12-18 15:55：笔记本无外部散热器时，插一点步间空隙让 GPU 降功耗降温
        if args.step_gap_ms > 0:
            time.sleep(args.step_gap_ms / 1000.0)
        if (step + 1) % 20 == 0:
            mem = ''
            if dev == "cuda":
                mem = (f" vram_alloc={torch.cuda.max_memory_allocated()/1e9:.2f}GB"
                       f" vram_peak={torch.cuda.max_memory_reserved()/1e9:.2f}GB")
            print(f"[train] step {step+1}/{args.steps} loops={n_loops} "
                  f"loss={loss_acc/n_acc:.4f} ({(time.time()-t0)/60:.1f}min){mem}",
                  flush=True)
        # 12-18 15:55 事故：过热会**直接关机**（外部散热器断电）→ 训练自己先察觉，
        # 存盘后优雅退出，等来电/散热恢复再 --resume 接着跑。
        if (args.thermal_guard
                and (step + 1) % args.thermal_check_every == 0):
            _hot, _why, _tlog = _check_thermal(args.thermal_max_gpu,
                                               args.thermal_min_cpu_perf)
            print(f"[thermal] step {step+1} {_tlog}", flush=True)
            if _hot:
                _thermal_trip = True
                print(f"[train] ⚠ 温度熔断：{_why} → 存盘并优雅退出"
                      f"（续训：--resume）", flush=True)
                # 12-24 修：这里原来是 break → 直接跳过下面的「熔断留档」块（成死代码）
                # 且不写 train_state → 熔断后的进度丢失、--resume 原地打转
                # （cm22 prune2 lr2e-5 就因此在 4000 步卡了 5 轮重试）。
                # 不 break，落到 `if _thermal_trip:` 存盘块后由那里 break。
            loss_acc, n_acc = 0.0, 0
        # 12-20 修 bug：原来只在 (step+1) % save_every == 0 存盘 → 收尾步数不是
        # save_every 整数倍时（如 1 epoch = 28929）**最后一段训练永远不落盘**
        # （2929 步白训、train_state 停在 28500 → 接力反复 --resume 重训同一段）。
        if (step + 1) % args.save_every == 0 or (step + 1) >= args.steps:
            out_dir = vdir / "trained"
            out_dir.mkdir(exist_ok=True)
            if hasattr(model, "base"):
                model.base.save_pretrained(str(out_dir), safe_serialization=True)
            else:
                model.save_pretrained(str(out_dir), safe_serialization=True)
            tok.save_pretrained(str(out_dir))
            # 12-17：把 planix_config.json 一并写进 trained/ —— 否则 variant_loader
            # 认不出 trained/、评测仍读未训练 base/（训了但评的还是旧权重）。
            import shutil
            cfg_src = vdir / "planix_config.json"
            if cfg_src.exists() and not args.plain_base:
                shutil.copy(cfg_src, out_dir / "planix_config.json")
            # 12-18 修：**loop 壳自己的参数也要存**（dwa_logits 等）。
            # 之前只存 model.base → dwa_logits 训完丢失、推理时等于初始值
            # （init: 最后一轮 0、其余 -100 → softmax 后几乎只看最后一轮）。
            _extra = {k: v.detach().cpu() for k, v in model.state_dict().items()
                      if not k.startswith("base.")}
            if args.plain_base:
                # 12-23 修：plain 变体没有 base. 前缀 → 上面过滤失效，
                # 会把整个模型（含 2GB embedding 重复份）存进 loop_extra.pt
                # → 每个存档点 +2GB（lfm3-lite 7 档存档点 = 白吃 13G，磁盘爆）。
                _extra = {}
            if _extra:
                torch.save(_extra, out_dir / "loop_extra.pt")
            (out_dir / "train_state.json").write_text(json.dumps({
                "variant": args.variant, "steps_done": step + 1,
                "steps_total": args.steps, "n_loops": n_loops_max,
                "seqs": len(seqs),
                # 12-17：超参入库 → 同数据同预算可比性可查（lr/bs/seqlen/docs）
                "lr": args.lr, "bs": args.bs, "seqlen": args.seqlen,
                "docs": args.docs, "skip": args.skip,
                # 12-18：累积档入库 → 复现时能还原「有效 bs / 实际显存」关系
                "grad_accum": args.grad_accum,
                "micro_bs": max(1, args.bs // max(1, args.grad_accum)),
                # 12-18 19:05：训练数据格式入库（plain 会丢对话结构 → 指令能力崩）
                "train_format": args.train_format,
                # 12-18 15:55：温度熔断事件也入库 → 事后能看出是否因过热中断
                "thermal_trip": bool(_thermal_trip),
                # 12-19：混合数据记录（配方判据：换语料必须重训不续训）
                "extra_corpus": bool(args.extra_corpus),
                "extra_docs": int(args.extra_docs or 0),
                "extra_tag": _extra_tag}, indent=2),
                encoding="utf-8")
            print(f"[save] step {step+1} -> {out_dir}", flush=True)
            # 12-22 用户：长训存档点 —— 每 checkpoint_every 步额外存一份只增不改快照，
            # 事后可评轨迹上任意点（PLANIX_CKPT=step 选档），不用为不同步数重训。
            if args.checkpoint_every and (step + 1) % args.checkpoint_every == 0:
                ck_dir = vdir / "ckpts" / f"step_{step + 1:06d}"
                ck_dir.mkdir(parents=True, exist_ok=True)
                if hasattr(model, "base"):
                    model.base.save_pretrained(str(ck_dir), safe_serialization=True)
                else:
                    model.save_pretrained(str(ck_dir), safe_serialization=True)
                tok.save_pretrained(str(ck_dir))
                if cfg_src.exists() and not args.plain_base:
                    shutil.copy(cfg_src, ck_dir / "planix_config.json")
                if _extra:
                    torch.save(_extra, ck_dir / "loop_extra.pt")
                shutil.copy(out_dir / "train_state.json", ck_dir / "train_state.json")
                print(f"[ckpt] step {step+1} -> {ck_dir}", flush=True)
        if _thermal_trip:
            # 熔断也要留档：强制存一次当前进度再退（save-every 可能还没到）
            out_dir = vdir / "trained"
            out_dir.mkdir(exist_ok=True)
            if hasattr(model, "base"):
                model.base.save_pretrained(str(out_dir), safe_serialization=True)
            else:
                model.save_pretrained(str(out_dir), safe_serialization=True)
            tok.save_pretrained(str(out_dir))
            import shutil
            cfg_src = vdir / "planix_config.json"
            if cfg_src.exists() and not args.plain_base:
                shutil.copy(cfg_src, out_dir / "planix_config.json")
            _extra = {k: v.detach().cpu() for k, v in model.state_dict().items()
                      if not k.startswith("base.")}
            if args.plain_base:
                # 12-23 修：plain 变体没有 base. 前缀 → 上面过滤失效，
                # 会把整个模型（含 2GB embedding 重复份）存进 loop_extra.pt
                # → 每个存档点 +2GB（lfm3-lite 7 档存档点 = 白吃 13G，磁盘爆）。
                _extra = {}
            if _extra:
                torch.save(_extra, out_dir / "loop_extra.pt")
            (out_dir / "train_state.json").write_text(json.dumps({
                "variant": args.variant, "steps_done": step + 1,
                "steps_total": args.steps, "n_loops": n_loops_max,
                "seqs": len(seqs), "lr": args.lr, "bs": args.bs,
                "seqlen": args.seqlen, "docs": args.docs, "skip": args.skip,
                "grad_accum": args.grad_accum,
                "micro_bs": max(1, args.bs // max(1, args.grad_accum)),
                "train_format": args.train_format,
                "extra_corpus": bool(args.extra_corpus),
                "extra_docs": int(args.extra_docs or 0),
                "extra_tag": _extra_tag,
                "thermal_trip": True}, indent=2), encoding="utf-8")
            print(f"[save] 熔断存盘 step {step+1} -> {out_dir}", flush=True)
            break
    if _thermal_trip:
        print("[train] 因过热熔断退出（来电/散热恢复后用 --resume 续训）", flush=True)
    else:
        print("[train] done", flush=True)


if __name__ == "__main__":
    main()