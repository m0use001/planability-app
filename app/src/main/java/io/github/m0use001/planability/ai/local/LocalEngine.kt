package io.github.m0use001.planability.ai.local

import android.content.Context
import com.geniex.sdk.GenieXSdk
import com.geniex.sdk.LlmWrapper
import com.geniex.sdk.ModelManagerWrapper
import com.geniex.sdk.bean.ChatMessage
import com.geniex.sdk.bean.ComputeUnitValue
import com.geniex.sdk.bean.GenerationConfig
import com.geniex.sdk.bean.HubSource
import com.geniex.sdk.bean.LlmCreateInput
import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ModelConfig
import com.geniex.sdk.bean.ModelPullInput
import com.geniex.sdk.bean.SamplerConfig
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

/**
 * 端侧小模型引擎（阶段 1）——高通官方 GenieX SDK（com.qualcomm.qti:geniex-android）薄封装。
 * 方案与验收标准：◆/planability-ondevice-model.md。
 *
 * 约定：
 * - **不自动拉模型**（首次 ~500MB，绝不能藏进对话路径）：模型先由 [pullModel]（设置页/验收触发）
 *   或 LOCALFS 侧载导入；未就绪时 [chat] 抛错，HTTP 层转 503，AiClient 侧表现=普通失败。
 * - 单实例单路：llama.cpp 后端一次只跑一路生成；并发在 HTTP server 层用互斥串行化。
 * - runtime=llama_cpp（任意 GGUF）；compute_unit=null 走运行时默认（HYBRID，NPU 优先卸载）。
 *   NPU 真落盘证据拿到后再考虑钉死 "npu"。
 */
object LocalEngine {

    /**
     * 可选模型目录（方案 §7）。**引擎单实例，一次只加载一个**；切换即卸旧装新。
     * 选择结果落 `filesDir/local-model.txt`——:localai 是独立进程，读不了主进程的 KV，
     * 用一个小文件做跨进程选择同步（SharedPreferences 跨进程不可靠）。
     */
    data class Spec(
        val pullName: String,
        val label: String,
        val precision: String?,
        val runtime: String,
        val hub: HubSource,
        val chipset: String? = null,
        /** AI Hub 通道必填（ModelPullInput KDoc：hub=AIHUB 时 display_name 必填） */
        val displayName: String? = null,
        val approxMb: Int,
        /** 模型卡一行说明（上下文/适用场景）；null = 不显示 */
        val note: String? = null,
        /** 实验档：UI 标「实验」，不保证当前 GenieX llama.cpp 能加载 */
        val experimental: Boolean = false,
        /** 默认上下文 token 数（llama.cpp nCtx；QAIRT 忽略） */
        val contextTokens: Int = DEFAULT_N_CTX,
        /** 允许通过 files/local-nctx.txt 覆盖到的硬上限 */
        val maxContextTokens: Int = contextTokens,
        /** 请求未显式指定时的端侧档位；默认 Non-reasoning，保持日常任务基线。 */
        val defaultProfile: LocalProfile = LocalProfile.NON_REASONING,
        /** 是否已有真机证据证明模板支持 enable_thinking；未验证的模型不开放思考档。 */
        val thinkingSupported: Boolean = false,
        /**
         * 端侧模型是否支持**工具调用**（function calling）。
         *
         * 2026-12-09：PC 端实测「有几个小模型根本不支持工具调用」。给这类模型发 tools，
         * 端侧引擎要么 400、要么把工具说明当正文胡写（用户侧观感=AI 乱调工具/自言自语）。
         * 口径：**默认 false**（宁可不发工具，也不让模型拿到用不了的工具表）；
         * 只有明确标注支持的（Spark-X2.6 系列，模型卡明写工具调用）才发；
         * 运行时探针 [probeToolCalling] 拿到的实证结果会覆盖目录标注（见 TOOLCAP_FILE）。
         */
        val toolCallingSupported: Boolean = false,
    )

