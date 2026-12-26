package io.github.m0use001.planability.ai.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-09 端侧工具调用全链路：四款模型探针实录格式逐一钉死。 */
class LocalToolCallsTest {

    @Test
    fun `Spark 的 JSON 形式调用被剥出`() {
        val text = "The user wants me to call it.</think" + "Ϩ" +
            "\n{\"name\":\"__probe\",\"arguments\":{\"x\":\"1\"}}\n" + "Ϩ"
        val (clean, calls) = parseLocalToolCalls(text)
        assertEquals(1, calls.size)
        assertEquals("__probe", calls[0].name)
        assertEquals("1", org.json.JSONObject(calls[0].argumentsJson).getString("x"))
        assertTrue(!clean.contains("__probe") || clean.trim().isEmpty())
    }

    @Test
    fun `Qwen35 与 LFM3 的 markup 形式被剥出`() {
        val text = "Ϩ" + "\n<function=__probe>\n<parameter=x>\n1\n</parameter>\n</function>\n" + "Ϩ"
        val (clean, calls) = parseLocalToolCalls(text)
        assertEquals(1, calls.size)
        assertEquals("__probe", calls[0].name)
        // 数字尽量还原为原生类型
        assertEquals(1, org.json.JSONObject(calls[0].argumentsJson).getInt("x"))
        assertEquals("", clean)
    }

    @Test
    fun `MiniCPM5 的 param-name 形式被剥出`() {
        val text = "<function name=\"__probe\"><param name=\"x\">1</param></function>"
        val (clean, calls) = parseLocalToolCalls(text)
        assertEquals(1, calls.size)
        assertEquals("__probe", calls[0].name)
        assertEquals(1, org.json.JSONObject(calls[0].argumentsJson).getInt("x"))
        assertEquals("", clean)
    }

    @Test
    fun `tool_call 包裹与正文保留`() {
        val text = "先想一下。</think" + "<tool_call" + ">" +
            "\n<function=note_add>\n<parameter=title>\n购物\n</parameter>\n</function>\n</tool_call" + ">"
        val (clean, calls) = parseLocalToolCalls(text)
        assertEquals(1, calls.size)
        assertEquals("note_add", calls[0].name)
        assertTrue("正文应保留", clean.contains("先想一下"))
        assertTrue("标记应剥净：$clean", !clean.contains("<function") && !clean.contains("tool_call"))
    }

    @Test
    fun `纯文本零改动`() {
        val (clean, calls) = parseLocalToolCalls("今天天气不错，我们出去走走。")
        assertEquals("今天天气不错，我们出去走走。", clean)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `assistant tool_calls 序列化回模板文本`() {
        val json = """[{"id":"call_0","type":"function","function":{"name":"__probe","arguments":"{\"x\":\"1\"}"}}]"""
        val s = serializeToolCallsForTemplate(json)
        assertTrue(s.contains("__probe"))
        assertTrue(s.contains("Ϩ"))
        assertEquals("", serializeToolCallsForTemplate("not json"))
    }
}
