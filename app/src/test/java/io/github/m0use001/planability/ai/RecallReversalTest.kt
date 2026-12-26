package io.github.m0use001.planability.ai

import io.github.m0use001.planability.data.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecallReversalTest {

    private fun msg(
        role: String,
        content: String = "",
        toolCallsJson: String = "",
        createdAt: Long = 100,
    ) = ChatMessage(sessionId = 1, role = role, content = content, toolCallsJson = toolCallsJson, createdAt = createdAt)

    private fun calls(vararg pairs: Pair<String, String>): String {
        // args 是字符串字段：JSON 转义后内嵌
        val items = pairs.joinToString(",") { (name, args) ->
            val esc = args.replace("\\", "\\\\").replace("\"", "\\\"")
            """{"id":"c${name.hashCode()}","name":"$name","args":"$esc"}"""
        }
        return "[$items]"
    }

    @Test
    fun toolCallsJson提取memory_add内部名() {
        val m = msg(
            role = "assistant",
            toolCallsJson = calls("memory_add" to """{"name":"主角设定","body":"17岁"}""")
        )
        assertEquals(listOf("主角设定"), RecallReversal.memoryAddInternalNames(listOf(m)))
    }

    @Test
    fun 非memory_add工具忽略() {
        val m = msg(
            role = "assistant",
            toolCallsJson = calls("todo_create" to """{"title":"作业"}""")
        )
        assertTrue(RecallReversal.memoryAddInternalNames(listOf(m)).isEmpty())
    }

    @Test
    fun tool结果行兜底提取内部名称() {
        val m = msg(role = "tool", content = "已记住：湘西赶尸传人（内部名称 主角设定）")
        assertEquals(listOf("主角设定"), RecallReversal.memoryAddInternalNames(listOf(m)))
    }

    @Test
    fun 双层并集去重() {
        val a = msg(role = "assistant", toolCallsJson = calls("memory_add" to """{"name":"白帝城","body":"据点"}"""))
        val t = msg(role = "tool", content = "已记住：据点（内部名称 白帝城）")
        assertEquals(listOf("白帝城"), RecallReversal.memoryAddInternalNames(listOf(a, t)))
    }

    @Test
    fun 坏JSON不炸() {
        val m = msg(role = "assistant", toolCallsJson = "[broken")
        assertTrue(RecallReversal.memoryAddInternalNames(listOf(m)).isEmpty())
        val badArgs = msg(
            role = "assistant",
            toolCallsJson = """[{"id":"c1","name":"memory_add","args":"not json"}]"""
        )
        assertTrue(RecallReversal.memoryAddInternalNames(listOf(badArgs)).isEmpty())
    }

    @Test
    fun 无名args跳过() {
        val m = msg(
            role = "assistant",
            toolCallsJson = calls("memory_add" to """{"body":"只有正文"}""")
        )
        assertTrue(RecallReversal.memoryAddInternalNames(listOf(m)).isEmpty())
    }

    @Test
    fun 空输入返回空() {
        assertTrue(RecallReversal.memoryAddInternalNames(emptyList()).isEmpty())
    }

    /** 2026-12-09 用户拍板：撤回回收走**真删**（softDelete），不许退回「标已失效」墓碑——
     *  墓碑曾被 memory_search 按名直查口连正文端给模型，AI 照读旧设定、还把墓碑当
     *  「误标」另写一条现行记录（用户实录）。两处源码结构钉死，防回潮。 */
    @Test
    fun 撤回回收必须真删且作废条目不给正文() {
        val revocation = java.io.File(
            "src/main/java/io/github/m0use001/planability/ai/RecallReversal.kt"
        ).readText()
        assertTrue(
            "撤回回收必须走 softDelete（真删）",
            revocation.contains("Graph.memories.softDelete(mem.id)")
        )
        assertTrue(
            "撤回回收不许再走 markInvalid（墓碑会被按名直查连正文端给模型）",
            !revocation.contains("markInvalid")
        )
        val tools = java.io.File(
            "src/main/java/io/github/m0use001/planability/ai/ptl/ToolExecImpls.kt"
        ).readText()
        val search = tools.substringAfter("\"memory_search\" -> {").substringBefore("\"memory_add\" -> {")
        assertTrue(
            "memory_search 按名直查已作废条目必须拦下正文（voided 分支在前）",
            search.contains("if (voided)") &&
                Regex("if \\(voided\\)\\s*\\{[\\s\\S]*?没有可读的现行内容").containsMatchIn(search)
        )
        assertTrue(
            "voided 分支不得拼接 description/body（否则墓碑照读回潮）",
            Regex("if \\(voided\\)\\s*\\{[\\s\\S]*?\\n\\s*\\}")
                .find(search)?.value?.let { b ->
                    !b.contains("exact.body") && !b.contains("exact.description")
                } == true
        )
    }
}