    val CATALOG: List<Spec> = listOf(
        // llama.cpp 腿：任意 GGUF，Q4_0 = Hexagon NPU 推荐精度。
        // 2026-12-08：Qwen 系统一 8K——4K 装不下主对话系统提示（真机实锤 Input prompt too long，
        // 系统+工具 prompt 约 5K+ token）；8K KV 增量仅几十 MB，llama.cpp 腿与 LFM3 同路径安全。
        Spec("unsloth/Qwen3-0.6B-GGUF", "Qwen3-0.6B · 轻任务（命名/记忆/压缩）",
            "Q4_0", "llama_cpp", HubSource.MODELSCOPE, null, approxMb = 382,
            contextTokens = 8192),
        Spec("unsloth/Qwen3-1.7B-GGUF", "Qwen3-1.7B · 平衡档（质量/内存折中）",
            "Q4_0", "llama_cpp", HubSource.MODELSCOPE, null, approxMb = 1008,
            contextTokens = 8192),
        // ── 2026-11-03 端侧模型调研新增（AI Hub 目录已确认支持 8 Elite Gen 5 = SM8850）──
        // Qwen3.5 系列：官方称推理/指令遵循优于 Qwen3，Qwen3.5-2B 权重 1.21GB（Q4_0，与 1.7B 同量级）。
        // AI Hub 页面的 geniex_llamacpp runtime 明确支持 Model Scope 同款 GGUF 仓库名。
        Spec("unsloth/Qwen3.5-0.8B-GGUF", "Qwen3.5-0.8B · 新版轻任务（Qwen3 同档替代）",
            "Q4_0", "llama_cpp", HubSource.MODELSCOPE, null, approxMb = 507,
            contextTokens = 8192),
        Spec("unsloth/Qwen3.5-2B-GGUF", "Qwen3.5-2B · 新版平衡档（质量/内存折中）",
            "Q4_0", "llama_cpp", HubSource.MODELSCOPE, null, approxMb = 1215,
            contextTokens = 8192),
        // ── 2026-12-07 端侧模型调研批次：1.7–2B 候选 + 4B 质量档 + 15B 实验档 ──
        // 真机 PLK110 实测可用内存约 4.5GB，4-bit 权重 + KV 一起算；手机实用上下文
        // 远小于模型原生窗口（1M/512K 是架构上限，不是手机可用值）。
        // 2026-12-07 真机复测（三款 @各档 needle_8k/16k 全过、PSS 441/678/314MB）：
        // 32K 是 LFM3/Spark 的甜点（KV 仅 +60MB，needle 全过）；MiniCPM 必须 ≥16K——
        // nCtx 小于 prompt 会在 llama_kv_cache::update SIGABRT（8K 档跑 8K 汉字 prompt 崩过）。
        Spec("LiquidAI/LFM3-1.7B-GGUF", "LFM3-1.7B · 端侧首选（速度/内存）",
            "Q4_K_M", "llama_cpp", HubSource.MODELSCOPE, null, approxMb = 1050,
            note = "256K 架构 · 默认 32K · 12-09 真机 64K/128K 针测全过（PSS 482MB）",
            contextTokens = 32768, maxContextTokens = 131072, thinkingSupported = true),
        Spec("XHToken/Spark-X2.6-1.7B-GGUF", "Spark-X2.6-1.7B · 中文强",
            "Q4_K_M", "llama_cpp", HubSource.MODELSCOPE, null, approxMb = 1687,
            note = "1M 架构 · 默认 32K · 12-09 真机 64K/128K 针测全过（PSS 757MB）· 均分 49.6",
            contextTokens = 32768, maxContextTokens = 131072, thinkingSupported = true),
        Spec("OpenBMB/MiniCPM5-2B-GGUF", "MiniCPM5-2B · 综合质量（LiteRT 生态）",
            "Q4_K_M", "llama_cpp", HubSource.MODELSCOPE, null, approxMb = 1489,
            note = "128K 架构 · 真机默认 16K（低于 prompt 大小会 KV SIGABRT）· 均分 53.9",
            contextTokens = 16384, maxContextTokens = 16384, thinkingSupported = true),
        Spec("XHToken/Spark-X2.6-4B-GGUF", "Spark-X2.6-4B · 4B 质量档",
            "Q4_K_M", "llama_cpp", HubSource.MODELSCOPE, null, approxMb = 3379,
            note = "综合均分 63.3 · 手机建议 8K 内 · 先保留按钮不预下载",
            contextTokens = 4096, maxContextTokens = 8192),
        // ── 2026-12-09 用户调研新增：Nanbeige4.3-3B（Apache-2.0，开放权重，官方 QAT GGUF）──
        // 用户实证其综合性能明显领先 LFM3-1.7B 且幻觉控制优秀；GenieX 0.10 的 llama.cpp
        // fork 原生有 src/models/nanbeige.cpp（libllama.so 14 处符号实锤），ModelScope 有官方仓。
        // 内存账：22 层 × 8 KV 头 × 128 维 ≈ 88KB/token，Q4_K_M 2.79GB + 8K KV 0.72GB ≈ 3.5GB
        // —— 与 Spark-4B 同档，默认 4K、封顶 8K、不预下载。工具调用未验证（探针说了算）。
        Spec("Nanbeige/Nanbeige4.3-3B-GGUF", "Nanbeige4.3-3B · 质量档（用户实证强于 LFM3）",
            "Q4_K_M", "llama_cpp", HubSource.MODELSCOPE, null, approxMb = 2790,
            note = "512K 架构 · 手机默认 4K（KV 88KB/token）· 2.79GB 先保留按钮不预下载",
            contextTokens = 4096, maxContextTokens = 8192),
        Spec("OpenBMB/MiniCPM5-15B-A2.5B-GGUF", "MiniCPM5-15B-A2.5B · 实验档",
            "Q4_K_M", "llama_cpp", HubSource.MODELSCOPE, null, approxMb = 8694,
            note = "需 llama.cpp b12847+ · 8.5GB 超可用内存，无专家流式加载会 OOM",
            experimental = true, contextTokens = 4096, maxContextTokens = 4096),
        Spec("OpenBMB/MiniCPM5-15B-A2.5B-Q3_gud-LCO-GGUF", "MiniCPM5-15B-A2.5B-Q3 · 低内存实验",
            "Q3_gud-LCO", "llama_cpp", HubSource.MODELSCOPE, null, approxMb = 6504,
            note = "官方明确需 llama.cpp-omni（GenieX/stock 不能加载）· Memory saver 才是 iOS 3GB 正主",
            experimental = true, contextTokens = 4096, maxContextTokens = 4096),
        // 4B 质量档：**2026-11-03 调研重新开放**（此前 10-22 判定两条路都堵，均已被上游修复）：
        //  · QAIRT 路：GenieX 源码 detect.rs 确认非 Galaxy 的 SM8850 显式映射到目录里的
        //    `SM8850-AD` 别名（chipset 名不必写 "SM8850"）；0.10.0 的 ggml-htp 扩到 v85 覆盖 8 Elite Gen 5。
        //    QAIRT 是纯 NPU（w4a16），比 llama.cpp-HTP 快且省电，是 4B 的首选路。
        //  · GGUF 路：0.10.0 实测 Qwen3.5-2B（1.7G 落盘）pull 全程不崩，0.8.0 的大文件 SIGSEGV 已不复现。
        Spec("unsloth/Qwen3-4B-GGUF", "Qwen3-4B · 质量档（离线主对话候选）",
            "Q4_0", "llama_cpp", HubSource.MODELSCOPE, null, approxMb = 2376,
            contextTokens = 8192),
        // QAIRT 预编译（纯 NPU，w4a16）：chipset 用 AI Hub 目录别名（GenieX 也接受 SM8850 由内部映射）
        Spec("ai-hub-models/Qwen3-4B", "Qwen3-4B · QAIRT 纯 NPU 档",
            null, "qairt", HubSource.AIHUB, chipset = "SM8850-AD",
            displayName = "Qwen3-4B", approxMb = 3000),
        // ── 2026-12-10 M0 现成模型尽调（◆/planability-ondevice-distill-plan.md §4.5）──
        // 仅侧载评估条目：ModelScope 无此二仓，PC 经 hf-mirror 下 Q4_K_M 后 adb push 进
        // files/geniex/models/<hub>/<名>/（geniex.json 手写，ModelFile.Size 必须与文件一致），
        // 点「下载」会失败是预期行为。是否转正看 M0 三门真机复核（[decision] 再说）。
        Spec("tiiuae/Falcon-H1-1.5B-Instruct-GGUF", "Falcon-H1-1.5B · M0 侧载评估",
            "Q4_K_M", "llama_cpp", HubSource.MODELSCOPE, null, approxMb = 950,
            note = "M0 候选：TII 官方蒸馏系 · 2 KV 头瘦 KV · 131K 原生 · 仅侧载（下载按钮无效）",
            experimental = true, contextTokens = 32768, maxContextTokens = 131072),
        Spec("nvidia/NVIDIA-Nemotron-3-Nano-4B-GGUF", "Nemotron-3-Nano-4B · M0 负对照",
            "Q4_K_M", "llama_cpp", HubSource.MODELSCOPE, null, approxMb = 2840,
            note = "M0 负对照：预期不过门，验证「血统差=分数差」· 262K 原生 · 仅侧载（下载按钮无效）",
            experimental = true, contextTokens = 32768, maxContextTokens = 131072),
    )

