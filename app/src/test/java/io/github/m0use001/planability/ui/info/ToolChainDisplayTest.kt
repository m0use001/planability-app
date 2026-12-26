package io.github.m0use001.planability.ui.info

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **工具链显示口径**（2026-12-18，逆向 ZCode 渲染层后对齐）的纯函数守卫。
 *
 * ZCode 的 `chat.toolCall.*` 词表 + 渲染层（app.asar → out/renderer/assets/styles-*.js）：
 * 每调用一行 = 状态动词（正在读取/已读取…）+ 具体目标（路径/query/命令），
 * 组标题 = 族名 + 桶计数（读 N 个文件 / 搜索 N 次 / 列 N 项 / 取 N 次），
 * 状态独立标注（已完成 / 执行失败 / 已拒绝 / 执行中 / 已停止）。
 */
class ToolChainDisplayTest {

    private fun call(name: String, args: String) = ChainCall("$name#c1", name, args)

    // ---------- 1) 族映射 ----------

    @Test
    fun `工具归入对应族`() {
        assertEquals(ToolFamily.READ, toolFamily("file_read_document"))
        assertEquals(ToolFamily.READ, toolFamily("note_read"))
        assertEquals(ToolFamily.SEARCH, toolFamily("web_search"))
        assertEquals(ToolFamily.SEARCH, toolFamily("note_search"))
        assertEquals(ToolFamily.LIST, toolFamily("file_library_list"))
        assertEquals(ToolFamily.FETCH, toolFamily("web_fetch"))
        assertEquals(ToolFamily.MODIFY, toolFamily("file_library_write"))
        assertEquals(ToolFamily.MODIFY, toolFamily("note_edit"))
        assertEquals(ToolFamily.TODO, toolFamily("todo_edit"))
        assertEquals(ToolFamily.TODO, toolFamily("schedule_create"))
        assertEquals(ToolFamily.OTHER, toolFamily("model_switch"))
    }

    // ---------- 2) 动词态 ----------

    @Test
    fun `运行中与完成的动词不同`() {
        assertEquals("正在读取", toolFamilyVerb(ToolFamily.READ, running = true))
        assertEquals("已读取", toolFamilyVerb(ToolFamily.READ, running = false))
        assertEquals("正在搜索", toolFamilyVerb(ToolFamily.SEARCH, running = true))
        assertEquals("已搜索", toolFamilyVerb(ToolFamily.SEARCH, running = false))
    }

    // ---------- 3) 目标抽取 ----------

    @Test
    fun `读文件的目标是路径`() {
        val args = """{"path": "项目文件/资料/Chp7/7.1.pptx"}"""
        assertEquals("项目文件/资料/Chp7/7.1.pptx", toolCallTarget("file_read_document", args))
    }

    @Test
    fun `搜索的目标是 query`() {
        val args = """{"query": "2026年12月英语四级笔试考试时间", "count": 5}"""
        assertEquals("2026年12月英语四级笔试考试时间", toolCallTarget("web_search", args))
    }

    @Test
    fun `抓取的目标是 url`() {
        assertEquals("https://example.com/a", toolCallTarget("web_fetch", """{"url":"https://example.com/a"}"""))
    }

    @Test
    fun `参数为空或非 JSON 时目标为空串不抛`() {
        assertEquals("", toolCallTarget("file_library_list", "{}"))
        assertEquals("", toolCallTarget("file_read_document", "not-json"))
        assertEquals("", toolCallTarget("file_read_document", ""))
    }

    // ---------- 4) 单行标题：动词 + 目标 ----------

    @Test
    fun `行标题=状态动词加目标`() {
        val c = call("file_read_document", """{"path":"讲义/4.4.pdf"}""")
        assertEquals("正在读取 · 讲义/4.4.pdf", toolCallHeadline(c, running = true))
        assertEquals("已读取 · 讲义/4.4.pdf", toolCallHeadline(c, running = false))
    }

    @Test
    fun `没抽到目标时只留动词不拖一个空点`() {
        val c = call("file_library_list", "{}")
        assertEquals("已列出", toolCallHeadline(c, running = false))
    }

    // ---------- 5) 折叠态统计（照抄 ZCode chat.summaryGroup.*） ----------

    @Test
    fun `查阅类统一记作已查阅 N 项`() {
        val calls = listOf(
            call("file_read_document", """{"path":"a"}"""),
            call("file_read_document", """{"path":"b"}"""),
            call("web_search", """{"query":"x"}"""),
            call("web_fetch", """{"url":"u"}"""),
        )
        assertEquals("已查阅 4 项", chainStatistics(calls))
    }

    @Test
    fun `修改类按去重文件数记作已修改 N 文件`() {
        val calls = listOf(
            call("file_library_write", """{"path":"讲义/a.md"}"""),
            call("note_edit", """{"path":"笔记/b.md"}"""),
            call("note_edit", """{"path":"笔记/b.md"}"""),
        )
        assertEquals("已修改 2 文件", chainStatistics(calls))
    }

    @Test
    fun `修改类没有路径时记作已修改 N 次路径未知`() {
        val calls = listOf(call("undo_last_write", "{}"))
        assertEquals("已修改 1 次（路径未知）", chainStatistics(calls))
    }

    @Test
    fun `多类混合按 ZCode 顺序用中文逗号拼接`() {
        val calls = listOf(
            call("file_read_document", """{"path":"a"}"""),
            call("todo_create", """{"title":"t"}"""),
            call("note_edit", """{"path":"b"}"""),
        )
        assertEquals("已查阅 1 项，已执行 1 项，已修改 1 文件", chainStatistics(calls))
    }

    @Test
    fun `没有工具调用时回退思考`() {
        assertEquals("思考", chainStatistics(emptyList()))
    }

    // ---------- 6) 回执状态 ----------

    @Test
    fun `回执前缀映射到状态`() {
        assertEquals(ToolResultStatus.COMPLETED, toolResultStatus("[OK] 读到 10 页", false))
        assertEquals(ToolResultStatus.FAILED, toolResultStatus("[FAIL] 文件不存在", false))
        assertEquals(ToolResultStatus.DENIED, toolResultStatus("[DENIED] 用户拒绝", false))
        assertEquals(ToolResultStatus.RUNNING, toolResultStatus(null, running = true))
        assertEquals(ToolResultStatus.STOPPED, toolResultStatus(null, running = false))
    }

    // ---------- 7) 接入点守卫（源码级） ----------

    @Test
    fun `过程链与活行都接了新口径`() {
        val src = java.io.File("app/src/main/java/io/github/m0use001/planability/ui/info/ChatScreen.kt")
            .takeIf { it.exists() }?.readText() ?: return
        assertTrue("折叠态标题没挂 ZCode 统计", src.contains("chainStatistics(calls)"))
        assertTrue("折叠态标题格式必须是「已工作 X 秒：<统计>」", src.contains("append(\"：\").append(stats)"))
        assertTrue("展开区没按「动词·目标」画行", src.contains("toolCallHeadline(call, running)"))
        assertTrue("展开区没标状态", src.contains("toolResultStatus(result?.content, running)"))
        assertTrue("活行没按「动词·目标」显示", src.contains("toolCallHeadline(current, running = true)"))
        assertTrue("运行中的链头没显示正在跑的那条动作", src.contains("toolCallHeadline(it, running = true)"))
    }
}
