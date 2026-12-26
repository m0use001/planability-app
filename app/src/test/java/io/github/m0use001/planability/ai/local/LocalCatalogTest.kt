package io.github.m0use001.planability.ai.local

import com.geniex.sdk.bean.HubSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.json.JSONObject
import org.junit.Test

/**
 * 端侧模型目录守卫：2026-12 调研批次（LFM3 / Spark-X2.6 / MiniCPM5）必须保持可下载。
 * 这些条目删了或改了 pullName，设置页会静默少一行；用测试让删除/改名直接红。
 */
class LocalCatalogTest {

    private fun spec(name: String) =
        LocalEngine.CATALOG.firstOrNull { it.pullName == name }

    @Test
    fun `调研批次三款必下模型在位`() {
        val lfm = spec("LiquidAI/LFM3-1.7B-GGUF")
        assertNotNull("LFM3-1.7B 目录项缺失", lfm)
        assertEquals("Q4_K_M", lfm!!.precision)
        assertEquals(HubSource.MODELSCOPE, lfm.hub)
        assertEquals(1050, lfm.approxMb)
        // 2026-12-07 真机复测后提为默认：32K needle 全过、峰 PSS 441MB
        // 2026-12-09：混合架构 KV 瘦（~1KB/token），64K/128K 真机针测全过 → 上限放开 128K
        assertEquals(32768, lfm.contextTokens)
        assertEquals(131072, lfm.maxContextTokens)

        val spark = spec("XHToken/Spark-X2.6-1.7B-GGUF")
        assertNotNull("Spark-X2.6-1.7B 目录项缺失", spark)
        assertEquals("Q4_K_M", spark!!.precision)
        assertEquals(HubSource.MODELSCOPE, spark.hub)

        val minicpm = spec("OpenBMB/MiniCPM5-2B-GGUF")
        assertNotNull("MiniCPM5-2B 目录项缺失", minicpm)
        assertEquals("Q4_K_M", minicpm!!.precision)
        assertEquals(HubSource.MODELSCOPE, minicpm.hub)
        // 2026-12-07 实测：nCtx < prompt 会在 llama_kv_cache::update SIGABRT，默认必须 16K
        assertEquals(16384, minicpm.contextTokens)
        assertEquals(16384, minicpm.maxContextTokens)
    }

    @Test
    fun `Spark4B 保留按钮但不标记实验`() {
        val spec = spec("XHToken/Spark-X2.6-4B-GGUF")
        assertNotNull("Spark-X2.6-4B 目录项缺失", spec)
        assertEquals("Q4_K_M", spec!!.precision)
        assertFalse(spec.experimental)
        assertTrue(spec.approxMb in 3000..4000)
    }

    @Test
    fun `MiniCPM5-15B 标记为实验且体积如实`() {
        val spec = spec("OpenBMB/MiniCPM5-15B-A2.5B-GGUF")
        assertNotNull("MiniCPM5-15B-A2.5B 目录项缺失", spec)
        assertTrue("15B MoE 必须标实验（超出手机可用内存）", spec!!.experimental)
        assertTrue(spec.approxMb >= 8000)
        assertTrue("note 必须写清 llama.cpp b12847+ 要求", spec.note?.contains("b12847") == true)
    }

    @Test
    fun `MiniCPM5-15B Q3 低内存实验档在位`() {
        val spec = spec("OpenBMB/MiniCPM5-15B-A2.5B-Q3_gud-LCO-GGUF")
        assertNotNull("15B Q3_gud-LCO 目录项缺失", spec)
        assertTrue(spec!!.experimental)
        assertEquals("Q3_gud-LCO", spec.precision)
        assertTrue(spec.approxMb in 6000..7000)
        assertTrue("note 必须写清 llama.cpp-omni 依赖", spec.note?.contains("llama.cpp-omni") == true)
    }

    @Test
    fun `目录 pullName 不重复且说明非空`() {
        val names = LocalEngine.CATALOG.map { it.pullName }
        assertEquals("CATALOG 有重复 pullName", names.size, names.distinct().size)
        LocalEngine.CATALOG.filter {
            it.pullName.contains("LFM3") || it.pullName.contains("Spark-X2.6") ||
                it.pullName.contains("MiniCPM5")
        }.forEach { spec ->
            assertNotNull("${spec.pullName} 缺 note", spec.note)
            assertTrue("${spec.pullName} note 为空", spec.note!!.isNotBlank())
        }
    }

    @Test
    fun `端侧思考映射保持基线且支持开关`() {
        assertNull("未给 thinking 时必须回退 Spec 默认", LocalEngine.thinkingOverride(null))
        assertEquals(false, LocalEngine.thinkingOverride(JSONObject("{\"type\":\"disabled\"}")))
        assertEquals(true, LocalEngine.thinkingOverride(JSONObject("{\"type\":\"enabled\"}")))
        assertNull(LocalEngine.thinkingOverride(JSONObject("{\"type\":\"extended\"}")))
        // 缺省必须仍为 Non-reasoning：不能让新档位把已验证基线偷偷改掉。
        LocalEngine.CATALOG.forEach {
            assertEquals("${it.pullName} 默认档被改", LocalProfile.NON_REASONING, it.defaultProfile)
        }
        for (name in listOf("LiquidAI/LFM3-1.7B-GGUF", "XHToken/Spark-X2.6-1.7B-GGUF",
            "OpenBMB/MiniCPM5-2B-GGUF")) {
            assertTrue("$name 已有思考 A/B 证据，必须标支持",
                LocalEngine.specFor(name).thinkingSupported)
        }
    }
}