    const val DEFAULT_MODEL = "unsloth/Qwen3-0.6B-GGUF"

    /**
     * 端侧默认采样：**贪心**（近乎 argmax）。
     *
     * 2026-12-15 真机实测（同一份 LFM3-repair Q4_K_M 权重、同一批 15 场景 ×5）：
     * - App 不传 samplerConfig → GenieX 插件默认采样（实测≈temperature 1.0）
     *   → 真机 pass⁵ 0.5333 / mean 0.7867；PC 端同权重 t=1.0 是 0.4667 / 0.7867（吻合）
     * - PC 端贪心（t=0）→ pass⁵ 0.9333 / mean 0.9333
     * 也就是说端侧掉的分**不是模型不行，是采样没钉**。
     *
     * ⚠ **GenieX 把 temperature=0 当成「未设置」**（真机实测：temp=0 时同一 prompt 三次
     * 仍出两个不同结果；temp=0.01 与 top_k=1 才 3/3 完全一致）——所以这里用
     * temperature=0.01 + topK=1（等价 argmax），不是 0。
     *
     * 其余取值按 llama.cpp 的“无害默认」给全（避免插件把 0 当字面值传下去）：
     * topP=1.0（等价关闭）、repeat=1.1、penalties=0、seed=0。
     */
    val DEFAULT_LOCAL_SAMPLER: SamplerConfig = SamplerConfig(
        temperature = 0.01f,
        topP = 1f,
        topK = 1,
        minP = 0f,
        repetitionPenalty = 1.1f,
        presencePenalty = 0f,
        frequencyPenalty = 0f,
        seed = 0
    )

