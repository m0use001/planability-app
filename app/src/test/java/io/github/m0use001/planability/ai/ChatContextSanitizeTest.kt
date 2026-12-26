package io.github.m0use001.planability.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 请求消息序列净化（2026-12-08 真机 400：◆「辅助学习微积分」报
 * 「an assistant message must follow a user message」）。
 *
 * 根因两处：capHistory 从尾部按组保留后首组可能是 assistant（user 前缀被裁）；
 * 历史里夹着**空 assistant**（工具轮中断留下的占位）。
 */
class ChatContextSanitizeTest {

    private fun user(text: String) = ChatApiMessage(role = "user", content = text)
    private fun assistant(text: String, calls: String = "") =
        ChatApiMessage(role = "assistant", content = text, toolCallsJson = calls)
    private fun tool(text: String, id: String = "c1") =
        ChatApiMessage(role = "tool", content = text, toolCallId = id)

    @Test
    fun `首条 assistant 前移到 user`() {
        val seq = listOf(assistant("旧回答"), user("你好"), assistant("在"))
        val out = sanitizeApiSequence(seq)
        assertEquals(listOf("user", "assistant"), out.map { it.role })
    }

    @Test
    fun `空 assistant 被丢弃`() {
        val seq = listOf(user("q"), assistant("", ""), assistant("有内容"))
        val out = sanitizeApiSequence(seq)
        assertEquals(2, out.size)
        assertTrue(out.none { it.content.isBlank() })
    }

    @Test
    fun `孤立 tool 被丢弃且同组多结果保留`() {
        // 孤立 tool：前面没有带 tool_calls 的 assistant
        val orphan = listOf(user("q"), tool("结果"), assistant("答"))
        assertEquals(2, sanitizeApiSequence(orphan).size)
        // 同组：assistant(tool_calls) + 两条 tool 结果都合法
        val grouped = listOf(
            user("q"),
            assistant("", "[{\"id\":\"c1\"}]"),
            tool("r1", "c1"),
            tool("r2", "c2"),
            assistant("答")
        )
        val out = sanitizeApiSequence(grouped)
        assertEquals(5, out.size)
        assertEquals(2, out.count { it.role == "tool" })
    }

    @Test
    fun `正常序列原样保留`() {
        val seq = listOf(user("q"), assistant("a"), user("q2"), assistant("a2"))
        assertEquals(seq, sanitizeApiSequence(seq))
    }

    @Test
    fun `空序列与无 user 序列不炸`() {
        assertEquals(0, sanitizeApiSequence(emptyList()).size)
        val noUser = listOf(assistant("a"), assistant("b"))
        assertEquals(2, sanitizeApiSequence(noUser).size)
    }
}
