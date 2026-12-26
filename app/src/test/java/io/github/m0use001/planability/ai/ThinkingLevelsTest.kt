package io.github.m0use001.planability.ai

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v54 思考档位五档（关/自适应/low/high/max）的契约测试。
 *
 * 2026-11-06 对 DeepSeek 官方 API 真探针实测的结论钉进代码：
 * - `thinking:{"type":"disabled"}` → 完全不思考（reasoning_content 空、completion_tokens=1）
 * - `reasoning_effort: low/high/max` → 均被接受（/models 声明 supported_levels，默认 high）
 * - 未知端点不能乱塞 `reasoning_effort`（未知字段有 400 风险）→ 退化为 thinking enabled
 */
class ThinkingLevelsTest {

    // ---------- 档位集合与展示 ----------

    @Test
    fun `五档集合顺序与唯一性`() {
        assertEquals(listOf("off", "", "low", "high", "max"), ThinkingLevels.ALL)
        assertEquals(ThinkingLevels.ALL.size, ThinkingLevels.ALL.distinct().size)
    }

    @Test
    fun `端侧统一五档且旧开关值迁移`() {
        // 2026-12-09：追加重档 ultra-64/ultra-128（长上下文，KV 瘦模型专属，见 LocalProfile）
        assertEquals(listOf("non-reasoning", "low", "medium", "high", "ultra", "ultra-64", "ultra-128"),
            ThinkingLevels.levelsFor(local = true))
        assertEquals(ThinkingLevels.ALL, ThinkingLevels.levelsFor(local = false))
        assertEquals("non-reasoning", ThinkingLevels.labelFor("", local = true))
        assertEquals("non-reasoning", ThinkingLevels.labelFor("off", local = true))
        assertEquals("medium", ThinkingLevels.labelFor("on", local = true))
        assertEquals("medium", ThinkingLevels.labelFor("max", local = true))
        // 旧五档的 ordinal 不因追加而漂移（滑条落位稳定）
        assertEquals(2, ThinkingLevels.sliderIndexFor("on", local = true))
        assertEquals(4, ThinkingLevels.sliderIndexFor("ultra", local = true))
        assertEquals(5, ThinkingLevels.sliderIndexFor("ultra-64", local = true))
        assertEquals(6, ThinkingLevels.sliderIndexFor("ultra-128", local = true))
        // 云端五档不受影响
        assertEquals(4, ThinkingLevels.sliderIndexFor("max", local = false))
        assertEquals("high", ThinkingLevels.labelFor("high", local = false))
    }

    @Test
    fun `本地专属档位切回云端归一为自适应`() {
        // 真机 2026-12-08：本地选 non-reasoning 后切回 deepseek-flash，云端滑条残留 non-reasoning。
        assertEquals("", ThinkingLevels.cloudLevelOf("non-reasoning"))
        assertEquals("", ThinkingLevels.cloudLevelOf("medium"))
        assertEquals("", ThinkingLevels.cloudLevelOf("ultra"))
        // 两端共用/云端原值不动
        assertEquals("off", ThinkingLevels.cloudLevelOf("off"))
        assertEquals("", ThinkingLevels.cloudLevelOf(""))
        assertEquals("low", ThinkingLevels.cloudLevelOf("low"))
        assertEquals("high", ThinkingLevels.cloudLevelOf("high"))
        assertEquals("max", ThinkingLevels.cloudLevelOf("max"))
    }

    @Test
    fun `展示名映射`() {
        assertEquals("关", ThinkingLevels.label("off"))
        assertEquals("自适应", ThinkingLevels.label(""))
        assertEquals("low", ThinkingLevels.label("low"))
        assertEquals("high", ThinkingLevels.label("high"))
        assertEquals("max", ThinkingLevels.label("max"))
        // 旧三档的 "on" 只在展示层兼容
        assertEquals("开", ThinkingLevels.label("on"))
    }

    // ---------- 滑条落位 ----------

    @Test
    fun `滑条落位与旧on兼容`() {
        assertEquals(0, ThinkingLevels.sliderIndex("off"))
        assertEquals(1, ThinkingLevels.sliderIndex(""))
        assertEquals(2, ThinkingLevels.sliderIndex("low"))
        assertEquals(3, ThinkingLevels.sliderIndex("high"))
        assertEquals(4, ThinkingLevels.sliderIndex("max"))
        // 旧 "on"（默认力度）落 high
        assertEquals(3, ThinkingLevels.sliderIndex("on"))
        // 未知值不越界
        assertEquals(0, ThinkingLevels.sliderIndex("bogus"))
    }