    private const val SELECT_FILE = "local-model.txt"
    private const val NCTX_FILE = "local-nctx.txt"
    private const val PROFILE_FILE = "local-profile.txt"
    /** 工具调用能力探针结果（每行 `模型名=1/0`）：运行时实测覆盖目录标注。 */
    private const val TOOLCAP_FILE = "local-toolcap.txt"
    /** 端侧输出里的工具调用痕迹标记（各 chat 模板不统一，全收；2026-12-09 四款探针实录）。 */
    private val TOOLCALL_MARKS = listOf(
        "tool_call", "<|tool_call", "Ϩ", "<function", "function_call"
    )
    private const val DEFAULT_N_CTX = 4096

    /**
     * 该端侧模型能否用工具调用。判定顺序：
     * ① 运行时探针结果（TOOLCAP_FILE，实证优先）；
     * ② 目录标注 [Spec.toolCallingSupported]（默认 false = 不支持，不给模型发 tools）。
     *
     * 探针结果只写「支持(1)」，探针失败/没调用工具时不写（保守维持 false）。
     */
    fun toolCallingSupported(context: Context, modelName: String?): Boolean {
        val name = modelName?.trim().orEmpty()
        if (name.isEmpty()) return false
        val probed = runCatching {
            File(context.applicationContext.filesDir, TOOLCAP_FILE).readLines()
                .firstOrNull { it.substringBefore('=').trim() == name }
                ?.substringAfter('=', "")?.trim()
        }.getOrNull()
        if (probed == "1") return true
        if (probed == "0") return false
        return specFor(name).toolCallingSupported
    }

    /** 写探针结论（只允许写 1=支持；不支持由默认值承担，避免一次误探针永久钉死）。 */
    private fun writeToolCap(context: Context, modelName: String, supported: Boolean) {
        if (!supported) return
        runCatching {
            val f = File(context.applicationContext.filesDir, TOOLCAP_FILE)
            val lines = f.readLines().filter {
                it.isNotBlank() && it.substringBefore('=').trim() != modelName
            }.toMutableList()
            lines += "$modelName=1"
            f.writeText(lines.joinToString("\n"))
        }
    }

    /** 探针过没有？没有就先探一次（首次用某端侧模型时，AiStream 发请求前调用）。 */
    suspend fun ensureToolCapProbed(context: Context, modelName: String?) {
        val name = modelName?.trim().orEmpty()
        if (name.isEmpty()) return
        val probed = runCatching {
            File(context.applicationContext.filesDir, TOOLCAP_FILE).readLines()
                .any { it.substringBefore('=').trim() == name }
        }.getOrDefault(false)
        if (!probed) probeToolCalling(context, name)
    }

