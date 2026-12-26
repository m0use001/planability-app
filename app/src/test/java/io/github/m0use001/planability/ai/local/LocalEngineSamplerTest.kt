package io.github.m0use001.planability.ai.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject

/**
 * 端侧默认采样必须是**贪心**（2026-12-15 真机事故的回归门）。
 *
 * 背景：App 此前不传 samplerConfig，GenieX 走插件默认采样（实测≈temperature 1.0），
 * 同一份 LFM3-repair Q4_K_M 权重在真机上 15 场景 pass⁵ 只有 0.5333 / mean 0.7867，
 * 而 PC 同权重贪心口径是 0.9333 / 0.9333（PC 温度曲线 t=1.0 → 0.4667/0.7867，与真机吻合）。
 * 掉分的根因是采样没钉，不是模型不行。
 *
 * 这条门只钉「默认采样参数」，具体数值改动必须同步更新本测试与
 * ◆/planability-ondevice-deploy-recipe.md §3.4。
 */
class LocalEngineSamplerTest {

    @Test
    fun defaultSamplerIsGreedy() {
        val s = LocalEngine.DEFAULT_LOCAL_SAMPLER
        // GenieX 把 temperature=0 当成「未设置」→ 仍走默认高温，必须用极小非零值
        assertEquals(0.01f, s.temperature, 0.0001f)
    }

    @Test
    fun defaultSamplerUsesSafeLlamaValues() {
        val s = LocalEngine.DEFAULT_LOCAL_SAMPLER
        // topP=1 等价于关闭；topK=40 是 llama.cpp 默认；penalties 0 表示不启用；
        // repetitionPenalty=1.1 是 llama.cpp 默认（**不能给 0**：那是字面值会毁掉生成）
        assertEquals(1f, s.topP, 0.0001f)
        assertEquals(1, s.topK)
        assertEquals(0f, s.minP, 0.0001f)
        assertEquals(1.1f, s.repetitionPenalty, 0.0001f)
        assertEquals(0f, s.presencePenalty, 0.0001f)
        assertEquals(0f, s.frequencyPenalty, 0.0001f)
        assertEquals(0, s.seed)
    }

    @Test
    fun defaultSamplerTemperatureBelowOne() {
        assertTrue(
            "端侧小模型用高温采样只会增加胡编与不一致（pass^5 掉分）",
            LocalEngine.DEFAULT_LOCAL_SAMPLER.temperature < 0.05f
        )
    }

    @Test
    fun grammarIsParsedFromRequest() {
        val g = "root ::= \"OK\""
        assertEquals(g, LocalOpenAiServer.parseGrammar(JSONObject().put("grammar", g)))
        assertEquals(g, LocalOpenAiServer.parseGrammar(JSONObject().put("grammar_string", g)))
        // llama.cpp 字段名优先
        assertEquals(g, LocalOpenAiServer.parseGrammar(
            JSONObject().put("grammar", g).put("grammar_string", "other")))
    }

    @Test
    fun emptyGrammarIsDisabled() {
        assertNull(LocalOpenAiServer.parseGrammar(JSONObject()))
        assertNull(LocalOpenAiServer.parseGrammar(JSONObject().put("grammar", "  ")))
    }
}
