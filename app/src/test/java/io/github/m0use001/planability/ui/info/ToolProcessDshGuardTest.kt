package io.github.m0use001.planability.ui.info

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 2026-12-25 一次性根治门（对标 DSH 0.16.0 / 内核 0.3.0-rc.2）：
 *  ① DSH 过程流纯函数口径（三态措辞 / 活动聚合 / 时长 / 失败归因 / 参数摘要）；
 *  ② 掉帧根因的源码不变量（回调稳定化、StringBuilder 累积、1Hz 秒表隔离、思考预览窗口有界）。
 *
 * 任何一条被回退，本门必红——不是口头「没问题」。
 */
class ToolProcessDshGuardTest {

    private fun call(name: String, args: String = "{}") = ChainCall("$name#c", name, args)

    private fun src(rel: String): String {
        val f = listOf(File(rel), File("app", rel)).firstOrNull { it.isFile }
        assertTrue("源码不在了：$rel", f != null)
        return f!!.readText(Charsets.UTF_8).replace("\r\n", "\n")
    }

    private val chatScreen get() = src("src/main/java/io/github/m0use001/planability/ui/info/ChatScreen.kt")
    private val engine get() = src("src/main/java/io/github/m0use001/planability/ai/ChatEngine.kt")

    // ---------- ① DSH 三态措辞 ----------

    @Test
    fun `三态动词覆盖准备_进行_完成`() {
        assertEquals("准备读取文件", toolFamilyVerb(ToolFamily.READ, ToolPhase.PREPARE))
        assertEquals("正在读取文件", toolFamilyVerb(ToolFamily.READ, ToolPhase.RUNNING))
        assertEquals("已读取文件", toolFamilyVerb(ToolFamily.READ, ToolPhase.DONE))
        assertEquals("准备访问网页", toolFamilyVerb(ToolFamily.FETCH, ToolPhase.PREPARE))
        assertEquals("正在访问网页", toolFamilyVerb(ToolFamily.FETCH, ToolPhase.RUNNING))
        assertEquals("已访问网页", toolFamilyVerb(ToolFamily.FETCH, ToolPhase.DONE))
        assertEquals("准备修改文件", toolFamilyVerb(ToolFamily.MODIFY, ToolPhase.PREPARE))
        assertEquals("已调用工具", toolFamilyVerb(ToolFamily.OTHER, ToolPhase.DONE))
    }

    // ---------- ② DSH processTitle / thinkingTitle ----------

    @Test
    fun `活动标题按频次取前三并省略重复的已前缀`() {
        val calls = listOf(
            call("file_read_document"), call("file_read_document"), call("note_read"),
            call("todo_create"),
        )
        // READ 3 > TODO 1，两项合并省略第二项的「已」
        assertEquals("已读取文件并更新日程待办", processActivityTitle(calls))
    }

    @Test
    fun `三类以上用顿号拼接且超过四类加等`() {
        val calls = listOf(
            call("file_read_document"), call("web_search"), call("file_library_write"),
            call("todo_create"),
        )
        assertEquals("已读取文件、搜索、修改文件 等", processActivityTitle(calls))
    }

    @Test
    fun `无工具动作时思考标题是正在分析请求`() {
        assertEquals("正在分析请求", thinkingProcessTitle(emptyList()))
        assertTrue(thinkingProcessTitle(listOf(call("file_read_document"))).endsWith("，正在思考下一步"))
    }

    // ---------- ③ DSH 时长与摘要 ----------

    @Test
    fun `时长用秒与分秒`() {
        assertEquals("0秒", formatRunDuration(0L))
        assertEquals("9秒", formatRunDuration(9_999L))
        assertEquals("1分5秒", formatRunDuration(65_000L))
        assertEquals("12分0秒", formatRunDuration(720_000L))
    }

    @Test
    fun `摘要单行归一化且160字截断`() {
        assertEquals("a b c", compactDetail("  a\n b\t c  "))
        val long = "x".repeat(300)
        val out = compactDetail(long)
        assertEquals(160, out.length)
        assertTrue(out.endsWith("…"))
    }

    // ---------- ④ DSH 失败归因 ----------