    /**
     * 运行时探针：向本地引擎发一条**带 tools** 的极短请求，看输出里是否出现工具调用痕迹。
     * 只有真见到调用痕迹才认定支持（写 TOOLCAP_FILE）；纯文本=不支持（保持 false）。
     * 失败（引擎没起来/超时）不算不支持结论，只是不写文件。
     */
    suspend fun probeToolCalling(context: Context, modelName: String? = null) {
        val name = (modelName ?: selectedName(context)).trim()
        if (name.isEmpty()) return
        if (runCatching {
            File(context.applicationContext.filesDir, TOOLCAP_FILE).readLines()
                .any { it.trim() == "$name=1" }
        }.getOrDefault(false)) return
        val body = org.json.JSONObject()
            .put("model", name)
            .put("stream", false)
            .put("max_tokens", 64)
            .put("temperature", 0.0)
            .put(
                "messages",
                org.json.JSONArray().put(
                    org.json.JSONObject()
                        .put("role", "user")
                        .put("content", "必须调用工具 __probe，参数 x 填 1。不要直接回答。")
                )
            )
            .put(
                "tools",
                org.json.JSONArray().put(
                    org.json.JSONObject().put(
                        "type", "function"
                    ).put(
                        "function",
                        org.json.JSONObject()
                            .put("name", "__probe")
                            .put("description", "探针工具：必须被调用")
                            .put(
                                "parameters",
                                org.json.JSONObject().put("type", "object")
                                    .put(
                                        "properties",
                                        org.json.JSONObject().put("x", org.json.JSONObject().put("type", "string"))
                                    )
                            )
                    )
                )
            )
        val text = runCatching {
            val req = okhttp3.Request.Builder()
                .url("http://127.0.0.1:18181/v1/chat/completions")
                .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            okhttp3.OkHttpClient.Builder()
                .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
                .build()
                .newCall(req).execute().use { resp -> resp.body?.string().orEmpty() }
        }.getOrNull().orEmpty()
        if (text.isBlank()) return
        // 端侧引擎只回文本（GenieX SDK 无 tool_calls 结构化输出），所以探针看**输出里的
        // 工具调用痕迹**：OpenAI 风格 tool_calls 字段、或各模板的调用标记
        // （Qwen `<tool_call>…`、Llama `<|tool_call|>`/`tool_calls` 段）。
        val hit = TOOLCALL_MARKS.any { text.contains(it, ignoreCase = true) }
        if (hit) {
            android.util.Log.i("LocalEngine", "工具调用探针：$name 输出出现工具调用痕迹（支持）")
            writeToolCap(context, name, true)
        } else {
            android.util.Log.i("LocalEngine", "工具调用探针：$name 无工具调用痕迹（按不支持处理）")
        }
    }

    /** 高级覆盖：仅开发/验收使用；设置它会退出产品档位，避免两个状态源互相覆盖。 */
    fun nCtxOverride(context: Context): Int? =
        runCatching {
            File(context.applicationContext.filesDir, NCTX_FILE).readText().trim().toInt()
        }.getOrNull()?.takeIf { it >= 1024 }

    fun setNCtxOverride(context: Context, nCtx: Int?) {
        val dir = context.applicationContext.filesDir
        if (nCtx == null || nCtx <= 0) {
            File(dir, NCTX_FILE).delete()
        } else {
            File(dir, NCTX_FILE).writeText(nCtx.toString())
            File(dir, PROFILE_FILE).delete()
        }
    }

    fun profileOverride(context: Context): LocalProfile? = runCatching {
        LocalProfile.of(File(context.applicationContext.filesDir, PROFILE_FILE).readText().trim())
    }.getOrNull()

    fun setProfile(context: Context, profile: LocalProfile?) {
        val dir = context.applicationContext.filesDir
        File(dir, NCTX_FILE).delete()
        if (profile == null) File(dir, PROFILE_FILE).delete()
        else File(dir, PROFILE_FILE).writeText(profile.id)
    }

    /** 非法/未支持的持久化值回退 Non-reasoning，并留日志；UI 不提供这些档位的入口。 */
    fun activeProfile(context: Context, spec: Spec): LocalProfile {
        val requested = profileOverride(context) ?: spec.defaultProfile
        return if (resolveLocalProfile(spec, requested).supported) requested
        else LocalProfile.NON_REASONING
    }

    /** null = 高级 nCtx 覆盖生效，产品档位显示为「自定义」。 */
    fun currentProfile(context: Context, spec: Spec): LocalProfile? =
        if (nCtxOverride(context) != null) null else activeProfile(context, spec)

    fun effectiveNCtx(context: Context, spec: Spec): Int =
        nCtxOverride(context)
            ?: resolveLocalProfile(spec, activeProfile(context, spec)).contextTokens

