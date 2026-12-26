package io.github.m0use001.planability.ai

import io.github.m0use001.planability.data.ChatMessage
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 上下文预算必须**算上思考**（2026-12-16 修）。
 *
 * 用户实报「AI 输出变得极其卡顿，几个 tok/s」。取证：同一会话的请求日志
 * `msgs=14 chars=18352`，而这 14 条消息另带约 11.7K 字 **reasoning**——
 * DeepSeek 系思考模式**必须原样回传 reasoning_content**（不带就 400），
 * 所以真实载荷 ≈ 38K token，而预算（默认 12K）只按 content+toolCallsJson 估算 →
 * 「12K 预算」实际发出去 3 倍多 → 每个 token attend 38K → 解码从 ~16 tok/s 塌到 ~4。
 *
 * 本测试钉住：**估算含 reasoning**、**预算真裁得掉**（用真实量级的中文思考）。
 */
class ContextBudgetReasoningTest {

    /** 真实量级：assistant 正文几百字 + 思考一两千字（中文 ≈ 1 token/字） */
    private fun turn(id: Long): List<ChatApiMessage> = listOf(
        ChatApiMessage("user", "第 $id 个问题"),
        ChatApiMessage(
            "assistant",
            "回答正文 $id",
            "",
            reasoning = "思".repeat(1500 + id.toInt() * 100)
        )
    )

    @Test
    fun `估算必须把 reasoning 算进去`() {
        val withReasoning = ChatApiMessage("assistant", "短正文", "", reasoning = "思".repeat(4000))
        val withoutReasoning = ChatApiMessage("assistant", "短正文", "", reasoning = "")
        assertTrue(
            "带 4000 字中文思考的估算应明显大于不带思考的",
            estApiMessageTokens(withReasoning) > estApiMessageTokens(withoutReasoning) + 3000
        )
    }

    @Test
    fun `DB 侧估算同样要算 reasoning`() {
        val m = ChatMessage(
            id = 1, sessionId = 1, role = "assistant", content = "短正文",
            reasoning = "思".repeat(4000)
        )
        val plain = ChatMessage(id = 1, sessionId = 1, role = "assistant", content = "短正文")
        assertTrue(
            "DB 侧估算也漏了 reasoning",
            estMessageTokens(m) > estMessageTokens(plain) + 3000
        )
    }

    @Test
    fun `预算必须裁掉「正文很短但思考很长」的历史`() {
        val msgs = (1L..7L).flatMap { turn(it) }
        val budget = 12000
        val kept = ContextEngine.capHistory(msgs, budget)
        val keptTokens = kept.sumOf { estApiMessageTokens(it) }
        assertTrue(
            "裁后估算（$keptTokens）应 ≤ 预算（$budget）——否则超长的思考会撑爆上下文",
            keptTokens <= budget
        )
        assertTrue(
            "必须真的裁掉了一部分（kept=${kept.size}/${msgs.size}）",
            kept.size < msgs.size
        )
        // 关键：旧口径（不算 reasoning）会**几乎全留下** → 这条断言就是它的回归网
        assertTrue(
            "按含思考的估算必须真的裁掉一部分（kept=${kept.size}/${msgs.size}）",
            kept.size < msgs.size
        )
    }
}
