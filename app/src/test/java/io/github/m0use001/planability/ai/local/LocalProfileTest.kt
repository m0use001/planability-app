package io.github.m0use001.planability.ai.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalProfileTest {

    private fun spec(name: String) = LocalEngine.CATALOG.first { it.pullName == name }

    @Test
    fun `五档语义固定且 Non-reasoning 使用模型推荐上下文`() {
        assertEquals(listOf("non-reasoning", "low", "medium", "high", "ultra", "ultra-64", "ultra-128"),
            LocalProfile.entries.map { it.id })
        assertFalse(LocalProfile.NON_REASONING.thinking)
        assertTrue(LocalProfile.entries.drop(1).all { it.thinking })
        assertEquals(listOf(4096, 8192, 16384, 32768, 65536, 131072),
            LocalProfile.entries.drop(1).map { it.contextTokens })

        // 2026-12-09 长上下文档只对 KV 瘦的模型可见（12-09 真机 64K/128K 针测实证）：
        // LFM3/Spark 放开到 128K；KV 肥的（Nanbeige 88KB/token）停在 8K，不会误开。
        val lfm = spec("LiquidAI/LFM3-1.7B-GGUF")
        assertEquals(131072, lfm!!.maxContextTokens)
        assertTrue(resolveLocalProfile(lfm, LocalProfile.ULTRA_128).supported)
        assertEquals(65536, resolveLocalProfile(lfm, LocalProfile.ULTRA_64).contextTokens)
        val nb = spec("Nanbeige/Nanbeige4.3-3B-GGUF")
        assertTrue(nb!!.maxContextTokens < 65536)
        assertFalse(resolveLocalProfile(nb, LocalProfile.ULTRA_64).supported)

        val non = resolveLocalProfile(lfm, LocalProfile.NON_REASONING)
        assertTrue(non.supported)
        assertFalse(non.thinking)
        assertEquals(32768, non.contextTokens)
    }

    @Test
    fun `LFM3 和 Spark 开放 Ultra MiniCPM Ultra 显式不支持不静默降档`() {
        for (name in listOf("LiquidAI/LFM3-1.7B-GGUF", "XHToken/Spark-X2.6-1.7B-GGUF")) {
            val ultra = resolveLocalProfile(spec(name), LocalProfile.ULTRA)
            assertTrue(ultra.supported)
            assertEquals(32768, ultra.contextTokens)
            assertTrue(ultra.thinking)
            assertEquals(LocalProfile.entries, availableLocalProfiles(spec(name)))
        }

        val mini = spec("OpenBMB/MiniCPM5-2B-GGUF")
        val ultra = resolveLocalProfile(mini, LocalProfile.ULTRA)
        assertFalse("MiniCPM 32K 未验证前必须锁 Ultra", ultra.supported)
        assertEquals(
            listOf(LocalProfile.NON_REASONING, LocalProfile.LOW,
                LocalProfile.MEDIUM, LocalProfile.HIGH),
            availableLocalProfiles(mini)
        )
        assertEquals(LocalProfile.HIGH, resolveLocalProfile(mini, LocalProfile.HIGH).profile)
        assertEquals(16384, resolveLocalProfile(mini, LocalProfile.HIGH).contextTokens)
    }

    @Test
    fun `未验证思考能力的模型只开放 Non-reasoning`() {
        val qwen = spec("unsloth/Qwen3.5-2B-GGUF")
        assertEquals(listOf(LocalProfile.NON_REASONING), availableLocalProfiles(qwen))
        assertFalse(resolveLocalProfile(qwen, LocalProfile.LOW).supported)
        // 2026-12-08：4K 装不下主对话系统提示（真机 Input prompt too long），Qwen 系推荐值升 8K
        assertEquals(8192, resolveLocalProfile(qwen, LocalProfile.NON_REASONING).contextTokens)
    }

    @Test
    fun `旧值迁移不会改变云端枚举`() {
        assertEquals(LocalProfile.NON_REASONING, migrateLocalProfile(null))
        assertEquals(LocalProfile.NON_REASONING, migrateLocalProfile(""))
        assertEquals(LocalProfile.NON_REASONING, migrateLocalProfile("off"))
        assertEquals(LocalProfile.LOW, migrateLocalProfile("low"))
        assertEquals(LocalProfile.MEDIUM, migrateLocalProfile("on"))
        assertEquals(LocalProfile.MEDIUM, migrateLocalProfile("max"))
        assertEquals(LocalProfile.HIGH, migrateLocalProfile("high"))
        assertEquals(LocalProfile.ULTRA, migrateLocalProfile("ultra"))
    }
}