    /**
     * App 侧历史预算（capHistory / 压缩阈值）的**端侧窗口真源**（2026-12-26）：
     * 模型名命中端侧目录就返回当前实际生效 nCtx（覆盖/档位），返回 null 才落
     * `contextWindowOf` 云端表——否则 LFM3 等 GGUF 名谁都不命中、兜底 1M，
     * 历史永远不裁，会话一长就撞引擎的 `Input prompt too long`。
     */
    fun windowFor(context: Context, modelName: String): Int? {
        val spec = CATALOG.firstOrNull { it.pullName == modelName } ?: return null
        return runCatching { effectiveNCtx(context, spec) }.getOrNull()
    }

    fun specFor(name: String?): Spec = CATALOG.firstOrNull { it.pullName == name } ?: CATALOG[0]

    fun availableProfiles(name: String?): List<LocalProfile> =
        availableLocalProfiles(specFor(name))

    /**
     * OpenAI 兼容请求里的 `thinking: {type: disabled/enabled}` → SDK 的 enable_thinking。
     * 未给字段 / 未知 type 返回 null，让当前 LocalProfile 决定，保持请求兼容性。
     * 客户端 applyOpenAiThinking 已对非 effort 端点把 low/high/max 退化为 enabled，
     * 所以端侧不用再识别力度三档。
     */
    fun thinkingOverride(thinking: org.json.JSONObject?): Boolean? = when (thinking?.optString("type")) {
        "disabled" -> false
        "enabled" -> true
        else -> null
    }

    /** 当前选中的模型名（若无选择文件则默认 0.6B） */
    fun selectedName(context: Context): String =
        runCatching { File(context.applicationContext.filesDir, SELECT_FILE).readText().trim() }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: DEFAULT_MODEL

    /**
     * 切换模型：落选择文件 + 卸下当前实例（不同模型不能共用一个 LlmWrapper）。
     * 由 UI 调用（同时会先写主进程 KV）；:localai 进程重启后按文件恢复选择。
     */
    fun select(context: Context, name: String): Spec {
        val spec = specFor(name)
        runCatching { File(context.applicationContext.filesDir, SELECT_FILE).writeText(spec.pullName) }
        runCatching { llm?.close() }
        llm = null
        loadedSpec = null
        return spec
    }

    @Volatile private var sdkInited = false
    @Volatile private var managerInited = false
    @Volatile private var llm: LlmWrapper? = null
    /** 当前已加载实例对应的目录项与算力单元（热切换判据，见 [ensureLoaded]） */
    @Volatile private var loadedSpec: Spec? = null
    @Volatile private var loadedUnit: String? = null
    @Volatile private var loadedNCtx: Int = 0
    private val loadMutex = Mutex()

    fun isReady(): Boolean = llm != null

    /**
     * 卸载并让下次请求重新加载（**引擎自愈**）。
     *
     * 2026-11-05 真机实测：GenieX/QAIRT 实例在连续请求后会进入"永久拒绝"状态——
     * 哪怕只发 400 字也返回 `LLM generate failed: Input prompt too long`，
     * 重启 App（重建实例）才恢复。后台批量提纯很容易把它打进去，所以出错时先卸实例、
     * 下一轮 ensureLoaded 会重新加载，不必杀进程。
     */
    suspend fun reload() {
        loadMutex.withLock {
            runCatching { llm?.close() }
            llm = null
        }
    }

    /**
     * 拉取当前选中模型（断点续传；只应由设置页/验收脚本触发，不进对话路径）。
     * GGUF 走 **MODELSCOPE**（本机实测 huggingface.co 不可达、modelscope.cn 54ms 可达）；
     * QAIRT 走 **AIHUB**（Android 无自动探测，须显式传 chipset）。
     */
    suspend fun pullModel(context: Context, onProgress: (String) -> Unit = {}) {
        ensureManager(context)
        val spec = specFor(selectedName(context))
        ModelManagerWrapper.pullFlow(
            ModelPullInput(
                model_name = spec.pullName,
                precision = spec.precision,
                hub = spec.hub,
                chipset = spec.chipset,
                display_name = spec.displayName,
            )
        ).collect { e ->
            when (e) {
                is ModelManagerWrapper.PullEvent.Progress -> { /* 节流与展示归 UI 层 */ }
                ModelManagerWrapper.PullEvent.Completed -> onProgress("完成")
                is ModelManagerWrapper.PullEvent.Error -> onProgress("失败 rc=${e.code} ${e.message}")
            }
        }
    }

