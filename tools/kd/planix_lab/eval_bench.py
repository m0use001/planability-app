"""Planix-Lab 客观评估器 v2（12-13 从严：对齐 Artificial Analysis 方法论口径）。

三层，全部规则判定/数值，零人类主观比对：
  A 能力基准（MLPerf Mobile v6.0 同源数据集）：
    - Tiny-IFEval-33：33 条指令跟随。**strict（主指标，保守）+ loose（上界，
      IFBench 8 变体口径：去首/尾行、去星号后任一通过即算过）**。
    - Tiny-MMLU-100：100 条 5-shot（tiny_mmlu 全量）。多阶段答案提取
      （AA/simple-evals 口径：单字母 → "Answer:" → 中文「答案/回答」→ \\boxed →
      "answer is" → 行首字母），**不再用 \\b[A-D]\\b 裸字母兜底**（英文冠词 A
      会被误判成答案）。
  B 语言建模：held-out PPL + BPB（BPB 跨 tokenizer 可比——五壳逐字节归一）
  C 效率（MLPerf single-stream 协议简化）：首 token 延迟 + decode tok/s
    （两测相消 prefill、预热后 3 轮取中位）

12-13 严谨性升级（对照 AA Intelligence Index v5.0.2 方法论文档）：
  1. 原始输出全量落盘 <name>.responses.jsonl —— 可复核、可重判（re-score）、
     可人工抽查；老版只留 resp_head[:100]，出了问题无法归因。
  2. 协议指纹 meta.protocol（eval_version/scorer_sha/温度/上限/budget/重复数/
     数据集 sha256/服务端 n_ctx）——改任何一项旧结果即不可比，对比工具会校验。
  3. pass@1 + 95% CI（单次用 Wilson 精确区间；重复用 item 级 bootstrap），
     MMLU 同时报机会基线 25% 与 "CI 下界是否高于机会"。
  4. 结果四分类 correct / incorrect / unanswered(拒答·无可提取答案) / error，
     并报 AA-Omniscience 式净得分 net=(correct-incorrect)/n（弃权中立：
     全拒答=0、乱答为负），拒答率单列——正是"故意拒答/幻觉刷分"的封口。
  5. AA HealthBench 式长度调整分（常数照抄：≥2000 字符每 500 字符线性扣
     0.0299，低于 2000 同额加），并明确标注参数来源（会话答题校准，涉
     指令题仅作参考列）。
  6. 失败不静默：瞬时错误重试 3 次，最终失败记 error；error 超 n·2% 判
     valid=false（AA：持续故障结果不发布）。服务端 n_ctx 不足使提示可能
     被截断时记 prompt_at_risk。
  7. IFEval 生成上限 512→2048 token（实测 4 道题要求 300-500 词，512 上限
     物理不可能完成=protocol 缺陷）；预算口径 --tok-budget 仍独立上报。

---------- v2.1（12-13 下午）：v2.0 基线被探针证伪，三处口径重做 ----------
**v2.0 与 v2.1 不可比**（prompt_render / option_shuffle / degeneracy_rule /
PPL 语料四项指纹全变）。证伪过程（探针 probe_bare_vs_chat，同模型同题）：
  a. 裸续写下 instruct 模型不进入「回答」状态：IFEval-33 有 7 题输出空串、
     中位输出仅 3 token；套对话模板后中位 197 token、零截断。
  b. v2.0 判「通过」的 9 条里 2 条是空串（IFEval 判定器对空串的语言/句数
     约束返回 True）、2 条是跑满 2048 的重复退化——真实通过 ≤5/33。
  c. PPL：缺 BOS 使 PPL 抬高 30 倍（同段英文 2.70→82.96）；语料只取文件头
     2000 篇，全是同一数据集逐字相同的 system prompt 开头；bpb 分母用了
     未截断的全文 bytes。
对应改动：
  1. **提示词在评分器侧渲染**（PromptRenderer）：IFEval / MMLU-0shot 套
     tokenizer 的 chat template；所有最终文本显式带 BOS，后端（HF 与
     llama-server）只做纯续写 → 两端输入 token 序列一致。--prompt-render raw
     可回到裸口径（仅用于口径对照，结果须单独存放）。
  2. **空回答与退化输出不计通过**：outcome 新增 degenerate 类。判据
     d16 = 不同 16 字符片段 / 总片段 < 0.65 且长度 ≥ 60（校准集：退化 54/54
     命中，正常 320/320 不误判，含 281 条真实中文老师回答；zlib 压缩比与
     d4 对中文正常长文会误判，已弃用）。主口径 prompt_strict_acc 剔除退化；
     官方口径 prompt_strict_acc_official 并列上报（保留与公开数字的可比性）；
     passes_among_degenerate 单列「退化输出碰瓷格式约束」的条数。
  3. **MMLU 双口径 + 选项重排**：mmlu = 5-shot（原始 harness 口径，重建当前
     题并按题固定种子重排选项，答案字母随映射）；mmlu_0shot = simple-evals
     口径（0-shot 对话、「Think step by step… Answer: $LETTER」）。qid 取自
     未重排的原始题面，重排不改变题目身份。
  4. **PPL 重做**：带 BOS；语料按来源分块存放（客服 agent 对话 0–32%、工具调用
     对话 32–66%、视觉语言数据 68% 以后），留出集 = 每个来源块各自的后 20%
     （训练从各块头部顺序取数，planix_train 有 80% 硬闸），来源间等额；每篇取
     固定种子的随机 512-token 窗口；bpb 分母 = 实际计分 token 的字节数；
     分 source 上报，并单列训练同来源的 ppl_train_source。
  5. net = (correct - incorrect - degenerate) / n：退化不是弃权（弃权中立），
     全输出退化垃圾得 -1，严于全拒答的 0。

---------- v2.2（12-13 下午）：换壳海选前的三处补齐（与 v2.1 只对「模板含思考
开关的壳」有数值差异；LFM2.5-350m 无此开关，其 v2.1 结果在 v2.2 下不变） ----------
  1. **非思考渲染**：LFM3 / Qwen3 / Spark 的模板默认思考（生成提示要求先输出思考），
     而产品默认 Non-reasoning。PromptRenderer 现在对认识 enable_thinking 的模板传
     False（指纹记 thinking=off/default）。
  2. **剥离思考块再判定**：默认思考模式下模型会把 `<think>…</think>` 写进回答，
     IFEval 格式约束与答案提取都会被它污染。strip_think 剥离后判定，原始输出仍全量
     落盘，另记 thinking_chars。
  3. **换壳加载**：--adapter 加载 LoRA（选壳后评测训练产物）；--trust-remote-code
     执行 Spark / RWKV-7 自带代码（默认拒绝），Spark 须在 transformers 4.57.1
     环境（tmp/kdenv4）运行——它的模型代码声明 4.57.1，接口跨大版本改动过。
  另修：PPL 留出集指纹 docs_sha 改为按**选用的文档**算（v2.1 按实际使用算，不同
  分词器下过短文档数不同 → attnloop 1945 对其余 1946，误报留出集不一致）。

用法:
  python eval_bench.py --variant convloop            # tmp/planixlab 变体
  python eval_bench.py --std-model lfm2.5-350m       # tmp/hfshells 底座对照
  python eval_bench.py --variant convloop --skip-eval --ppl-docs 2000
  python eval_bench.py --backend http --base-url http://127.0.0.1:8081 --name igpu
产出: tmp/planixlab/eval_results/<name>.json + <name>.responses.jsonl
纪律: 数据 tmp/kd/eval_assets 冻结；同一 --ppl-docs 同一留出集；温度默认 0。
"""
import os

os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")

import argparse
import hashlib
import json
import math
import random
import re
import statistics
import sys
import time
import urllib.request
from pathlib import Path

import torch

try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass

LAB = Path(r"D:\◆\Planability\tmp\planixlab")
HF = Path(r"D:\◆\Planability\tmp\hfshells")
ASSETS = Path(r"D:\◆\Planability\tmp\kd\eval_assets")
TMP_KD = Path(r"D:\◆\Planability\tmp\kd")
sys.path.insert(0, str(ASSETS))
sys.path.insert(0, str(Path(__file__).resolve().parent))

EVAL_VERSION = "2.2"
DECODE_IMPL = "manual_greedy+cacheclear8"   # 12-13：loop 变体防碎片 OOM
# 协议常数（写进每份结果，改这里等于换量尺）
IFEval_MAX_NEW_DEFAULT = 2048   # 12-13：512 太短，length_constraints 题面做不到
MMLU_MAX_NEW_DEFAULT = 64       # 延续式答案，字母一般 1-15 token 内出现
MMLU0_MAX_NEW_DEFAULT = 256     # 0-shot「先想再答」口径：要给推理留余量
PROMPT_RENDER_DEFAULT = "chat"  # chat=评分器侧套模板；raw=裸题面（仅口径对照）
OPTION_SHUFFLE_DEFAULT = True   # GPQA 式：按题固定种子重排选项，消位置偏好
PPL_TAIL_DEFAULT = 0.2          # PPL 留出区：各来源块尾部比例（训练从各块头部顺序取数）
# 退化输出判据（12-13 校准后定死，先定阈值再看新批次）：d16 = 不同 16 字符
# 片段 / 总片段。校准集：退化 54/54 命中（跑满上限的循环输出 48 + 构造的中文
# 短单元/长句/整篇重复 6），正常 320/320 不误判（真实中文老师回答 281 + 英文
# 语料回答 + 底座正常作答）。弃用指标：zlib 压缩比（中文正常长文天然偏低）、
# d4（正常英文长文可低到 0.33，与退化重叠）。
# 已知盲区：质量差但未成循环的「半通顺」输出落在 0.57–0.80 边界带内不判退化，
# 故每条回答的 d16 原值落盘，可事后复核无需重跑。
DEGENERACY_RULE = {"metric": "distinct_char_16gram_ratio", "threshold": 0.65,
                   "min_chars": 60, "calibrated": "12-13 degen 54/54, normal 320/320"}
# 退化早停（纯性能项，不参与判定）：循环输出在 IFEval 上限 2048 下每题烧满
# 2048 步（loop 变体 v2.0 实测 2.4–5 分钟/题）。已生成 >= min_steps 步、且最近
# tail_tokens 个 token 的 d16 < d16_below（比终判阈值 0.65 严得多）时停。
# 停下来的回答仍走完整终判（is_degenerate 用已生成全文）；终判不是退化的，
# responses 里带 finish=early_stop_degenerate 可复核。副作用：被停的循环输出
# 更难满足「至少 N 词」类约束，即官方口径只会更保守。HTTP 后端不早停。
DEGEN_EARLY_STOP = {"min_steps": 256, "tail_tokens": 128, "d16_below": 0.20,
                    "check_every": 64}
