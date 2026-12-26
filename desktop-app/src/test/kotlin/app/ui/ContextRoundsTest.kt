package app.ui

import org.json.JSONArray
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 上下文轮览纯函数门（2026-12-21 phone-c 第二十一批 Top6）。
 * 手机真源 = ai/ChatContext.kt chatRounds（user 边界分轮 + 首行预览）+ ContextEditorScreen 连续选区。
 * 植入故障已验证：把分轮边界改成 assistant → 分轮用例红；选区扩选逻辑反向 → 选区用例红。
 */
class ContextRoundsTest {

    private fun msg(role: String, content: String) = JSONObject().put("role", role).put("content", content)

    private fun history(vararg pairs: Pair<String, String>): List<JSONObject> =
        pairs.map { msg(it.first, it.second) }

    @Test
    fun `按 user 边界分轮 assistant tool 归前一轮`() {
        val h = history(
            "user" to "问题一第一行\n问题一第二行",
            "assistant" to "回答一",
            "tool" to "工具回灌",
            "user" to "问题二",
            "assistant" to "回答二",
        )
        val rounds = ContextRounds.group(h)
        assertEquals(2, rounds.size)
        assertEquals(0..2, rounds[0].indexRange) // user + assistant + tool
        assertEquals("问题一第一行", rounds[0].preview)
        assertEquals(listOf("user", "assistant", "tool"), rounds[0].roles)
        assertEquals(3..4, rounds[1].indexRange)
    }

    @Test
    fun `token 口径 content 加 tool_calls 除4`() {
        val m = msg("user", "abcd").put("tool_calls", "efgh")
        assertEquals(2, ContextRounds.tokensOf(m)) // 8 chars +3 /4 = 2
        assertEquals(1, ContextRounds.tokensOf(msg("user", "a")))
    }

    @Test
    fun `连续选区 相邻扩选 边缘缩选 点内部清空`() {
        assertEquals(0 to 0, ContextRounds.toggleSelection(-1, -1, 0))
        assertEquals(0 to 1, ContextRounds.toggleSelection(0, 0, 1))       // 相邻扩
        assertEquals(0 to 0, ContextRounds.toggleSelection(0, 1, 1))       // 边缘缩
        assertEquals(3 to 3, ContextRounds.toggleSelection(0, 1, 3))       // 非相邻 → 从该轮重开
        assertEquals(-1 to -1, ContextRounds.toggleSelection(0, 2, 1))      // 点选区内部 → 全清
    }

    @Test
    fun `选区文本按 role 标注`() {
        val h = history("user" to "甲", "assistant" to "乙", "user" to "丙", "assistant" to "丁")
        val rounds = ContextRounds.group(h)
        val text = ContextRounds.selectedText(h, rounds, 0 to 1) // 第0~1轮 = 索引 0..3（甲/乙/丙/丁）
        assertTrue("[user] 甲" in text && "[assistant] 乙" in text && "[user] 丙" in text)
        // 选 0..0（仅第0轮）才不含丁
        val one = ContextRounds.selectedText(h, rounds, 0 to 0)
        assertTrue("[user] 甲" in one && "[assistant] 乙" in one)
        assertTrue("[user] 丙" !in one && "[assistant] 丁" !in one, "选区外的轮不能进导出文本")
    }
}