    /**
     * 确保引擎就绪。[modelName] 非空时**按请求名加载**（2026-11-04 部署组合：
     * worker 槽跑小模型、压缩槽跑 4B，两个请求名映射到不同权重，引擎单实例需按名热切）。
     * 名字解析不到目录时回退到选择文件里的当前模型（保持旧行为）。
     * [compute] 非空时覆盖该 spec 的默认算力单元（gpu/npu/hybrid/cpu，GPU 路调查用）。
     */
    suspend fun ensureLoaded(
        context: Context,
        modelName: String? = null,
        compute: String? = null,
    ): LlmWrapper {
        val spec = modelName?.takeIf { it.isNotBlank() }
            ?.let { name -> CATALOG.firstOrNull { it.pullName == name } }
            ?: specFor(selectedName(context))
        val unit = compute?.takeIf { it.isNotBlank() } ?: defaultUnit(spec)
        val nCtx = effectiveNCtx(context, spec)
        // 已被同一模型+同一算力单元+同一 nCtx 装好 → 直接复用（热切只在真的换了模型时发生）
        llm?.let { if (loadedSpec?.pullName == spec.pullName && loadedUnit == unit && loadedNCtx == nCtx) return it }
        loadMutex.withLock {
            llm?.let { if (loadedSpec?.pullName == spec.pullName && loadedUnit == unit && loadedNCtx == nCtx) return it }
            ensureManager(context)
            val paths = ModelManagerWrapper.getPaths(spec.pullName)
                ?: throw IllegalStateException("端侧模型未下载：${spec.pullName}")
            // 换模型/换算力单元：先卸旧实例（GenieX 单实例）
            runCatching { llm?.close() }
            llm = null
            val wrapper = LlmWrapper.builder()
                .llmCreateInput(
                    LlmCreateInput(
                        model_path = paths.model_path,
                        config = if (spec.runtime == "qairt") {
                            // **QAIRT（AI Hub 预编译包）必须 nCtx=0 / nGpuLayers=0**：
                            // 上下文在编译期已固定（Qwen3-4B w4a16=4096），传非零值直接
                            // "Parameter not supported by this plugin"（2026-11-03 真机；
                            // 与官方样例 geniex_chat_android 的 qairt 分支一致）。
                            ModelConfig(nCtx = 0, nGpuLayers = 0)
                        } else {
                            ModelConfig(nCtx = nCtx)
                        },
                        runtime_id = spec.runtime,
                        // 默认：llama_cpp 走 "npu"（源码 KDoc 明确 null=HYBRID(CPU+GPU)，
                        // 2026-10-22 实测 null 时进程内无 QNN/HTP 库）；qairt 只认 NPU 传 null。
                        // 显式 compute 覆盖时按传入值（GPU 走 OpenCL 的 Adreno 后端）。
                        compute_unit = unit
                    )
                ).build().getOrThrow()
            llm = wrapper
            loadedSpec = spec
            loadedUnit = unit
            loadedNCtx = nCtx
            return wrapper
        }
    }

    /** 该 spec 的默认算力单元：qairt 必须 NPU(null)，llama_cpp 钉 "npu" */
    private fun defaultUnit(spec: Spec): String? =
        if (spec.runtime == "llama_cpp") ComputeUnitValue.NPU.value else null

    /**
     * 删除已下载的模型文件（设置页「删除模型」）：先卸下已加载实例，再删缓存。
     * 删除后 isReady()=false，下一次请求会提示未下载。
     */
    suspend fun removeModel(context: Context) {
        loadMutex.withLock {
            runCatching { llm?.close() }
            llm = null
            ensureManager(context)
            ModelManagerWrapper.remove(specFor(selectedName(context)).pullName)
        }
    }

    /** 模型文件是否已在设备上（status 接口用；与「已加载」是两回事） */
    suspend fun isModelPresent(context: Context): Boolean =
        isModelPresent(context, specFor(selectedName(context)).pullName)

    /** 指定模型是否已落盘（模型列表逐行状态用） */
    suspend fun isModelPresent(context: Context, name: String): Boolean =
        runCatching {
            ensureManager(context)
            ModelManagerWrapper.getPaths(name) != null
        }.getOrDefault(false)

    private suspend fun ensureManager(context: Context) {
        if (!sdkInited) {
            GenieXSdk.getInstance().init(context.applicationContext)
            sdkInited = true
        }
        if (!managerInited) {
            val dir = File(context.applicationContext.filesDir, "geniex").apply { mkdirs() }
            ModelManagerWrapper.init(dir.absolutePath).getOrThrow()
            managerInited = true
        }
    }