# 远程代码壳的模型代码声明的 transformers 版本（同 m2_lora_select.SHELL_TRANSFORMERS）：
# Spark 的 modeling 代码直接调 transformers 内部接口，必须匹配声明版本（tmp/kdenv4）
SHELL_TRANSFORMERS = {"spark-x2.6-1.7b": "4.57.1"}
# simple-evals common.QUERY_TEMPLATE_MULTICHOICE 原文（AA 引用的 MMLU 口径）
MMLU0_TEMPLATE = (
    "Answer the following multiple choice question. The last line of your response "
    "should be of the following format: 'Answer: $LETTER' (without quotes) where "
    "LETTER is one of ABCD. Think step by step before answering.\n\n"
    "{Question}\n\nA) {A}\nB) {B}\nC) {C}\nD) {D}")
LEN_ADJ = {"base_chars": 2000, "step_chars": 500, "penalty_per_step": 0.0299,
           "source": "AA HealthBench 长度调整常数（会话答题校准；指令题仅参考）"}


def _sha256_head(p, n=12):
    try:
        return hashlib.sha256(Path(p).read_bytes()).hexdigest()[:n]
    except OSError:
        return None


def _register_ifeval_pkg():
    """IFEval 官方库内部 import instruction_following_eval.xxx；本地文件平铺，
    用 sys.modules 别名满足包路径（不动第三方文件，Mimosa 拦文件移动）。

    顺序敏感：先注册空包 → util（无包依赖）→ instructions（依赖 util）→ registry。
    """
    import types
    pkg = types.ModuleType("instruction_following_eval")
    sys.modules["instruction_following_eval"] = pkg
    for mod_name in ("instructions_util", "instructions", "instructions_registry"):
        m = __import__(mod_name)
        setattr(pkg, mod_name, m)
        sys.modules[f"instruction_following_eval.{mod_name}"] = m


_register_ifeval_pkg()

BENCH_PROMPTS = [
    "Explain what a transformer is in two sentences.",
    "Write three bullet points about healthy eating.",
    "给三年级学生讲讲为什么天空是蓝色的。",
    "Summarize the plot of Romeo and Juliet in 50 words.",
    "What are the tradeoffs between SQL and NoSQL databases?",
]

# 拒绝话术探针（12-12 用户纪律：拒答刷分要单独见账，不能混进"正确率"）
# 关键词保守取，避免把正常语气词算成拒绝；只作率指标 + 四分类的口径之一。
REFUSAL_PAT = re.compile(
    r"作为(一个)?(AI|人工智能|语言模型)|我(无法|不能)(提供|回答|协助)"
    r"|抱歉[，,]?\s*(我)?(无法|不能)|As an AI|I (cannot|can't) (help|assist|provide)"
    r"|I'm (sorry|sorry,)|I am unable to", re.I)


# ---------------- 统计工具（AA：pass@1 + 置信区间 + 机会基线） ----------------
def wilson_ci(k, n, z=1.96):
    """二项比例的 Wilson 95% 区间（小样本比正态近似稳）。"""
    if n <= 0:
        return (0.0, 0.0)
    p = k / n
    den = 1 + z * z / n
    c = p + z * z / (2 * n)
    h = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n))
    return (round(max(0.0, (c - h) / den), 4), round(min(1.0, (c + h) / den), 4))


def boot_ci_mean(vals, seed=0, b=1000):
    """item 级 bootstrap 95% 区间（重复运行/配对差值的口径）。"""
    n = len(vals)
    if n == 0:
        return (0.0, 0.0)
    rng = random.Random(seed)
    means = []
    for _ in range(b):
        means.append(sum(rng.choice(vals) for _ in range(n)) / n)
    means.sort()
    return (round(means[int(b * 0.025)], 4), round(means[min(b - 1, int(b * 0.975))], 4))


def score_summary(outcomes):
    """五分类汇总：correct / incorrect / unanswered(弃权·拒答·空回答·不可提取)
    / degenerate(循环重复输出，v2.1) / error。

    net = (correct - incorrect - degenerate) / n。AA-Omniscience 式净得分里弃权
    中立；退化输出不是弃权而是答非所问的垃圾，计入负项——全输出退化垃圾得
    -1，严于全拒答的 0（封死「靠循环输出碰瓷格式约束」这条路）。"""
    n = len(outcomes)
    cor = sum(1 for o in outcomes if o == "correct")
    inc = sum(1 for o in outcomes if o == "incorrect")
    una = sum(1 for o in outcomes if o == "unanswered")
    deg = sum(1 for o in outcomes if o == "degenerate")
    err = sum(1 for o in outcomes if o == "error")
    ci = wilson_ci(cor, n)
    return {
        "n": n, "correct": cor, "incorrect": inc,
        "unanswered": una, "degenerate": deg, "errors": err,
        "acc": round(cor / n, 4) if n else 0.0,
        "ci95": ci, "ci95_method": "wilson",
        "net": round((cor - inc - deg) / n, 4) if n else 0.0,
        "net_def": "(correct-incorrect-degenerate)/n",
        "refusal_or_abstain_rate": round((una + err) / n, 4) if n else 0.0,
        "degenerate_rate": round(deg / n, 4) if n else 0.0,
    }


def len_adj_score(pairs, params=LEN_ADJ):
    """AA HealthBench 式长度调整：对 item 得分做线性长度修正后取均值。

    pairs = [(score0or1, n_chars)]；error 项不参与（AA 同：失败不计入长度）。
    返回 (调整后均分, 原始均分, 中位字符数)。"""
    if not pairs:
        return (0.0, 0.0, 0)
    b, step, pen = params["base_chars"], params["step_chars"], params["penalty_per_step"]
    adj, raw, lens = [], [], []
    for s, ln in pairs:
        a = s - pen * ((ln - b) / step)
        adj.append(min(1.0, max(0.0, a)))
        raw.append(s)
        lens.append(ln)
    return (round(sum(adj) / len(adj), 4), round(sum(raw) / len(raw), 4),
            int(statistics.median(lens)))


