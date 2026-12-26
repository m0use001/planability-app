package io.github.m0use001.planability.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 云端端点拒绝「客户端工具 + 思考关」时的翻档重发判据（2026-12-14 加）。
 *
 * 真机实证：会话用 deepseek-flash（api.deepseek.com）+ 思考档「关」+ 自动执行（带客户端
 * 工具）→ HTTP 400：
 * `tools: client tools can only be used together with deepseek_web_search in thinking mode`。
 * 自适应（thinking=""）= 不发思考参数（服务端默认思考开），是已知可跑态 → 翻档重发一次。
 */
class AiStreamThinkingRetryTest {

    private val err = """{"error":{"message":"tools: client tools can only be used together with `deepseek_web_search` in thinking mode","type":"invalid_request_error"}}"""

    @Test
    fun `云端 tools + 思考关 被点名 thinking mode 时翻档重发`() {
        assertTrue(
            shouldRetryThinkingOn(
                code = 400, errText = err, localTarget = false,
                thinking = "off", hasTools = true, alreadyUsed = false
            )
        )
        // 旧值 non-reasoning 同样是「关」的另一写法
        assertTrue(
            shouldRetryThinkingOn(
                code = 400, errText = err, localTarget = false,
                thinking = "non-reasoning", hasTools = true, alreadyUsed = false
            )
        )
    }

    @Test
    fun `不带工具、非思考关、端侧、已用过、非 4xx 一律不翻档`() {
        // 没带工具：不是这个错因
        assertFalse(
            shouldRetryThinkingOn(
                code = 400, errText = err, localTarget = false,
                thinking = "off", hasTools = false, alreadyUsed = false
            )
        )
        // 不是「思考关」：用户选的就是别的档，不该替他改
        assertFalse(
            shouldRetryThinkingOn(
                code = 400, errText = err, localTarget = false,
                thinking = "", hasTools = true, alreadyUsed = false
            )
        )
        assertFalse(
            shouldRetryThinkingOn(
                code = 400, errText = err, localTarget = false,
                thinking = "high", hasTools = true, alreadyUsed = false
            )
        )
        // 端侧走另一条去工具降级链
        assertFalse(
            shouldRetryThinkingOn(
                code = 400, errText = err, localTarget = true,
                thinking = "off", hasTools = true, alreadyUsed = false
            )
        )
        // 只翻一次，不许无限重试
        assertFalse(
            shouldRetryThinkingOn(
                code = 400, errText = err, localTarget = false,
                thinking = "off", hasTools = true, alreadyUsed = true
            )
        )
        // 5xx 是服务端故障，不是这个组合被拒
        assertFalse(
            shouldRetryThinkingOn(
                code = 500, errText = err, localTarget = false,
                thinking = "off", hasTools = true, alreadyUsed = false
            )
        )
        // 报错没点名 thinking mode：不是这个错因，别乱翻
        assertFalse(
            shouldRetryThinkingOn(
                code = 400, errText = """{"error":{"message":"invalid api key"}}""",
                localTarget = false, thinking = "off", hasTools = true, alreadyUsed = false
            )
        )
    }
}