    // ---------- 请求体翻译（openai 兼容分支） ----------

    @Test
    fun `DeepSeek 力度档发 reasoning_effort`() {
        for (e in listOf("low", "high", "max")) {
            val b = JSONObject()
            applyOpenAiThinking(b, e, "https://api.deepseek.com")
            assertEquals(e, b.optString("reasoning_effort"))
            assertFalse("不应同时塞 thinking 字段", b.has("thinking"))
        }
    }

    @Test
    fun `DeepSeek 关档发 thinking disabled 自适应不发参数`() {
        val off = JSONObject()
        applyOpenAiThinking(off, "off", "https://api.deepseek.com")
        assertEquals("disabled", off.optJSONObject("thinking")?.optString("type"))
        assertFalse(off.has("reasoning_effort"))

        val auto = JSONObject()
        applyOpenAiThinking(auto, "", "https://api.deepseek.com")
        assertFalse("自适应=不发任何思考参数", auto.has("thinking") || auto.has("reasoning_effort"))
    }

    @Test
    fun `非 effort 端点力度档退化为 thinking enabled`() {
        for (e in listOf("low", "high", "max")) {
            val b = JSONObject()
            applyOpenAiThinking(b, e, "https://open.bigmodel.cn/api/paas/v4")
            assertEquals("enabled", b.optJSONObject("thinking")?.optString("type"))
            assertFalse("未知字段不塞（GLM 等可能 400）", b.has("reasoning_effort"))
        }
    }

    @Test
    fun `端侧新档名在本地与 DeepSeek 都有明确映射`() {
        val non = JSONObject()
        applyOpenAiThinking(non, "non-reasoning", "http://127.0.0.1:18181")
        assertEquals("disabled", non.optJSONObject("thinking")?.optString("type"))

        for (level in listOf("low", "medium", "high", "ultra")) {
            val local = JSONObject()
            applyOpenAiThinking(local, level, "http://127.0.0.1:18181")
            assertEquals("enabled", local.optJSONObject("thinking")?.optString("type"))
        }
        val medium = JSONObject()
        applyOpenAiThinking(medium, "medium", "https://api.deepseek.com")
        assertEquals("high", medium.optString("reasoning_effort"))
        val ultra = JSONObject()
        applyOpenAiThinking(ultra, "ultra", "https://api.deepseek.com")
        assertEquals("max", ultra.optString("reasoning_effort"))
    }

    @Test
    fun `旧on在任意端点都发 thinking enabled`() {
        val b = JSONObject()
        applyOpenAiThinking(b, "on", "https://api.deepseek.com")
        assertEquals("enabled", b.optJSONObject("thinking")?.optString("type"))
    }

    @Test
    fun `effort 判定只认 DeepSeek 官方域名`() {
        assertTrue(ThinkingLevels.supportsEffort("https://api.deepseek.com"))
        assertTrue(ThinkingLevels.supportsEffort("https://API.DeepSeek.com/v1"))
        assertFalse(ThinkingLevels.supportsEffort("https://api.deepinfra.com/v1/openai"))
        assertFalse(ThinkingLevels.supportsEffort("https://open.bigmodel.cn/api/paas/v4"))
    }

    // ---------- Anthropic 分支 ----------

    @Test
    fun `Anthropic 力度档退化为扩展思考 关与自适应不发`() {
        val on = JSONObject()
        applyAnthropicThinking(on, "on")
        assertEquals("extended", on.optJSONObject("thinking")?.optString("type"))

        for (e in listOf("low", "high", "max")) {
            val b = JSONObject()
            applyAnthropicThinking(b, e)
            assertEquals("力度档在 Anthropic 退化为扩展思考", "extended", b.optJSONObject("thinking")?.optString("type"))
        }

        val off = JSONObject()
        applyAnthropicThinking(off, "off")
        val auto = JSONObject()
        applyAnthropicThinking(auto, "")
        assertNull("off/自适应都不该发 thinking", off.optJSONObject("thinking"))
        assertNull(auto.optJSONObject("thinking"))
    }
}
