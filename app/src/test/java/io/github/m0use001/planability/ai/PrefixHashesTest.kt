package io.github.m0use001.planability.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 前缀分段哈希（2026-12-26）。真机◆：删除重发后的那一轮缓存命中 0，
 * 而上游缓存在 PC 重放里稳定——是 App 请求的开头变了，却没有快照可对比。
 * 契约：只改 system ⇒ 仅 sysHash 变；只改静态历史 ⇒ 仅 histHash 变；
 * 改最后一条 user 或易变尾部 ⇒ 两段都不变（那两处本来逐轮变，不该误报）。
 */
class PrefixHashesTest {

    private fun msgs(
        sys: String = "系统提示A",
        h1: String = "历史1",
        tail: String = "当前时间：12:08",
        user: String = "问题",
    ) = listOf(
        ChatApiMessage("system", sys),
        ChatApiMessage("user", h1),
        ChatApiMessage("assistant", "回答1"),
        ChatApiMessage("system", tail),   // 易变尾部（当前时间 + chips）
        ChatApiMessage("user", user),
    )

    @Test
    fun `只改第一条system_只有sysHash变`() {
        val (s0, h0) = ContextEngine.prefixHashes(msgs())
        val (s1, h1) = ContextEngine.prefixHashes(msgs(sys = "系统提示B"))
        assertNotEquals(s0, s1)
        assertEquals(h0, h1)
    }

    @Test
    fun `只改静态历史_只有histHash变`() {
        val (s0, h0) = ContextEngine.prefixHashes(msgs())
        val (s1, h1) = ContextEngine.prefixHashes(msgs(h1 = "历史1（被删重发改写）"))
        assertEquals(s0, s1)
        assertNotEquals(h0, h1)
    }

    @Test
    fun `改最后一条user或易变尾部_两段都不变`() {
        val (s0, h0) = ContextEngine.prefixHashes(msgs())
        assertEquals(s0 to h0, ContextEngine.prefixHashes(msgs(user = "另一个问题")))
        assertEquals(s0 to h0, ContextEngine.prefixHashes(msgs(tail = "当前时间：12:09")))
    }

    @Test
    fun `工具往返内容进histHash`() {
        val base = listOf(
            ChatApiMessage("system", "S"), ChatApiMessage("user", "q"),
            ChatApiMessage("assistant", "", toolCallsJson = "[1]"), ChatApiMessage("tool", "r"),
            ChatApiMessage("user", "q2"),
        )
        val changed = base.mapIndexed { i, m -> if (i == 2) m.copy(toolCallsJson = "[2]") else m }
        assertNotEquals(
            ContextEngine.prefixHashes(base).second,
            ContextEngine.prefixHashes(changed).second,
        )
    }

    @Test
    fun `没有静态历史时histHash为null而不是空串哈希`() {
        val (_, h) = ContextEngine.prefixHashes(listOf(ChatApiMessage("system", "S"), ChatApiMessage("user", "q")))
        assertNull(h)
    }
}