    /**
     * 生成结果：全文 + Token 事件数 + 有效输出上限。
     * [truncated] = Token 数打满上限 ⇒ 被 max_tokens 截断，出口必须如实报 length，
     * 不许再谎称 stop（2026-12-26「说一半断」根修——旧签名只回 String，服务端没法
     * 区分「长度截断」与「正常收尾」）。
     */
    data class Gen(val text: String, val tokens: Int, val cap: Int) {
        val truncated: Boolean get() = cap in 1..tokens
    }

    /**
     * 生成一条回复。[onToken] 非空即流式回调（HTTP SSE 用），返回值带全文与生成计量 [Gen]。
     * 必须先 applyChatTemplate——原生管线只吃模板化文本（官方 quickstart 的 Warning）。
     */
    suspend fun chat(
        context: Context,
        messages: List<ChatMessage>,
        maxTokens: Int,
        onToken: ((String) -> Unit)? = null,
        modelName: String? = null,
        compute: String? = null,
        enableThinking: Boolean? = null,
        /**
         * 2026-12-09：工具定义（OpenAI 兼容 tools 数组的 JSON 字符串）——**此前恒为 null**，
         * 端侧模型根本收不到工具表（PC 端实报「小模型不支持工具调用」的根因之一）。
         * GenieX `applyChatTemplate(messages, tools, enableThinking, …)` 第二参就是 tools，
         * 内层 llama.cpp 有 `common_chat_tools_parse_oaicompat`（吃 OpenAI 兼容格式）。
         */
        toolsJson: String? = null,
        /**
         * 2026-12-15：采样参数。**此前恒为「SDK 默认 = null」→ 走 GenieX 插件/llama.cpp 的
         * 默认采样（实测≈temperature 1.0）**，端侧 1.7B 因此每次输出都不一样：
         * 真机 15 场景 pass⁵ 只有 0.53，而同一份权重在 PC 贪心口径是 0.93
         * （PC llama.cpp + Q4_K_M 温度曲线：t=0 → 0.933 / t=0.8 → 0.867 / t=1.0 → 0.467，
         * 真机 0.533/0.787 正好落在 t≈1.0 的点上）。
         * 端侧小模型默认贪心：重复性优先，且高温采样只会提高胡编概率。
         * 传 null 可退回插件默认（仅供对照实验）。
         */
        samplerConfig: SamplerConfig? = DEFAULT_LOCAL_SAMPLER,
    ): Gen {
        val engine = ensureLoaded(context, modelName, compute)
        // 2026-11-05 关键修复：**每轮生成前先 reset**。
        // SDK 的实例是"有状态"的——上一轮的 prompt/生成会留在引擎上下文里，下一次
        // generateStreamFlow 会在已有序列后面继续追加；连续请求后累计长度超过模型上下文
        // （QAIRT 预编译包固定 4096），从此**任何请求**都立刻返回
        // `LLM generate failed: Input prompt too long`（连 6 个字也报），只有重建实例才恢复。
        // 这就是"端侧引擎退化/拒绝态"的机制；reset() 会释放上一轮占用的上下文。
        runCatching { engine.reset() }
        // 思考开关：显式请求优先，否则由当前 LocalProfile 决定。
        // 注意 SDK 没有 reasoning 独立流——开了思考，思考文本混在正文 token 里出来。
        val spec = specFor(modelName ?: selectedName(context))
        val thinking = enableThinking ?: activeProfile(context, spec).thinking
        val templated = engine.applyChatTemplate(messages.toTypedArray(), toolsJson, thinking)
            .getOrThrow().formattedText
        val sb = StringBuilder()
        // 有效上限与截断计量（2026-12-26）：每次 Token 事件计一个 token，打满即 truncated。
        val cap = maxTokens.coerceIn(1, 4096)
        var tokenCount = 0
        engine.generateStreamFlow(
            templated,
            config = GenerationConfig(
                maxTokens = cap,
                samplerConfig = samplerConfig
            )
        ).collect { r ->
            when (r) {
                is LlmStreamResult.Token -> { tokenCount++; sb.append(r.text); onToken?.invoke(r.text) }
                is LlmStreamResult.Error -> throw r.throwable
                is LlmStreamResult.Completed -> {}
            }
        }
        return Gen(sb.toString(), tokenCount, cap)
    }
}
