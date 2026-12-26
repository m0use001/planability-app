package io.github.m0use001.planability.ai.local

/**
 * 端侧统一档位：Non-reasoning 是任务档（关闭思考、用模型推荐上下文），
 * 其余四档都开启思考，只改变 nCtx。统一的是产品语义，不强迫所有模型同配置。
 */
enum class LocalProfile(
    val id: String,
    val thinking: Boolean,
    /** null = 使用 Spec.contextTokens（已验证推荐值） */
    val contextTokens: Int?,
) {
    NON_REASONING("non-reasoning", thinking = false, contextTokens = null),
    LOW("low", thinking = true, contextTokens = 4096),
    MEDIUM("medium", thinking = true, contextTokens = 8192),
    HIGH("high", thinking = true, contextTokens = 16384),
    ULTRA("ultra", thinking = true, contextTokens = 32768),
    // 2026-12-09 长上下文档（**真全量 KV，不用滑窗**——滑窗=「装得下但记不全」体验差，
    // 用户拍板不用）：仅对 maxContextTokens 放开的混合架构模型可见。真机 12-09 针测实证：
    // LFM3/Spark 的 KV 瘦到 ~1KB/token，64K/128K 全量 KV 在 PSS 757MB 内全过；
    // KV 肥的模型（Nanbeige 88KB/token）由 maxContextTokens 自然挡住，不会误开。
    ULTRA_64("ultra-64", thinking = true, contextTokens = 65536),
    ULTRA_128("ultra-128", thinking = true, contextTokens = 131072);

    companion object {
        fun of(id: String?): LocalProfile? = entries.firstOrNull { it.id == id }
    }
}

data class ResolvedLocalProfile(
    val profile: LocalProfile,
    val thinking: Boolean,
    val contextTokens: Int,
    val supported: Boolean,
)

/** 不支持就显式返回 supported=false，绝不把 Ultra 静默说成 16K。 */
fun resolveLocalProfile(spec: LocalEngine.Spec, profile: LocalProfile): ResolvedLocalProfile {
    val requestedContext = profile.contextTokens ?: spec.contextTokens
    val supported = (!profile.thinking || spec.thinkingSupported) &&
        requestedContext <= spec.maxContextTokens
    return ResolvedLocalProfile(
        profile = profile,
        thinking = profile.thinking,
        contextTokens = requestedContext.coerceIn(1024, spec.maxContextTokens),
        supported = supported,
    )
}

fun availableLocalProfiles(spec: LocalEngine.Spec): List<LocalProfile> =
    LocalProfile.entries.filter { resolveLocalProfile(spec, it).supported }

/** 旧三档/云端残留值迁移；只在本地模型路径调用，云端档位不受影响。 */
fun migrateLocalProfile(raw: String?): LocalProfile = when (raw) {
    "low" -> LocalProfile.LOW
    "medium", "on", "max" -> LocalProfile.MEDIUM
    "high" -> LocalProfile.HIGH
    "ultra" -> LocalProfile.ULTRA
    else -> LocalProfile.NON_REASONING
}
