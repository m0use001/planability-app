package io.github.m0use001.planability.ai.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * /v1/models 只报当前模型时，「模型与智能体」的扫描模型只能把历史上选中的那几个
 * 写进 ai_models——真机表现是「本地 NPU 只有两个旧 Qwen、新模型扫不到」
 * （2026-12-08 用户实拍）。modelsListJson 必须报全量且当前项在内。
 */
class ModelsEndpointTest {

    @Test
    fun `列全量且 selected 在内`() {
        val json = LocalOpenAiServer.modelsListJson(
            listOf("LiquidAI/LFM3-1.7B-GGUF", "unsloth/Qwen3-0.6B-GGUF", "OpenBMB/MiniCPM5-2B-GGUF")
        )
        val data = JSONObject(json).getJSONArray("data")
        assertEquals(3, data.length())
        assertEquals("LiquidAI/LFM3-1.7B-GGUF", data.getJSONObject(0).getString("id"))
        assertEquals("model", data.getJSONObject(0).getString("object"))
        assertEquals("qualcomm-geniex", data.getJSONObject(0).getString("owned_by"))
    }

    @Test
    fun `空列表序列化为空 data 不炸`() {
        val data = JSONObject(LocalOpenAiServer.modelsListJson(emptyList())).getJSONArray("data")
        assertEquals(0, data.length())
    }

    @Test
    fun `selected 必须出现在结果里`() {
        val selected = "unsloth/Qwen3.5-2B-GGUF"
        val names = buildList {
            add(selected)
            addAll(listOf("LiquidAI/LFM3-1.7B-GGUF", selected))
        }.distinct()
        val json = LocalOpenAiServer.modelsListJson(names)
        assertTrue(json.contains(selected))
    }
}