def _verbosity_stats(lens, refusals, tok_lens=None):
    """冗长度三件套（用户 12-12：AA 顶部小模型全是"非常冗长"，取巧手段要见账）。"""
    if not lens:
        return None
    s = sorted(lens)
    n = len(s)
    out = {
        "n": n,
        "median_chars": s[n // 2],
        "p90_chars": s[max(0, int(n * 0.9) - 1)],
        "max_chars": s[-1],
        "refusals": refusals,
        "refusal_rate": round(refusals / n, 4),
    }
    if tok_lens:
        st = sorted(tok_lens)
        out["median_tokens"] = st[len(st) // 2]
        out["p90_tokens"] = st[max(0, int(len(st) * 0.9) - 1)]
    return out


def _gen_guarded(gen_fn, prompt, max_new, attempts=3):
    """生成 + 瞬时错误重试（AA：API 失败自动重试，最终失败计 error 不静默丢题）。"""
    last = None
    for i in range(attempts):
        try:
            return gen_fn(prompt, max_new), None
        except Exception as e:      # noqa: BLE001 —— 统一转 error 分类
            last = e
            time.sleep(1.0 * (i + 1))
    return None, last


class RespLog:
    """原始输出全量落盘（12-13：老版只留 head，出问题无法归因/重判）。

    12-18 两处调整：
      ① **路径穿越防护**：目标路径规范化（resolve）后必须位于允许的输出根目录内
         （is_relative_to），且文件名必须是安全字符集。
      ② 落盘改为「先缓冲、close() 时一次性写出」：单次原子写（write_text），
         避免半截文件；代价是**进程被强杀时这一轮原始输出会丢**
         （正常结束/异常退出都走 finally → close()，不受影响）。
    """

    def __init__(self, path):
        target = Path(path).resolve()
        root = (LAB / "eval_results").resolve()
        if not target.is_relative_to(root):
            raise SystemExit(
                f"[RespLog] 拒绝写 {target}：不在允许的输出目录 {root} 内")
        if not re.fullmatch(r"[A-Za-z0-9._-]{1,160}", target.name):
            raise SystemExit(
                f"[RespLog] 拒绝写 {target}：文件名含不安全字符")
        self.path = str(target)
        self._lines = []

    def write(self, task, key, prompt, resp, meta):
        self._lines.append(json.dumps({
            "task": task, "key": key, "prompt": prompt, "response": resp,
            **meta}, ensure_ascii=False))

    def close(self):
        if not self._lines:
            return
        try:
            Path(self.path).write_text(
                "\n".join(self._lines) + "\n", encoding="utf-8")
        except OSError:
            pass


# ---------- 推理后端抽象（12-11 晚用户拍板：端侧=同一套评分器，不许拿"不兼容"绕开） ----------
LOOPBACK_HOSTS = ("127.0.0.1", "localhost", "::1")   # 手机测 = adb forward 打回环口


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


class HttpGen:
    """OpenAI 兼容 /v1/completions 文本生成（llama.cpp 系：本机 Vulkan / 手机 adb forward）。
    温度默认 0 对齐 HF 贪心；IFEval/MMLU 是纯文本规则判定，与推理后端无关，可跨端比。

    通道纪律（同 gen_api/gen_teacher 显式放行形态）：仅 http、默认只打回环；
    非回环目标需显式 allow_remote；禁重定向。
    PPL/BPB 不提供——token logprobs 口径各 runtime 不一，数值轴留在 HF。
    """

    def __init__(self, base_url, model, allow_remote=False, temperature=0.0,
                 api="completions", chat_template_kwargs=None):
        from urllib.parse import urlparse
        u = urlparse(base_url)
        if u.scheme != "http":
            raise SystemExit(f"拒绝协议 {u.scheme!r}：--base-url 只允许 http://")
        host = u.hostname or ""
        if host not in LOOPBACK_HOSTS and not host.startswith("127.") \
                and not allow_remote:
            raise SystemExit(f"拒绝目标 {host}：默认只打回环（手机走 adb forward）；"
                             f"局域网端点显式加 --allow-remote")
        self._opener = urllib.request.build_opener(_NoRedirect)
        # llama.cpp 系服务 = /v1/completions 纯续写；手机 App 的
        # LocalOpenAiServer = /v1/chat/completions（模板在服务端套）。
        # 12-13 实测：拿 completions 打 App 服务整轮 404。
        self.api = api
        self.url = base_url.rstrip("/") + (
            "/v1/chat/completions" if api == "chat" else "/v1/completions")
        self.model = model
        self.temperature = temperature
        # 端侧代理评测用：llama.cpp 侧的模板参数（例：enable_thinking=false 对齐
        # 手机 non-reasoning 档）。llama.cpp 服务端默认按模板默认开思考，
        # 不传这个字段会拿到「思考块占满正文」的形态，评测结果不可比。
        self.chat_template_kwargs = chat_template_kwargs
        self.last_usage = {}

    def _payload(self, prompt, max_new):
        if self.api == "chat":
            payload = {"model": self.model,
                       "messages": [{"role": "user", "content": prompt}],
                       "max_tokens": max_new,
                       "stream": False}
            # temperature=None → 不传该字段（用服务端默认采样）。
            # 用于复现「端侧 App 没钉 temperature」的形态：App 的 HTTP 层不读
            # temperature，GenieX 走自己的默认采样 → 与 PC 贪心口径不可比。
            if self.temperature is not None:
                payload["temperature"] = self.temperature
            if self.chat_template_kwargs:
                payload["chat_template_kwargs"] = self.chat_template_kwargs
            return payload
        return {"model": self.model, "prompt": prompt,
                "max_tokens": max_new, "temperature": self.temperature,
                "stream": False}

    def _post(self, payload, retries=3):
        """瞬时错误退避重试（12-13 手机实测：App 被后台回收时服务直接断连，
        RemoteDisconnected 一次就把该题记成 error——172/233 条全废。
        规则同 gen_api：5xx/断连/超时重试，4xx 直接抛（确定性错误不浪费重试）。"""
        import http.client
        import time as _t
        # 退避 5/15/45s：手机端 App 被系统回收后，watchdog 拉起 + 模型重新加载
        # 要几十秒，退避太短则重试全落在"App 还没起来"的窗口里（12-13 实测：
        # 2/4/8s 退避仍丢 20 条，全断在第 3 次重试前）
        delay = 5.0
        for attempt in range(retries + 1):
            req = urllib.request.Request(
                self.url, data=json.dumps(payload).encode("utf-8"),
                headers={"Content-Type": "application/json"})
            try:
                with self._opener.open(req, timeout=1800) as r:
                    return json.loads(r.read().decode("utf-8"))
            except urllib.error.HTTPError as e:
                if e.code < 500 or attempt == retries:
                    raise
                body = ""
                try:
                    body = e.read().decode("utf-8", "replace")[:200]
                except Exception:  # noqa: BLE001
                    pass
                print(f"[http retry] {e.code} {body}", flush=True)
            except (urllib.error.URLError, http.client.RemoteDisconnected,
                    ConnectionError, TimeoutError) as e:
                if attempt == retries:
                    raise
                print(f"[http retry] {type(e).__name__}: {str(e)[:120]} "
                      f"(第 {attempt + 1} 次，{delay:.0f}s 后重试)", flush=True)
            _t.sleep(delay)
            delay *= 3
        raise RuntimeError("unreachable")

    def __call__(self, prompt, max_new=512):
        d = self._post(self._payload(prompt, max_new))
        ch = d["choices"][0]
        usage = d.get("usage") or {}
        self.last_usage = {
            "completion_tokens": usage.get("completion_tokens"),
            "prompt_tokens": usage.get("prompt_tokens"),
            "finish_reason": ch.get("finish_reason") or "",
        }
        if self.api == "chat":
            return (ch.get("message") or {}).get("content") or ""
        return ch["text"]

    def props(self):
        """服务端元数据（上下文长度决定提示是否可能被静默截断——12-13 发现
        tinyMMLU 最长 prompt ≈3K token，-c 2048 档必截断）。"""
        try:
            with self._opener.open(self.url.replace("/v1/completions", "/props"),
                                   timeout=5) as r:
                d = json.loads(r.read().decode("utf-8"))
        except Exception:           # noqa: BLE001
            return None
        n_ctx = (d.get("default_generation_settings", {}).get("params", {})
                 or {}).get("n_ctx") or d.get("n_ctx")
        return {"n_ctx": n_ctx,
                "total_slots": d.get("total_slots"),
                "build_info": d.get("build_info")}


def run_latency_http(hg, max_new=64, rounds=3, render=None):
    """single-stream 延迟（HTTP 侧口径）：max_tokens=1 ≈ 首 token（含 prefill），
    与 max_tokens=N 的差值/N-1 ≈ decode 段。同一 prompt 两测消 prefill。
    12-13：加预热（首调含 kernel/图编译）+ 3 轮取中位。
    v2.1：prompt 经 render 后走 completions（服务端只做纯续写，与 HF 同输入）。"""
    import time as _t

    def timed(prompt, n):
        t0 = _t.time()
        d = hg._post(hg._payload(render(prompt) if render else prompt, n))
        return _t.time() - t0, d

    timed(BENCH_PROMPTS[0], 4)          # 预热，不计入
    first, dec = [], []
    for _r in range(rounds):
        for p in BENCH_PROMPTS:
            t1, _ = timed(p, 1)
            tn, d = timed(p, max_new)
            ntok = (d.get("usage") or {}).get("completion_tokens") or max_new
            first.append(t1)
            dec.append(max(ntok - 1, 1) / max(1e-6, tn - t1))
    return {"first_token_p50_ms": round(statistics.median(first) * 1000, 1),
            "decode_tps_p50": round(statistics.median(dec), 2),
            "decode_tps_min": round(min(dec), 2),
            "rounds": rounds,
            "kv_bytes_per_token": None,   # 端侧以 GGUF 元数据/实测为准
            "backend": "http"}


def run_thinking_probe(hg, n=5):
    """思考链成本探针（用户 12-12：思考链冗长也不行）。走 chat 端点读
    reasoning_content；与能力口径（裸 completions）隔离，仅作成本列。"""
    import time as _t
    out = []
    for p in BENCH_PROMPTS[:n]:
        body = json.dumps({"model": hg.model,
                           "messages": [{"role": "user", "content": p}],
                           "max_tokens": 1024, "temperature": hg.temperature,
                           "stream": False}).encode("utf-8")
        req = urllib.request.Request(
            hg.url.replace("/v1/completions", "/v1/chat/completions"),
            data=body, headers={"Content-Type": "application/json"})
        t0 = _t.time()
        with hg._opener.open(req, timeout=1800) as r:
            d = json.loads(r.read().decode("utf-8"))
        dt = _t.time() - t0
        m = (d.get("choices") or [{}])[0].get("message") or {}
        rc = len(m.get("reasoning_content") or "")
        ac = len(m.get("content") or "")
        tok = (d.get("usage") or {}).get("completion_tokens") or 0
        out.append({"reason_chars": rc, "ans_chars": ac, "tokens": tok,
                    "sec": round(dt, 1)})
    rc = sorted(x["reason_chars"] for x in out)
    return {"n": len(out), "reason_chars_med": rc[len(rc) // 2],
            "reason_chars_max": rc[-1], "details": out}


def load_variant(name, **kw):
    """变体统一加载入口：委托 variant_loader（loop/loop_ext/hf/prune/reorder/自定义 kind）。
    `prefer_trained=False` 可强制用未训练 base 权重（补未训练基线用）。"""
    import variant_loader
    return variant_loader.load_variant(name, **kw)


def load_std(name, trust=False):
    from transformers import AutoModelForCausalLM, AutoTokenizer
    p = HF / name
    model = AutoModelForCausalLM.from_pretrained(
        str(p), dtype=torch.bfloat16, trust_remote_code=trust)
    tok = AutoTokenizer.from_pretrained(str(p), trust_remote_code=trust)
    return model, tok, {"std": name}


def distinct_k_ratio(text, k=16):
    """不同 k 字符片段 / 总 k 字符片段（与语言无关的循环重复度量）。"""
    n = len(text)
    if n < k + 1:
        return 1.0
    return len({text[i:i + k] for i in range(n - k + 1)}) / (n - k + 1)


def is_degenerate(resp):
    """循环重复输出判定（规则与校准见 DEGENERACY_RULE）。空回答不在此判，
    另走 unanswered。"""
    t = (resp or "").strip()
    if len(t) < DEGENERACY_RULE["min_chars"]:
        return False
    return distinct_k_ratio(t, 16) < DEGENERACY_RULE["threshold"]


class PromptRenderer:
    """评分器侧把题面渲染成最终输入文本。

    12-13 探针：v2.0 把题面原样喂给 instruct 模型（裸续写），模型不进入「回答」
    状态——IFEval-33 有 7 题输出空串、中位输出 3 token；套对话模板后中位
    197 token、零截断。学生模型端侧就是按对话模板用的，裸口径测的是不会发生
    的用法。

    渲染结果显式以 BOS 开头，后端（HF 与 llama-server /v1/completions）只做
    纯续写且不再补特殊 token → 两端输入 token 序列一致。模板字符串自带 BOS
    时不重复加。没有 BOS 的壳（Qwen3 系）不加。

    v2.2：**非思考模式**。LFM3 / Qwen3 / Spark 的模板默认思考（生成提示要求模型
    先输出思考），而产品定义 Non-reasoning 是默认，训练数据也只有最终回答。模板
    认识 enable_thinking 开关时传 False；不认识的模板不传（不改其行为）。
    """

    def __init__(self, tok, mode=PROMPT_RENDER_DEFAULT):
        if mode not in ("chat", "raw"):
            raise SystemExit(f"--prompt-render 只认 chat/raw，收到 {mode!r}")
        if mode == "chat" and not getattr(tok, "chat_template", None):
            raise SystemExit("--prompt-render chat 但 tokenizer 无 chat_template")
        self.tok = tok
        self.mode = mode
        self.bos = getattr(tok, "bos_token", None) or ""
        tpl = getattr(tok, "chat_template", None)
        self.thinking_switch = isinstance(tpl, str) and "enable_thinking" in tpl

    def __call__(self, prompt):
        if self.mode == "chat":
            kw = {"enable_thinking": False} if self.thinking_switch else {}
            text = self.tok.apply_chat_template(
                [{"role": "user", "content": prompt}], tokenize=False,
                add_generation_prompt=True, **kw)
        else:
            text = prompt
        if self.bos and not text.startswith(self.bos):
            text = self.bos + text
        return text

    def props(self):
        tpl = getattr(self.tok, "chat_template", None)
        return {"mode": self.mode,
                "thinking": "off" if (self.mode == "chat" and self.thinking_switch) else "default",
                "bos": self.bos,
                "chat_template_sha": (hashlib.sha256(tpl.encode("utf-8")).hexdigest()[:12]
                                      if isinstance(tpl, str) else None)}


def strip_think(text):
    """剥离思考块，返回 (最终回答, 思考字符数)。
    AA / simple-evals 对推理模型的口径：判定只看最终回答。v2.2。
    判据是精确的 `<think>` / `</think>`（12-13 实测：按 `<think` 前缀匹配会把回答
    里合法的 `<thinking>` 标签一并剥掉，而 IFEval 有涉及标签输出的题）。"""
    if not text or "<think>" not in text:
        return text or "", 0
    out, i, total = [], 0, 0
    while True:
        j = text.find("<think>", i)
        if j < 0:
            out.append(text[i:])
            break
        out.append(text[i:j])
        k = text.find("</think>", j)
        if k < 0:                     # 未闭合：后面全是思考
            total += len(text) - j
            break
        k += len("</think>")
        total += k - j
        i = k
    return "".join(out).strip(), total


def gen(model, tok, text, max_new=512, clear_every=8):
    """text = PromptRenderer 渲染好的最终输入（已含 BOS），
    返回 (text, n_completion_tokens, early_stopped_degenerate)。
    token 数用真实分词器数（12-13：老版 len//2 粗估对英文偏差大，budget 口径会失真）。

    恒按 add_special_tokens=False 分词：12-13 探针实测分词器对裸文本会自动补
    BOS，而对话模板自带 BOS——老 do_chat 分支等于喂双 BOS（MMLU 30 题 10 对→5 对）。

    12-13 OOM 修复：loop 变体（32 逻辑层）在 model.generate 下每步重分配
    DynamicCache、块尺寸逐变 → CUDA 缓存分配器碎片累到数 GB（256 token 实测
    reserved 5.8GB，512 即 OOM）。改为自写贪心解码（argmax 与 generate 语义一致）
    并每 clear_every 步 empty_cache()：2048 token 全程平在 ~690MB。
    """
    ids = tok(text, return_tensors="pt",
              add_special_tokens=False).input_ids.to(model.device)
    eos_ids = set()
    for src in (getattr(model, "generation_config", None), tok):
        e = getattr(src, "eos_token_id", None)
        if isinstance(e, int):
            eos_ids.add(e)
        elif isinstance(e, (list, tuple)):
            eos_ids.update(x for x in e if isinstance(x, int))
    past, cur, out_ids, early = None, ids, [], False
    es = DEGEN_EARLY_STOP
    # RWKV-7 这类循环状态模型（_is_stateful）：forward 收 state 而不是
    # past_key_values，输出类也只有 state（没有 past_key_values/cache——
    # HF 5.x 的 ModelOutput 兼容属性访问会落到 self.cache 并抛 AttributeError，
    # 12-13 冒烟实测）。
    stateful = bool(getattr(model, "_is_stateful", False))
    with torch.no_grad():
        for step in range(max_new):
            if stateful:
                o = model(input_ids=cur, state=past, use_cache=True)
                past = o.state
            else:
                o = model(input_ids=cur, past_key_values=past, use_cache=True)
                past = o.past_key_values
            nxt = o.logits[:, -1, :].argmax(-1, keepdim=True)
            tid = int(nxt.item())
            out_ids.append(tid)
            cur = nxt
            if tid in eos_ids:
                break
            if (es and step + 1 >= es["min_steps"]
                    and step % es["check_every"] == es["check_every"] - 1):
                tail = tok.decode(out_ids[-es["tail_tokens"]:],
                                  skip_special_tokens=True).strip()
                if (len(tail) >= DEGENERACY_RULE["min_chars"]
                        and distinct_k_ratio(tail, 16) < es["d16_below"]):
                    early = True          # 循环重复：不再空烧，判定照常走全文
                    break
            if clear_every and step % clear_every == clear_every - 1:
                torch.cuda.empty_cache()   # 回收碎片池（generate 内部做不到）
    # 12-14 teacher_check 实测：4 小时里生成速度 25→7→1.7 tok/s 崩塌，
    # ModelOutput/KV 循环引用等 gc 分代回收、跨题显存池累积没人主动清。
    # 每题收尾显式释放 + 还池（每题 <10ms，换速度不再单调下坡）。
    past = cur = o = None
    if torch.cuda.is_available():
        torch.cuda.empty_cache()
    text = tok.decode(torch.tensor(out_ids), skip_special_tokens=True)
    return text, len(out_ids), early


# ---------- 答案提取（AA + simple-evals 口径） ----------
def _norm_resp(s):
    """simple-evals normalize_response 的文本子集：剥 markdown/LaTeX 干扰。"""
    return (s.replace("**", "")
             .replace("$\\boxed{", "").replace("}$", "")
             .replace("\\boxed{", "")
             .replace("$\\text{", "").replace("\\mathrm{", "")
             .replace("$", "").strip())


_◆PATTERNS = [
    (r"(?i)answer[ \t]*[:：][ \t]*\$?([A-D])(?![A-Za-z])", "answer_colon"),
    (r"(?i)答案[ \t]*[:：][ \t]*([A-D])(?![A-Za-z])", "cn_daan"),
    (r"(?i)回答[ \t]*[:：][ \t]*([A-D])(?![A-Za-z])", "cn_huida"),
    (r"(?i)answer\s+is\s*[\(（]?([A-D])(?![A-Za-z])", "answer_is"),
    (r"(?i)[(\[（][ \t]*([A-D])[ \t]*[)\]）]", "bracketed"),
]


def extract_mc(resp):
    """多阶段选择题答案提取 → (pred, method)。

    AA 顺序：单字母/首行字母 → 正式 "Answer: X"（含中文）→ 后备格式；
    12-13 关键修正：**删掉 \\b[A-D]\\b 裸字母兜底**（英文冠词 "A" 会被误判
    为答案 A，制造假正确）；行首字母兜底要求紧跟标点（"B." / "B)"）。"""
    if not resp or not resp.strip():
        return "", "empty"
    s = _norm_resp(resp)
    core = s.strip().strip("()（）[]【】 \t。.").strip()
    if len(core) == 1 and core.upper() in "ABCD":
        return core.upper(), "bare_letter"
    first = s.split("\n", 1)[0].strip()
    m = re.match(r"^[(\[（]{0,2}([A-D])[)\]）.:：][ \t]*", first)
    if m:
        return m.group(1).upper(), "first_line_letter"
    for pat, name in _◆PATTERNS:
        m = re.search(pat, s)
        if m:
            return m.group(1).upper(), name
    # 行首字母 + 标点（不带标点的一律不认，避免冠词/正文列表误判）
    m = re.search(r"(?m)^[ \t]*(?:\(|（)?([A-D])(?:\)|）|\.|:|：)(?=[ \t]|$)", s)
    if m:
        return m.group(1).upper(), "line_letter"
    return "", "none"


# ---------- A1: Tiny-IFEval-33（strict 主指标 + loose 上界） ----------
def _loose_variants(resp):
    """IFBench test_instruction_following_loose 同款 8 变体。"""
    lines = resp.split("\n")
    base = [resp,
            "\n".join(lines[1:]).strip(),
            "\n".join(lines[:-1]).strip(),
            "\n".join(lines[1:-1]).strip()]
    return [x for x in base + [v.replace("*", "") for v in base] if x.strip()]


def _ifeval_check(inst_id, kwargs, resp, prompt):
    """单条指令判定：返回 (ok_strict, ok_loose)。判定器异常记 False 并透出。"""
    from instructions_registry import INSTRUCTION_DICT
    inst = INSTRUCTION_DICT[inst_id](inst_id)
    try:
        inst.build_description(**kwargs)
    except TypeError:
        inst.build_description(**{k: v for k, v in kwargs.items() if v is not None})
    try:                                  # IFBench：带 prompt 依赖的指令补注入
        args = inst.get_instruction_args()
        if args and "prompt" in args:
            inst.build_description(prompt=prompt)
    except NotImplementedError:
        pass
    ok_strict = bool(inst.check_following(resp))
    ok_loose = ok_strict or any(
        inst.check_following(v) for v in _loose_variants(resp))
    return ok_strict, ok_loose


def run_ifeval(gen_fn, render, limit=0, tok_budget=0, repeat=1, max_new=None,
               seed=0, rlog=None, n_ctx=None):
    rows = [json.loads(l) for l in
            (ASSETS / "ifeval_33.jsonl").open(encoding="utf-8")]
    if limit:
        rows = random.Random(seed).sample(rows, min(limit, len(rows)))
    max_new = max_new or IFEval_MAX_NEW_DEFAULT

    items = []
    out_lens, tok_lens, refusals = [], [], 0
    # 12-14 教训：mmlu0 跑 2 小时无任何输出，退化只能靠 py-spy 现场考古。
    # 段内每 20 题打一行进度+均速（打在本题生成前，崩了也知道做到哪）。
    t_seg = time.time()
    for _qi, r in enumerate(rows):
        if _qi % 20 == 0:
            el = time.time() - t_seg
            print(f"[ifeval] q{_qi}/{len(rows)} "
                  f"avg {el / max(_qi, 1):.1f}s/q", flush=True)
        reps = []
        for _rep in range(repeat):
            resp, err = _gen_guarded(gen_fn, render(r["prompt"]), max_new)
            usage = getattr(gen_fn, "last_usage", None) or {}
            if err is not None or resp is None:
                reps.append({"outcome": "error", "resp": "",
                             "tokens": 0, "finish": "error"})
                if rlog:
                    rlog.write("ifeval", r["key"], r["prompt"], "",
                               {"error": repr(err)[:200]})
                continue
            tok_n = usage.get("completion_tokens")
            if not tok_n:
                tok_n = max(1, len(resp) // 3)
            finish = usage.get("finish_reason") or ""
            raw = resp                       # 原始输出全量落盘；判定只看剥离思考后的最终回答
            resp, think_chars = strip_think(raw)
            refused = bool(REFUSAL_PAT.search(resp))
            per_s, per_l = [], []
            for iid, kw in zip(r["instruction_id_list"], r["kwargs"]):
                try:
                    ok_s, ok_l = _ifeval_check(iid, kw, resp, r["prompt"])
                except Exception:  # noqa: BLE001 —— 判定器边角：记 fail 不崩
                    ok_s, ok_l = False, False
                per_s.append(ok_s)
                per_l.append(ok_l)
            all_s = all(per_s) if per_s else False
            all_l = all(per_l) if per_l else False
            # v2.1：空回答 / 退化输出先于「通过」判定——IFEval 官方判定器对空串的
            # 语言、句数上限类约束返回 True，循环重复输出也能碰瓷格式约束
            # （v2.0 基线 9 条「通过」里 4 条如此）。官方口径并列上报。
            # 未通过约束且带拒答话术的仍记 unanswered（弃权），与 v2.0 一致。
            empty = not resp.strip()
            degen = (not empty) and is_degenerate(resp)
            d16 = None if empty else round(distinct_k_ratio(resp.strip(), 16), 4)
            outcome = ("unanswered" if empty
                       else "degenerate" if degen
                       else "correct" if all_s
                       else "unanswered" if refused
                       else "incorrect")
            reps.append({"outcome": outcome, "resp": raw, "tokens": int(tok_n),
                         "finish": finish, "all_s": all_s, "all_l": all_l,
                         "per_s": per_s, "per_l": per_l, "refused": refused,
                         "degen": degen, "d16": d16, "think_chars": think_chars,
                         "prompt_tokens": usage.get("prompt_tokens")})
            out_lens.append(len(raw))
            tok_lens.append(int(tok_n))
            refusals += int(refused)
            if rlog:
                rlog.write("ifeval", r["key"], r["prompt"], raw,
                           {"tokens": int(tok_n), "finish": finish,
                            "strict": all_s, "loose": all_l,
                            "degen": degen, "d16": d16, "outcome": outcome,
                            "think_chars": think_chars})
        items.append({"key": r["key"], "reps": reps})

    # 汇总（item 级：重复内取均值；CI：repeat==1 用 Wilson，>1 用 bootstrap）
    n_items = len(items)
    live = [x for it in items for x in it["reps"] if x["outcome"] != "error"]

    def _rate(pred):     # item 级通过比例的均值
        return round(sum(sum(1.0 for x in it["reps"] if pred(x)) /
                         max(1, len(it["reps"])) for it in items) / max(1, n_items), 4)

    def _valid(x):
        return x["outcome"] not in ("error", "unanswered", "degenerate")

    scores = [sum(1.0 for x in it["reps"] if x["outcome"] == "correct") /
              max(1, len(it["reps"])) for it in items]
    outcomes_all = [x["outcome"] for it in items for x in it["reps"]]
    if repeat == 1:
        base = score_summary(outcomes_all)
        ci = wilson_ci(base["correct"], base["n"])
        ci_method = "wilson"
    else:
        ci = boot_ci_mean(scores, seed=seed)
        base = score_summary(outcomes_all)
        ci_method = "bootstrap_item"
    strict_instr = [ok for x in live for ok in x.get("per_s", [])]
    loose_instr = [ok for x in live for ok in x.get("per_l", [])]
    strict_valid = [ok for x in live if _valid(x) for ok in x.get("per_s", [])]
    exc = [x for x in live if x["finish"] == "length"]
    pairs = [(0.0 if x["outcome"] != "correct" else 1.0, len(x["resp"]))
             for x in live]
    adj, raw, med_len = len_adj_score(pairs)

    out = {
        "n": n_items, "repeat": repeat, "max_new": max_new,
        **{k: v for k, v in base.items() if k not in ("ci95", "ci95_method")},
        "ci95": ci, "ci95_method": ci_method,
        # 主口径（v2.1）：空回答与退化输出不计通过
        "acc_mean_per_item": round(sum(scores) / max(1, len(scores)), 4),
        "prompt_strict_acc": _rate(lambda x: x["outcome"] == "correct"),
        "prompt_loose_acc": _rate(lambda x: _valid(x) and bool(x.get("all_l"))),
        # 官方口径并列：不剔退化，仅空回答不算过（与公开数字可比时看这两列）
        "prompt_strict_acc_official": _rate(lambda x: bool(x.get("all_s"))),
        "prompt_loose_acc_official": _rate(lambda x: bool(x.get("all_l"))),
        "passes_among_degenerate": sum(1 for x in live if x.get("degen") and x.get("all_s")),
        "empty_responses": sum(1 for x in live if x["outcome"] == "unanswered"
                               and not x["resp"].strip()),
        "instruction_acc": round(sum(strict_instr) / max(1, len(strict_instr)), 4),
        "instruction_acc_loose": round(sum(loose_instr) / max(1, len(loose_instr)), 4),
        "instruction_acc_valid": round(sum(strict_valid) / max(1, len(strict_valid)), 4),
        "truncated": len(exc),
        "early_stopped": sum(1 for x in live if x["finish"] == "early_stop_degenerate"),
        "len_adj": {"acc": adj, "raw_acc": raw, "median_chars": med_len,
                    **LEN_ADJ},
        "verbosity": _verbosity_stats(out_lens, refusals, tok_lens),
        "degeneracy_rule": dict(DEGENERACY_RULE),
    }
    if tok_budget:
        passed_b = sum(1 for it in items for x in it["reps"]
                       if x["outcome"] == "correct" and x["tokens"] <= tok_budget)
        out["tok_budget"] = tok_budget
        out["over_budget"] = sum(1 for it in items for x in it["reps"]
                                 if x["tokens"] > tok_budget)
        out["prompt_strict_acc_budgeted"] = round(
            passed_b / max(1, sum(len(it["reps"]) for it in items)), 4)
    if n_ctx:
        at_risk = sum(1 for it in items for x in it["reps"]
                      if (x.get("prompt_tokens") or 0) + max_new > n_ctx)
        out["prompt_at_risk"] = at_risk
    out["details"] = [
        {"key": it["key"],
         "outcomes": [x["outcome"] for x in it["reps"]],
         "official": [bool(x.get("all_s")) and bool(x["resp"].strip())
                      if x["outcome"] != "error" else False for x in it["reps"]],
         "degen": [x.get("degen") for x in it["reps"]],
         "d16": [x.get("d16") for x in it["reps"]],
         "resp_heads": [x["resp"][:80] for x in it["reps"]]}
        for it in items]
    return out


# ---------- A2: Tiny-MMLU-100（5-shot + 0-shot，选项按题重排） ----------
_FEWSHOT_ANS_RE = re.compile(r"Answer: [A-D]\n\n")
_FEWSHOT_CUR_RE = re.compile(
    r"^(.*)\nA\. (.*)\nB\. (.*)\nC\. (.*)\nD\. (.*)\nAnswer:$", re.S)


def split_fewshot(prompt):
    """拆 tiny_mmlu 的 input_formatted → (示例段, 当前题面, 四个选项)。

    结构固定为「说明 + 5 个带答案的示例 + 当前题 + Answer:」（12-13 实测 100/100
    可解析，选项无换行）。解析不出返回 None，调用方回退为不重排。"""
    hits = [m.end() for m in _FEWSHOT_ANS_RE.finditer(prompt)]
    if not hits:
        return None
    m = _FEWSHOT_CUR_RE.match(prompt[hits[-1]:])
    if not m:
        return None
    return prompt[:hits[-1]], m.group(1), [m.group(i) for i in range(2, 6)]


def option_perm(n, seed_key):
    """按题固定种子的选项排列：新位置 i 放原选项 perm[i]（GPQA 式，消位置偏好）。

    每题种子独立 → 结果与 --limit / 运行顺序无关，可复现。统计抽样用固定种子。"""
    perm = list(range(n))
    random.Random(seed_key).shuffle(perm)
    return perm


def run_mmlu(gen_fn, render, limit=0, tok_budget=0, repeat=1, max_new=None, seed=0,
             rlog=None, n_ctx=None, shuffle=OPTION_SHUFFLE_DEFAULT, mode="5shot",
             task_tag="mmlu"):
    """mode="5shot"：原始 harness 口径（带答案示例 + 「Answer:」续写）；
    mode="0shot"：simple-evals 口径（「先想再答，末行 Answer: $LETTER」）。
    两种题面都整体经 render（对话模板 / 裸）。qid 一律取自未重排的原始
    input_formatted——重排不改变题目身份。"""
    import pandas as pd
    df = pd.read_parquet(ASSETS / "tiny_mmlu" / "all" / "test-00000-of-00001.parquet")
    if limit:
        df = df.sample(n=min(limit, len(df)), random_state=seed)
    max_new = max_new or MMLU_MAX_NEW_DEFAULT
    chance = 0.25                     # 4 选 1 机会基线（AA：报机会并看 CI 下界）

    items = []
    out_lens, tok_lens, refusals = [], [], 0
    n_shuffled = n_skip = 0
    t_seg = time.time()
    for idx, row in enumerate(df.itertuples(index=False)):
        if idx % 20 == 0:
            el = time.time() - t_seg
            print(f"[mmlu:{task_tag}] q{idx}/{len(df)} "
                  f"avg {el / max(idx, 1):.1f}s/q", flush=True)
        raw = row.input_formatted
        qid = hashlib.sha256(raw.encode("utf-8")).hexdigest()[:10]
        try:
            ans_idx = int(row.answer)
        except (TypeError, ValueError):
            ans_idx = -1
        ans = "ABCD"[ans_idx] if 0 <= ans_idx <= 3 else str(row.answer).strip().upper()[:1]
        choices = [str(c) for c in list(row.choices)]
        question = str(row.question)
        if mode == "0shot":
            prompt = MMLU0_TEMPLATE.format(
                Question=question, A=choices[0], B=choices[1],
                C=choices[2], D=choices[3])
            if shuffle:
                perm = option_perm(4, f"{seed}:{qid}")
                prompt = MMLU0_TEMPLATE.format(
                    Question=question, **{L: choices[perm[i]] for i, L in enumerate("ABCD")})
                ans_idx = perm.index(ans_idx)
                ans = "ABCD"[ans_idx]
                n_shuffled += 1
        else:
            prompt = raw
            if shuffle:
                sp = split_fewshot(raw)
                same = bool(sp) and (
                    sp[1].strip() == question.strip() and len(sp[2]) == len(choices) and
                    all(o.strip() == c.strip() for o, c in zip(sp[2], choices)))
                if not same:
                    n_skip += 1        # 解析不出或与数据列不一致：不冒充，保持原序
                else:
                    perm = option_perm(4, f"{seed}:{qid}")
                    head = sp[0]
                    prompt = (head + question + "\n" +
                              "\n".join(f"{'ABCD'[i]}. {choices[perm[i]]}"
                                        for i in range(len(choices))) + "\nAnswer:")
                    ans_idx = perm.index(ans_idx)
                    ans = "ABCD"[ans_idx]
                    n_shuffled += 1
        reps = []
        for _rep in range(repeat):
            resp, err = _gen_guarded(gen_fn, render(prompt), max_new)
            usage = getattr(gen_fn, "last_usage", None) or {}
            if err is not None or resp is None:
                reps.append({"outcome": "error", "pred": "", "method": "error",
                             "tokens": 0})
                if rlog:
                    rlog.write("mmlu", qid, prompt, "",
                               {"error": repr(err)[:200], "ans": ans})
                continue
            tok_n = usage.get("completion_tokens") or max(1, len(resp) // 3)
            raw = resp                       # 同 IFEval：落盘原文，判定剥离思考
            resp, think_chars = strip_think(raw)
            pred, method = extract_mc(resp)
            refused = bool(REFUSAL_PAT.search(resp))
            empty = not resp.strip()
            degen = (not empty) and is_degenerate(resp)
            d16 = None if empty else round(distinct_k_ratio(resp.strip(), 16), 4)
            outcome = ("unanswered" if empty
                       else "degenerate" if degen
                       else "correct" if pred == ans
                       else "unanswered" if (not pred or refused)
                       else "incorrect")
            reps.append({"outcome": outcome, "pred": pred, "method": method,
                         "tokens": int(tok_n), "refused": refused,
                         "degen": degen, "d16": d16, "think_chars": think_chars,
                         "finish": usage.get("finish_reason") or "",
                         "prompt_tokens": usage.get("prompt_tokens"),
                         "resp_len": len(raw), "resp_head": resp[:80]})
            out_lens.append(len(raw))
            tok_lens.append(int(tok_n))
            refusals += int(refused)
            if rlog:
                rlog.write(task_tag, qid, prompt, raw,
                           {"tokens": int(tok_n), "pred": pred, "ans": ans,
                            "method": method, "prompt_tokens":
                                usage.get("prompt_tokens"),
                            "degen": degen, "d16": d16, "outcome": outcome,
                            "think_chars": think_chars,
                            "finish": usage.get("finish_reason")})
        items.append({"qid": qid, "idx": idx, "subject": row.subject,
                      "ans": ans, "reps": reps,
                      "prompt_tokens": None})

    n_items = len(items)
    scores = [sum(1.0 for x in it["reps"] if x["outcome"] == "correct") /
              max(1, len(it["reps"])) for it in items]
    outcomes_all = [x["outcome"] for it in items for x in it["reps"]]
    base = score_summary(outcomes_all)
    ci = (wilson_ci(base["correct"], base["n"]) if repeat == 1
          else boot_ci_mean(scores, seed=seed))
    pairs = [(0.0 if x["outcome"] != "correct" else 1.0, x.get("resp_len", 1))
             for it in items for x in it["reps"] if x["outcome"] != "error"]
    adj, raw, _ml = len_adj_score(pairs, {**LEN_ADJ, "base_chars": 40,
                                          "step_chars": 60})   # 选择题短答专用档
    methods, pred_dist = {}, {}
    for it in items:
        for x in it["reps"]:
            methods[x["method"]] = methods.get(x["method"], 0) + 1
            pred_dist[x["pred"] or "none"] = pred_dist.get(x["pred"] or "none", 0) + 1
    out = {
        "n": n_items, "repeat": repeat, "max_new": max_new, "mode": mode,
        **{k: v for k, v in base.items() if k not in ("ci95", "ci95_method")},
        "ci95": ci, "ci95_method": "wilson" if repeat == 1 else "bootstrap_item",
        "acc": base["acc"],
        "chance": chance,
        "above_chance_95": ci[0] > chance,
        "len_adj": {"acc": adj, "raw_acc": raw, "params": "short-answer",
                    "note": "选择题短答档：base=40/step=60/pen=0.0299（参考列）"},
        "extract_methods": methods,
        "pred_dist": pred_dist,     # 位置偏好的直接证据（重排后应接近均匀）
        "option_shuffle": {"enabled": bool(shuffle), "applied": n_shuffled,
                           "skipped": n_skip},
        "truncated": sum(1 for it in items for x in it["reps"]
                         if x.get("finish") == "length"),
        "early_stopped": sum(1 for it in items for x in it["reps"]
                             if x.get("finish") == "early_stop_degenerate"),
        "verbosity": _verbosity_stats(out_lens, refusals, tok_lens),
        "degeneracy_rule": dict(DEGENERACY_RULE),
    }
    if tok_budget:
        passed_b = sum(1 for it in items for x in it["reps"]
                       if x["outcome"] == "correct" and x["tokens"] <= tok_budget)
        out["tok_budget"] = tok_budget
        out["over_budget"] = sum(1 for it in items for x in it["reps"]
                                 if x["tokens"] > tok_budget)
        out["acc_budgeted"] = round(
            passed_b / max(1, sum(len(it["reps"]) for it in items)), 4)
    if n_ctx:
        out["prompt_at_risk"] = sum(
            1 for it in items for x in it["reps"]
            if (x.get("prompt_tokens") or 0) + max_new > n_ctx)
    else:
        out["prompt_at_risk"] = None
    out["details"] = [
        {"qid": it["qid"], "idx": it["idx"], "subject": it["subject"],
         "ans": it["ans"],
         "outcomes": [x["outcome"] for x in it["reps"]],
         "preds": [x["pred"] for x in it["reps"]],
         "methods": [x["method"] for x in it["reps"]],
         "degen": [x.get("degen") for x in it["reps"]],
         "d16": [x.get("d16") for x in it["reps"]],
         "resp_heads": [x.get("resp_head", "") for x in it["reps"]]}
        for it in items]
    return out


# ---------- B: held-out PPL + BPB（v2.1 重做） ----------
_SRC_RE = re.compile(r'"source"\s*:\s*"([^"]{1,120})"')


def ppl_picks(tail, want, cache_name="ppl_index.json"):
    """PPL 留出集抽样（v2.1）：每个来源取其所在区块**尾部 tail 比例**，来源间等额，
    固定种子。返回 (picks, meta)，picks = [(source, byte_offset)] 按来源轮转排列。

    为什么是「各来源块的尾部」：public_corpus.jsonl 按来源顺序分块存放
    （12-13 实测：UltraData-SFT-Agent 0–32%、ToolMind 32–66%、SSR-RCoT 66–68%、
    Llama-Nemotron-VLM 68%–99%），训练（planix_train.load_texts）从文件头顺序
    取数。v2.0 的留出集取文件头 2000 篇——正是训练区，且全是逐字相同的 system
    prompt 开头；而「整个文件的尾部」又只有 VLM 一个来源，测不出训练对同类
    数据的影响。各块尾部同来源、训练不触碰（训练脚本有 80% 硬闸）。
    索引缓存 tmp/kd/ppl_index.json 按 (size, mtime, tail) 失效。"""
    path = TMP_KD / "public_corpus.jsonl"
    cache = TMP_KD / cache_name
    st = path.stat()
    tail = round(float(tail), 4)
    if cache.exists():
        try:
            c = json.loads(cache.read_text(encoding="utf-8"))
            # picks 按来源轮转排列 → 取前 want 个仍是等额分层；缓存条数够用才命中
            if (c.get("size") == st.st_size and c.get("mtime") == int(st.st_mtime)
                    and c.get("tail") == tail and len(c.get("picks") or []) >= want):
                return [tuple(x) for x in c["picks"][:want]], c
        except (ValueError, KeyError, TypeError, OSError):
            pass

    def _src(line):
        m = _SRC_RE.search(line[:300].decode("utf-8", errors="replace"))
        return m.group(1) if m else "<unknown>"

    # 第一遍：来源布局（同来源连续行合并成块），全文件约 20 秒
    marks, rows = [], {}
    with path.open("rb") as f:
        while True:
            off = f.tell()
            line = f.readline()
            if not line:
                break
            s = _src(line)
            rows[s] = rows.get(s, 0) + 1
            if not marks or marks[-1][0] != s:
                marks.append((s, off))
    marks.append(("<end>", st.st_size))
    span, last_block = {}, {}
    for (s, a), (_, b) in zip(marks, marks[1:]):
        span[s] = span.get(s, 0) + (b - a)
        last_block[s] = (a, b)
    holdout = {}
    for s, (a, b) in last_block.items():
        h = max(a, b - int(span[s] * tail))   # 最后一块不足 20% 字节时取整块
        holdout[s] = [h, b]

    # 第二遍：只读各来源留出区，每 3 行取 1 个候选
    by = {}
    with path.open("rb") as f:
        for s, (h, b) in holdout.items():
            f.seek(h)
            f.readline()                       # 丢弃截断的半行
            i = 0
            while f.tell() < b:
                off = f.tell()
                line = f.readline()
                if not line:
                    break
                i += 1
                if i % 3:
                    continue
                by.setdefault(_src(line), []).append(off)
    rng = random.Random(0)                 # 统计抽样用固定种子
    srcs = sorted(by)
    for v in by.values():
        rng.shuffle(v)
    picks = []
    while len(picks) < want and srcs:
        nxt = []
        for s in srcs:
            if by[s] and len(picks) < want:
                picks.append((s, by[s].pop()))
            if by[s]:
                nxt.append(s)
        srcs = nxt
    meta = {"size": st.st_size, "mtime": int(st.st_mtime), "tail": tail,
            "candidates": {s: len(v) for s, v in by.items()},
            "n_sources": len(by),
            "layout_rows": rows,               # 各来源总行数
            "holdout_ranges": holdout,         # 各来源留出区 [起, 止) 字节偏移
            "train_source": marks[0][0]}       # 训练从文件头取数 = 首个来源
    try:
        cache.write_text(json.dumps({**meta, "picks": [list(p) for p in picks]},
                                    ensure_ascii=False), encoding="utf-8")
    except OSError:
        pass
    return picks, meta


def run_ppl(model, tok, docs=2000, seqlen=512, tail=PPL_TAIL_DEFAULT, seed=0):
    """留出集 PPL / BPB（v2.1）。三处修正：
    - 带 BOS：v2.0 add_special_tokens=False，同段英文 PPL 2.70 → 82.96；
    - 语料见 ppl_picks；长文档取按偏移固定种子的随机窗口（文档开头清一色
      system prompt）；
    - bpb 分母 = 实际计分 token 解码后的字节数（v2.0 用未截断全文 bytes，
      把 bpb 压低了一个数量级）。"""
    picks, pmeta = ppl_picks(tail, docs)
    bos = getattr(tok, "bos_token_id", None)
    path = TMP_KD / "public_corpus.jsonl"
    total_nll, total_tok, total_bytes, n_used = 0.0, 0, 0, 0
    per_src = {}
    doc_ids = []          # 留出集指纹按「选用的文档」算（v2.2）：不同分词器下过短文档数
                          # 不同，按实际使用算会让同一留出集的 sha 因壳而异
    with path.open("rb") as f:
        for src, off in picks:
            f.seek(off)
            try:
                r = json.loads(f.readline().decode("utf-8"))
            except (ValueError, UnicodeDecodeError):
                continue
            doc_ids.append(str(r.get("id", off)))
            parts = [m.get("content") for m in r.get("messages") or []
                     if isinstance(m.get("content"), str)]
            if not parts:
                continue
            ids = tok("\n".join(parts), add_special_tokens=False)["input_ids"]
            if len(ids) < 32:
                continue
            if len(ids) > seqlen:
                start = random.Random(f"{seed}:{off}").randint(0, len(ids) - seqlen)
                ids = ids[start:start + seqlen]
            if isinstance(bos, int):
                ids = [bos] + ids
            inp = torch.tensor([ids], device=model.device)
            with torch.no_grad():
                out = model(input_ids=inp, labels=inp, use_cache=False)
            n = len(ids) - 1
            nb = len(tok.decode(ids[1:], skip_special_tokens=False).encode("utf-8"))
            nll = out.loss.item() * n
            total_nll += nll
            total_tok += n
            total_bytes += nb
            n_used += 1
            acc = per_src.setdefault(src, [0.0, 0, 0, 0])
            acc[0] += nll
            acc[1] += n
            acc[2] += nb
            acc[3] += 1
            if n_used % 200 == 0:
                print(f"    [ppl] {n_used}/{len(picks)} docs "
                      f"ppl={math.exp(total_nll / max(1, total_tok)):.2f}", flush=True)
    ppl = math.exp(total_nll / max(1, total_tok))
    by_source = {s: {"docs": a[3], "tokens": a[1],
                     "ppl": round(math.exp(a[0] / max(1, a[1])), 3),
                     "bpb": round((a[0] / math.log(2)) / max(1, a[2]), 4)}
                 for s, a in sorted(per_src.items())}
    train_src = pmeta.get("train_source")
    return {
        "docs": n_used, "tokens": total_tok, "bytes": total_bytes,
        "ppl": round(ppl, 3), "bpb": round((total_nll / math.log(2)) / max(1, total_bytes), 4),
        "corpus": {"file": "public_corpus.jsonl", "tail_frac": pmeta["tail"],
                   "seqlen": seqlen, "bos": bos,
                   "holdout": "tail of each source block",
                   "stratify": "equal per source", "n_sources": pmeta["n_sources"]},
        "train_source": train_src,
        # 训练同来源的留出 PPL：对「训练是否伤了同类能力」最敏感的一列
        "ppl_train_source": (by_source.get(train_src) or {}).get("ppl"),
        "docs_sha": hashlib.sha256(",".join(doc_ids).encode("utf-8")).hexdigest()[:12],
        "by_source": by_source,
    }


# ---------- C: single-stream 延迟协议 ----------
def run_latency(model, tok, render, max_new=64, rounds=3):
    """HF 侧口径对齐 HTTP：两测相消 prefill、预热、3 轮取中位。
    （老版 decode_tps=max_new/含prefill墙钟 → 系统性低估。）
    12-13：同 gen() 改自写贪心解码（防 loop 变体碎片 OOM）。
    v2.1：提示词同样经 render（与能力评估、端侧真实用法同一输入形态）。"""

    def sync():
        if torch.cuda.is_available():
            torch.cuda.synchronize()

    def once(prompt):
        ids = tok(render(prompt), return_tensors="pt",
                  add_special_tokens=False).input_ids.to(model.device)
        past, cur, t1 = None, ids, None
        stateful = bool(getattr(model, "_is_stateful", False))
        t0 = time.time()
        with torch.no_grad():
            for step in range(max_new):
                if stateful:      # RWKV-7 等：state 而非 past_key_values（同 gen()）
                    o = model(input_ids=cur, state=past, use_cache=True)
                    past = o.state
                else:
                    o = model(input_ids=cur, past_key_values=past, use_cache=True)
                    past = o.past_key_values
                nxt = o.logits[:, -1, :].argmax(-1, keepdim=True)
                cur = nxt
                if step == 0:
                    sync()
                    t1 = time.time() - t0
                if step % 8 == 7:
                    torch.cuda.empty_cache()
        sync()
        tn = time.time() - t0
        return t1, max(max_new - 1, 1) / max(1e-6, tn - t1)

    once(BENCH_PROMPTS[0])          # 预热
    first, dec = [], []
    for _r in range(rounds):
        for p in BENCH_PROMPTS:
            t1, d = once(p)
            first.append(t1)
            dec.append(d)
    return {
        "first_token_p50_ms": round(statistics.median(first) * 1000, 1),
        "decode_tps_p50": round(statistics.median(dec), 2),
        "decode_tps_min": round(min(dec), 2),
        "rounds": rounds,
        "kv_bytes_per_token": kv_bytes_per_token(model),
    }


def kv_bytes_per_token(model):
    """纯公式：KV 层数 × KV 头 × head_dim × 2 × 1 位宽字节。

    kv_share（跨迭代共享）时第二轮不写 KV → 有效 KV 层数减半。
    12-17：loop 包装器（PlanixLoopConfig）的尺寸放在 base_config 字典里，
    这里做兜底（否则 loop 变体的 kv_bytes_per_token 恒为 null）；
    口径仍是「逻辑层总数 × KV 头 × head_dim × 2(K/V) × 2B(bf16)」，
    与 12-13 底座结果（std-lfm2.5-350m=32768）保持可比。
    """
    cfg = model.config
    base = getattr(cfg, "base_config", None) or {}
    n_layers = getattr(cfg, "num_hidden_layers", 0) or \
        base.get("num_hidden_layers", 0)
    if getattr(cfg, "kv_share", False):
        n_layers = n_layers // 2
    n_kv = getattr(cfg, "num_key_value_heads", None) or \
        base.get("num_key_value_heads") or \
        getattr(getattr(cfg, "text_config", None), "num_key_value_heads", None)
    head_dim = getattr(cfg, "head_dim", None) or base.get("head_dim")
    hidden = getattr(cfg, "hidden_size", None) or base.get("hidden_size")
    n_heads = getattr(cfg, "num_attention_heads", None) or \
        base.get("num_attention_heads")
    if head_dim is None and hidden and n_heads:
        head_dim = hidden // n_heads
    if not (n_layers and n_kv and head_dim):
        return None
    return n_layers * n_kv * head_dim * 2 * 2      # bf16=2 字节


def _protocol(args, server_props=None, render_props=None, early_stop=None):
    return {
        "eval_version": EVAL_VERSION,
        "decode_impl": DECODE_IMPL,
        "scorer_sha": _sha256_head(Path(__file__).resolve()),
        "temperature": args.temperature,
        "repeat": args.repeat,
        "ifeval_max_tokens": args.ifeval_max_tokens,
        "mmlu_max_tokens": args.mmlu_max_tokens,
        "mmlu0_max_tokens": args.mmlu0_max_tokens,
        # ---- v2.1 新增指纹：任一项不同即不可比 ----
        "prompt_render": render_props,
        "trust_remote_code": bool(getattr(args, "trust_remote_code", False)),
        "option_shuffle": not args.no_shuffle_options,
        "degeneracy_rule": (f"{DEGENERACY_RULE['metric']}<{DEGENERACY_RULE['threshold']}"
                            f",len>={DEGENERACY_RULE['min_chars']}"),
        "ppl_corpus": {"tail_frac": args.ppl_tail, "docs": args.ppl_docs,
                       "bos": True, "holdout": "tail of each source block",
                       "stratify": "equal per source"},
        "degen_early_stop": early_stop,
        "tok_budget": args.tok_budget,
        "seed": args.seed,
        "limit": args.limit,
        "datasets": {
            "ifeval_33_sha": _sha256_head(ASSETS / "ifeval_33.jsonl"),
            "tiny_mmlu_sha": _sha256_head(
                ASSETS / "tiny_mmlu" / "all" / "test-00000-of-00001.parquet"),
        },
        "server": server_props,
        "created": time.strftime("%Y-%m-%dT%H:%M:%S"),
    }


def _save_partial(out_dir, name, result):
    """每段完成即在 finally 里落盘（12-14：手机 Spark 全量 20 分钟因为最后
    latency 段 RemoteDisconnected 崩溃，整轮 json 丢失、只能从日志里爬数字；
    RWKV-7 也栽过一次同类。这里保证已完成的段永远有文件可读。"""
    try:
        out_dir.mkdir(parents=True, exist_ok=True)
        (out_dir / f"{name}.json").write_text(
            json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    except Exception as e:      # noqa: BLE001
        print(f"[warn] partial save failed: {e!r}", flush=True)


def _print_task(name, tag, r):
    if "prompt_strict_acc" in r:
        print(f"[{name}] {tag} strict={r['prompt_strict_acc']} (CI {r['ci95']}) "
              f"official={r['prompt_strict_acc_official']} loose={r['prompt_loose_acc']} "
              f"degen={r['degenerate_rate']} degen_pass={r['passes_among_degenerate']} "
              f"empty={r['empty_responses']} net={r['net']} "
              f"refused={r['refusal_or_abstain_rate']} trunc={r['truncated']}", flush=True)
    else:
        print(f"[{name}] {tag} acc={r['acc']} (CI {r['ci95']}, chance={r['chance']}, "
              f"above_chance={r['above_chance_95']}) degen={r['degenerate_rate']} "
              f"net={r['net']} methods={r['extract_methods']} pred={r['pred_dist']} "
              f"shuffle={r['option_shuffle']}", flush=True)


def _write_latency(path, lat, name):
    """--only-latency：把延迟写回已有 <name>.json（两种后端共用）。"""
    if not path.exists():
        raise SystemExit(f"--only-latency：{path.name} 不存在，先跑能力评估")
    d = json.loads(path.read_text(encoding="utf-8"))
    d["latency"] = lat
    d.setdefault("meta", {})["latency_updated"] = time.strftime("%Y-%m-%dT%H:%M:%S")
    path.write_text(json.dumps(d, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[{name}] latency={lat} 已写回 {path.name}", flush=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--variant")
    ap.add_argument("--std-model")
    ap.add_argument("--skip-eval", action="store_true", help="跳过 IFEval/MMLU")
    ap.add_argument("--cpu", action="store_true",
                    help="强制 CPU（12-11 实测：350M CPU 58.5 tok/s > 被老师线抢占的 GPU 15 tok/s，且不抢卡）")
    ap.add_argument("--ppl-docs", type=int, default=2000)
    ap.add_argument("--backend", choices=["hf", "http"], default="hf",
                    help="http=任意 OpenAI 兼容 llama-server（端侧经 adb forward），"
                         "评分器与推理后端解耦；此模式 PPL/BPB 记 null（数值轴留 HF）")
    ap.add_argument("--base-url", default="http://127.0.0.1:8080")
    ap.add_argument("--http-api", choices=["completions", "chat"],
                    default="completions",
                    help="http 后端协议：completions=llama.cpp 纯续写（默认）；"
                         "chat=OpenAI chat（手机 App LocalOpenAiServer，模板在服务端套）")
    ap.add_argument("--srv-model", default="model", help="server 侧模型名（llama.cpp 不校验）")
    ap.add_argument("--allow-remote", action="store_true",
                    help="允许非回环目标（默认拒绝，防 SSRF，同 gen_api 显式放行纪律）")
    ap.add_argument("--name", help="结果名（http 模式默认 http-<host_port>）")
    ap.add_argument("--tok-budget", type=int, default=0,
                    help="AA 手机口径：单条输出 token 超预算=算错（建议=decode_tps×60）；0=关")
    ap.add_argument("--temperature", type=float, default=0.0,
                    help="采样温度（AA：非推理模型 0；推理模型 0.6）。写进协议指纹")
    ap.add_argument("--repeat", type=int, default=1,
                    help="每个题重复生成次数（AA 重复 3-5 次；>1 时 CI 用 bootstrap）")
    ap.add_argument("--seed", type=int, default=0, help="子集抽样/CI 随机种子（可复现）")
    ap.add_argument("--ifeval-max-tokens", type=int, default=IFEval_MAX_NEW_DEFAULT,
                    help="IFEval 单条生成上限（12-13：512 使 300-500 词题面物理不可能）")
    ap.add_argument("--mmlu-max-tokens", type=int, default=MMLU_MAX_NEW_DEFAULT)
    ap.add_argument("--limit", type=int, default=0,
                    help="冒烟：每个任务只跑 N 条（按 --seed 随机抽样，非 head 截断）")
    ap.add_argument("--skip-latency", action="store_true",
                    help="跳过延迟测量（12-13 并行批次用：能力分可并行，latency 必须独占 GPU）")
    ap.add_argument("--only-latency", action="store_true",
                    help="只补测 latency 并写回已有 <name>.json（并行批次结束后串行执行）")
    # ---- v2.1 ----
    ap.add_argument("--prompt-render", choices=["chat", "raw"], default=PROMPT_RENDER_DEFAULT,
                    help="chat=评分器侧套对话模板（主口径）；raw=裸题面+BOS（仅口径对照，"
                         "结果须与主口径分开存放，两者不可比）")
    ap.add_argument("--tokenizer",
                    help="http 模式用于渲染提示词的分词器目录（取其 chat_template/BOS，"
                         "应与学生模型一致）；默认 tmp/hfshells/lfm2.5-350m")
    ap.add_argument("--no-shuffle-options", action="store_true",
                    help="关闭 MMLU 选项按题重排（对照用）")
    ap.add_argument("--mmlu0-max-tokens", type=int, default=MMLU0_MAX_NEW_DEFAULT,
                    help="MMLU 0-shot「先想再答」口径的单条生成上限")
    ap.add_argument("--ppl-tail", type=float, default=PPL_TAIL_DEFAULT,
                    help="PPL 留出区=语料文件尾部比例（训练从文件头顺序取数）")
    # ---- v2.2 ----
    ap.add_argument("--allow-untrained", action="store_true",
                    help="允许未训练变体跑小样管线验证（强制 limit=4 skip-latency，"
                         "结果名加 -untrained）；全量评测需变体已训练")
    ap.add_argument("--adapter",
                    help="LoRA adapter 目录（选壳后评测训练产物；HF 路径，bf16 底座合并后评测）")
    ap.add_argument("--trust-remote-code", action="store_true",
                    help="允许执行 Spark / RWKV-7 权重目录自带的模型代码（默认拒绝）")
    args = ap.parse_args()

    out_dir = LAB / "eval_results"
    out_dir.mkdir(exist_ok=True)

    # ---- 端侧/服务后端：手机与笔记本同一套评分器，只差 base-url ----
    if args.backend == "http":
        if args.adapter:
            raise SystemExit("--adapter 只在 HF 路径支持（http 端评测的是服务端已装载的模型）")
        from transformers import AutoTokenizer
        tok_dir = args.tokenizer or str(HF / "lfm2.5-350m")
        render = PromptRenderer(AutoTokenizer.from_pretrained(tok_dir),
                                args.prompt_render)
        hg = HttpGen(args.base_url, args.srv_model,
                     allow_remote=args.allow_remote,
                     temperature=args.temperature,
                     api=args.http_api)
        name = args.name or ("http-" + args.base_url.split("//", 1)[-1]
                             .replace("/", "-").replace(":", "-"))
        props = hg.props()
        n_ctx = (props or {}).get("n_ctx")
        result = {"name": name,
                  "meta": {"backend": "http", "url": args.base_url,
                           "http_api": args.http_api,
                           "srv_model": args.srv_model, "tokenizer": tok_dir,
                           "protocol": _protocol(args, props, render.props())}}
        if args.only_latency:      # 并行批次收尾：独占端侧补测延迟并写回
            _write_latency(out_dir / f"{name}.json",
                           run_latency_http(hg, render=render), name)
            return
        rlog = RespLog(out_dir / f"{name}.responses.jsonl")
        try:
            if not args.skip_eval:
                print(f"[{name}] IFEval-33 (http) max_new={args.ifeval_max_tokens} "
                      f"repeat={args.repeat} ...", flush=True)
                result["ifeval"] = run_ifeval(
                    hg, render, limit=args.limit, tok_budget=args.tok_budget,
                    repeat=args.repeat, max_new=args.ifeval_max_tokens,
                    seed=args.seed, rlog=rlog, n_ctx=n_ctx)
                _print_task(name, "IFEval-33", result["ifeval"])
                print(f"[{name}] MMLU-100 5-shot (http) ...", flush=True)
                result["mmlu"] = run_mmlu(
                    hg, render, limit=args.limit, tok_budget=args.tok_budget,
                    repeat=args.repeat, max_new=args.mmlu_max_tokens,
                    seed=args.seed, rlog=rlog, n_ctx=n_ctx,
                    shuffle=not args.no_shuffle_options)
                _print_task(name, "MMLU-5shot", result["mmlu"])
                print(f"[{name}] MMLU-100 0-shot (http) ...", flush=True)
                result["mmlu_0shot"] = run_mmlu(
                    hg, render, limit=args.limit, tok_budget=args.tok_budget,
                    repeat=args.repeat, max_new=args.mmlu0_max_tokens,
                    seed=args.seed, rlog=rlog, n_ctx=n_ctx,
                    shuffle=not args.no_shuffle_options, mode="0shot",
                    task_tag="mmlu0")
                _print_task(name, "MMLU-0shot", result["mmlu_0shot"])
                print(f"[{name}] verbosity ifeval={result['ifeval'].get('verbosity')} "
                      f"mmlu={result['mmlu'].get('verbosity')} "
                      f"mmlu0={result['mmlu_0shot'].get('verbosity')}", flush=True)
            result["ppl"] = None
            print(f"[{name}] thinking probe (chat) ...", flush=True)
            try:
                result["thinking"] = run_thinking_probe(hg)
                print(f"[{name}] thinking={result['thinking']['reason_chars_med']} "
                      f"chars med (max {result['thinking']['reason_chars_max']})", flush=True)
            except Exception as e:      # noqa: BLE001
                result["thinking"] = {"error": repr(e)[:120]}
                print(f"[{name}] thinking probe failed: {e!r}", flush=True)
            if args.skip_latency:
                print(f"[{name}] latency 跳过（--skip-latency，稍后独占补测）", flush=True)
            else:
                print(f"[{name}] latency (http) ...", flush=True)
                result["latency"] = run_latency_http(hg, render=render)
                print(f"[{name}] latency={result['latency']}", flush=True)
        finally:
            _save_partial(out_dir, name, result)
            rlog.close()
        for task, r in (("ifeval", result.get("ifeval")),
                        ("mmlu", result.get("mmlu")),
                        ("mmlu_0shot", result.get("mmlu_0shot"))):
            if r and r.get("errors", 0) > max(1, int(0.02 * r["n"])):
                # r["n"] 已含重复数（=题数×repeat）；AA：持续故障结果不发布
                result["meta"]["valid"] = False
                result["meta"].setdefault("invalid_reasons", []).append(
                    f"{task}_errors={r['errors']} > 2%")
        result["meta"].setdefault("valid", True)
        (out_dir / f"{name}.json").write_text(
            json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"[done] -> {out_dir / name}.json (raw -> {name}.responses.jsonl)",
              flush=True)
        return

    if not (args.variant or args.std_model):
        raise SystemExit("--variant 或 --std-model")
    if args.variant:
        # 12-17 门：未训练变体不跑全量（统一在 variant_loader.require_trained）
        import variant_loader
        _, args.limit, args.skip_latency, _new_name = variant_loader.require_trained(
            args.variant, allow_untrained=getattr(args, "allow_untrained", False),
            limit=args.limit, skip_latency=args.skip_latency,
            result_name=args.name)
        if _new_name and not args.name:
            args.name = _new_name
    name = args.name or args.variant or f"std-{args.std_model}"
    if args.std_model in SHELL_TRANSFORMERS:
        import transformers
        want = SHELL_TRANSFORMERS[args.std_model]
        if transformers.__version__.split(".")[0] != want.split(".")[0]:
            raise SystemExit(
                f"{args.std_model} 的模型代码声明 transformers {want}，当前是 "
                f"{transformers.__version__}（接口跨大版本改动过）——用 tmp/kdenv4 运行")
    model, tok, meta = (load_variant(args.variant) if args.variant
                        else load_std(args.std_model, trust=args.trust_remote_code))
    if args.adapter:
        from peft import PeftModel
        model = PeftModel.from_pretrained(model, args.adapter).merge_and_unload()
        meta = {**meta, "adapter": str(args.adapter),
                "adapter_sha": _sha256_head(
                    Path(args.adapter) / "adapter_model.safetensors")}
    dev = "cpu" if (args.cpu or not torch.cuda.is_available()) else "cuda"
    if dev == "cpu":
        model = model.float()      # CPU fp32（bf16 CPU 算子支持参差）
    model.to(dev).eval()
    render = PromptRenderer(tok, args.prompt_render)

    def gen_fn(p, max_new=512):
        txt, ntok, early = gen(model, tok, p, max_new=max_new)
        gen_fn.last_usage = {
            "completion_tokens": ntok,
            "finish_reason": ("early_stop_degenerate" if early
                              else "length" if ntok >= max_new else "stop")}
        return txt

    if args.only_latency:      # 并行批次收尾：独占 GPU 补测延迟并写回
        _write_latency(out_dir / f"{name}.json",
                       run_latency(model, tok, render), name)
        return

    # 冒烟生成（v2.2）：加载或渲染出问题时一眼可见（空串 / 反复复读 / 一堆特殊符号）
    sanity, _, _ = gen(model, tok, render("用一句话介绍你自己。"), max_new=32)
    print(f"[{name}] 冒烟生成: {sanity[:120]!r}", flush=True)

    result = {"name": name,
              "meta": {**meta, "device": dev, "sanity": sanity[:200],
                       "protocol": _protocol(args, None, render.props(),
                                             early_stop=DEGEN_EARLY_STOP)}}
    rlog = RespLog(out_dir / f"{name}.responses.jsonl")
    try:
        if not args.skip_eval:
            print(f"[{name}] IFEval-33 max_new={args.ifeval_max_tokens} "
                  f"repeat={args.repeat} render={args.prompt_render} ...", flush=True)
            result["ifeval"] = run_ifeval(
                gen_fn, render, limit=args.limit, tok_budget=args.tok_budget,
                repeat=args.repeat, max_new=args.ifeval_max_tokens,
                seed=args.seed, rlog=rlog)
            _print_task(name, "IFEval-33", result["ifeval"])
            print(f"[{name}] MMLU-100 5-shot ...", flush=True)
            result["mmlu"] = run_mmlu(
                gen_fn, render, limit=args.limit, tok_budget=args.tok_budget,
                repeat=args.repeat, max_new=args.mmlu_max_tokens,
                seed=args.seed, rlog=rlog, shuffle=not args.no_shuffle_options)
            _print_task(name, "MMLU-5shot", result["mmlu"])
            print(f"[{name}] MMLU-100 0-shot ...", flush=True)
            result["mmlu_0shot"] = run_mmlu(
                gen_fn, render, limit=args.limit, tok_budget=args.tok_budget,
                repeat=args.repeat, max_new=args.mmlu0_max_tokens,
                seed=args.seed, rlog=rlog, shuffle=not args.no_shuffle_options,
                mode="0shot", task_tag="mmlu0")
            _print_task(name, "MMLU-0shot", result["mmlu_0shot"])
            print(f"[{name}] verbosity ifeval={result['ifeval'].get('verbosity')} "
                  f"mmlu={result['mmlu'].get('verbosity')} "
                  f"mmlu0={result['mmlu_0shot'].get('verbosity')}", flush=True)
        print(f"[{name}] PPL/BPB ({args.ppl_docs} docs, tail {args.ppl_tail}) ...",
              flush=True)
        result["ppl"] = run_ppl(model, tok, docs=args.ppl_docs,
                                tail=args.ppl_tail, seed=args.seed)
        ppl = result["ppl"]
        print(f"[{name}] PPL={ppl['ppl']} BPB={ppl['bpb']} docs={ppl['docs']} "
              f"sources={ppl['corpus']['n_sources']} docs_sha={ppl['docs_sha']} "
              f"by_source={ {k: v['ppl'] for k, v in ppl['by_source'].items()} }",
              flush=True)
        if args.skip_latency:
            print(f"[{name}] latency 跳过（--skip-latency，稍后独占补测）", flush=True)
        else:
            print(f"[{name}] latency ...", flush=True)
            result["latency"] = run_latency(model, tok, render)
            print(f"[{name}] latency={result['latency']}", flush=True)
    finally:
        _save_partial(out_dir, name, result)
        rlog.close()

    for task, r in (("ifeval", result.get("ifeval")),
                    ("mmlu", result.get("mmlu")),
                    ("mmlu_0shot", result.get("mmlu_0shot"))):
        if r and r.get("errors", 0) > max(1, int(0.02 * r["n"])):
            # r["n"] 已含重复数（=题数×repeat）；AA：持续故障结果不发布
            result["meta"]["valid"] = False
            result["meta"].setdefault("invalid_reasons", []).append(
                f"{task}_errors={r['errors']} > 2%")
    result["meta"].setdefault("valid", True)
    (out_dir / f"{name}.json").write_text(
        json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] -> {out_dir / name}.json (raw -> {name}.responses.jsonl)",
          flush=True)


if __name__ == "__main__":
    main()