    @Test
    fun `常见网络失败给可读原因`() {
        assertEquals("连接超时，请检查网络或稍后重试", toolFailureReason("[FAIL] java.net.SocketTimeoutException: timeout"))
        assertEquals("无法解析域名，请检查网络或 DNS 设置", toolFailureReason("[FAIL] Unable to resolve host \"api.example.com\""))
        assertEquals("连接被拒绝，请检查地址或代理", toolFailureReason("[FAIL] Connection refused: /127.0.0.1:4000"))
        assertEquals("请求过于频繁，稍后自动换号重试", toolFailureReason("[FAIL] 429 rate limit exceeded"))
        assertEquals("安全证书校验失败，请检查系统时间或代理", toolFailureReason("[FAIL] SSL certificate verify failed"))
        assertEquals(null, toolFailureReason("[OK] 成功"))
        assertEquals("文件不存在", toolFailureReason("[FAIL] 文件不存在"))
    }

    @Test
    fun `整轮收尾标签区分停止与失败`() {
        assertEquals("已停止", settledTurnLabel(5_000L, stopped = true, failed = false))
        assertEquals("处理失败", settledTurnLabel(5_000L, stopped = false, failed = true))
        assertEquals("已完成，用时 3分20秒", settledTurnLabel(200_000L, stopped = false, failed = false))
    }

    // ---------- ⑤ 掉帧根因源码不变量（回退即红） ----------

    @Test
    fun `聊天列表回调必须记忆化_历史气泡能skip`() {
        assertTrue("sendCard 必须 remember", chatScreen.contains("val sendCard: (String) -> Unit = remember"))
        assertTrue("exportCode 必须 remember", chatScreen.contains("val exportCode: (String, String) -> Unit = remember"))
        assertTrue("openFilePreview 必须 remember", chatScreen.contains("val openFilePreview: (String) -> Unit = remember"))
        assertTrue("onLongPress 必须 remember", chatScreen.contains("val onMsgLongPress = remember"))
        assertTrue("onSuggestion 必须 remember(currentId)", chatScreen.contains("val onSuggestion = remember(currentId)"))
        assertFalse("MessageList 调用点不得再内联 onLongPress lambda",
            chatScreen.contains("onLongPress = { haptics.perform"))
    }

    @Test
    fun `引擎每token累积必须是StringBuilder_只在节流点toString`() {
        assertTrue("Content 必须 append", engine.contains("roundContent.append(ev.text)"))
        assertTrue("Reasoning 必须 append", engine.contains("roundReasoning.append(ev.text)"))
        assertFalse("Content 不得再 += 全量拷贝", engine.contains("roundContent += ev.text"))
        assertFalse("Reasoning 不得再 += 全量拷贝", engine.contains("roundReasoning += ev.text"))
        assertTrue("flushRow 必须只在落盘窗口 toString", engine.contains("val content = contentSb.toString()"))
        assertTrue("flushStateRowThrottled 必须只在 commit 窗口 toString",
            engine.contains("val content = contentSb.toString()"))
    }

    @Test
    fun `思考流式预览必须有界_分享秒表不得重组整链`() {
        assertTrue("思考预览必须限尾窗", chatScreen.contains("msg.reasoning.takeLast(1200)"))
        assertTrue("过程链展开体必须拆成独立 composable", chatScreen.contains("private fun ChainExpandedBody("))
        assertTrue("链头 1Hz tick 必须隔离在链头分支", chatScreen.contains("""label = liveLabel ?: workLabel"""))
        assertTrue("pendingCall 必须取第一条未回执（串行引擎）",
            chatScreen.contains("calls.firstOrNull { resultOf(it) == null }"))
        assertFalse("pendingCall 不得再取 lastOrNull",
            chatScreen.contains("calls.lastOrNull { resultOf(it) == null }"))
    }

    @Test
    fun `过程流UI不得再出现emoji占位图标`() {
        val code = chatScreen.lines().filterNot { it.trimStart().startsWith("//") }.joinToString("\n")
        assertFalse("LiveToolRow 不得用 ⚙", code.contains("⚙"))
        assertFalse("LiveAgentRow 不得用 🤝", code.contains("🤝"))
        assertTrue("过程链展开体必须有活动分族", chatScreen.contains("calls.groupBy { toolFamily(it.name) }"))
        assertTrue("失败回执必须给归因", chatScreen.contains("toolFailureReason(msg.content)"))
        assertTrue("参数摘要必须截断", chatScreen.contains("compactDetail(it)"))
    }
}
