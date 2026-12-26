package app.ui.pages

import io.github.m0use001.planability.desktop.core.tools.AutomationTools
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import app.ui.automation.automationLogLines
import app.ui.automation.automationLastRunLabel
import app.ui.automation.automationTriggerLabel
import app.ui.memories.memoryRowSub
import app.ui.memories.memoryTypeCounts
import app.ui.memories.memoryVisible
import org.json.JSONObject

/**
 * C4 子页判据门（纯函数五组，全可确定性红）：自动化触发摘要/运行相对时间/日志行渲染，
 * 记忆可见性（与 CoreTools.memory_search 同判据）/行副题/分型计数。
 */
class SubpagesGuardTest {

	// ---------- automation ----------

	@Test
	fun `trigger label covers every shape`() {
		assertEquals("手动（点运行）", automationTriggerLabel(JSONObject().put("manual", true).put("intervalMinutes", 5)))
		assertEquals("每 30 分钟", automationTriggerLabel(JSONObject().put("intervalMinutes", 30)))
		assertEquals("每天 08:05", automationTriggerLabel(JSONObject().put("dailyHour", 8).put("dailyMinute", 5)))
		assertEquals("无触发器", automationTriggerLabel(JSONObject()))
	}

	@Test
	fun `last run label buckets are monotonic and never future-blaming`() {
		val now = System.currentTimeMillis()
		assertEquals("从未运行", automationLastRunLabel(0, now))
		assertEquals("刚刚运行过", automationLastRunLabel(now - 30_000, now))
		assertEquals("5 分钟前运行", automationLastRunLabel(now - 5 * 60_000L, now))
		assertEquals("3 小时前运行", automationLastRunLabel(now - 3 * 3_600_000L, now))
		assertEquals("2 天前运行", automationLastRunLabel(now - 2 * 86_400_000L, now))
	}

	@Test
	fun `log rows newest first and failures carry reason`() {
		val rows = listOf(
			JSONObject().put("at", 1000).put("ok", true).put("summary", "第一行成功\n第二行被弃"),
			JSONObject().put("at", 2000).put("ok", false).put("error", "回合返回空答案"),
		)
		val out = automationLogLines(rows, maxRows = 5)
		assertEquals(2, out.size)
		assertTrue(out[0].startsWith("01-01"), "新在后→展示最新在前：$out")
		assertTrue("✗ 回合返回空答案" in out[0], "失败行必须带原因")
		assertTrue("✓ 第一行成功" in out[1] && "第二行被弃" !in out[1], "成功行取摘要首行")
	}

	@Test
	fun `isDue semantics shared with engine not reimplemented`() {
		// 概览「此刻到期」必须直接用 AutomationEngine.isDue（单源判据）——这里钉住该函数仍在工作区源码里被页面调用
		val src = File("src/main/kotlin/app/ui/automation/AutomationsPane.kt")
			.let { if (it.isFile) it else File("desktop-app/src/main/kotlin/app/ui/automation/AutomationsPane.kt") }
			.readText(Charsets.UTF_8)
		assertTrue("AutomationEngine.isDue" in src, "页面自己重算到期=第二份判据（会漂移）")
	}

	// ---------- memories ----------

	@Test
	fun `invalidated entries are hidden not deleted`() {
		assertTrue(memoryVisible(JSONObject().put("name", "n")))
		assertFalse(memoryVisible(JSONObject().put("invalidAt", 123L)))
		assertTrue(memoryVisible(JSONObject().put("invalidAt", JSONObject.NULL)))
	}

	@Test
	fun `row sub shows type and coarse freshness`() {
		val now = System.currentTimeMillis()
		val m = JSONObject().put("type", "preference").put("updatedAt", now - 3 * 86_400_000L)
		val s = memoryRowSub(m, now)
		assertTrue("preference" in s && "3 天前更新" in s, s)
		assertTrue("今天更新" in memoryRowSub(JSONObject().put("updatedAt", now), now))
		assertTrue("未知时间" in memoryRowSub(JSONObject(), now))
	}

	@Test
	fun `type counts sort by volume then name deterministically`() {
		val l = listOf(
			JSONObject().put("type", "note"), JSONObject().put("type", "note"),
			JSONObject().put("type", "fact"), JSONObject().put("type", "skill"),
			JSONObject().put("name", "no type"),
		)
		// 缺 type 归 note（与 memory_search 展示同款缺省），同数按名字典序
		assertEquals(listOf("note" to 3, "fact" to 1, "skill" to 1), memoryTypeCounts(l))
	}

	// ---------- info hub ----------

	@Test
	fun `toggle state mirrors SettingsTools semantics - missing key means all on`() {
		val known = listOf("office", "web", "ics")
		assertEquals(known.toSet(), app.ui.hub.toggleState(null, known), "键不存在=全开")
		assertEquals(known.toSet(), app.ui.hub.toggleState("office,web,ics", known))
		assertEquals(setOf("web"), app.ui.hub.toggleState(" web ,", known), "trim+空段过滤")
		assertEquals(emptySet(), app.ui.hub.toggleState("", known))
	}

	@Test
	fun `mcp rows parse tolerates junk without lying`() {
		val ok = org.json.JSONArray()
			.put(JSONObject().put("name", "fs").put("url", "http://127.0.0.1:9/mcp"))
			.put(JSONObject().put("url", "http://x/y")) // 无名退 url 显示
			.toString()
		val rows = app.ui.hub.mcpServerRows(ok)
		assertEquals(2, rows.size)
		assertEquals("fs" to "http://127.0.0.1:9/mcp", rows[0])
		assertEquals("http://x/y", rows[1].first)
		// 坏/缺文件必须空表而非异常上抛
		assertEquals(0, app.ui.hub.mcpServerRows(null).size)
		assertEquals(0, app.ui.hub.mcpServerRows("{坏 json").size)
	}

	// ---------- files / agents ----------

	@Test
	fun `file rows put dirs first and human size buckets`() {
		val dir = java.nio.file.Files.createTempDirectory("filesrow").toFile()
		java.io.File(dir, "b").mkdirs()
		java.io.File(dir, "a.txt").writeText("hi", Charsets.UTF_8)
		java.io.File(dir, "Thumbs.db").writeText("x", Charsets.UTF_8)
		val rows = app.ui.files.fileRows(dir)
		assertEquals(listOf("b", "a.txt"), rows.map { it.name }, "目录置顶+其余按名；Thumbs.db 噪音剔除")
		assertTrue(rows[0].dir && !rows[1].dir)
		assertEquals("2 B", rows[1].size)
		assertEquals("1 KB", app.ui.files.humanSize(1024))
		assertEquals("1.5 MB", app.ui.files.humanSize(1572864))
		dir.deleteRecursively()
	}

	@Test
	fun `preview verdict is explicit never blank`() {
		// 第十二批：只读预览升级为路由（routeOf）+ 拦截原因（openVerdict）——原 previewable 语义并入。
		val dir = java.nio.file.Files.createTempDirectory("preview").toFile()
		val md = java.io.File(dir, "note.md").apply { writeText("x", Charsets.UTF_8) }
		val png = java.io.File(dir, "pic.png").apply { writeBytes(ByteArray(10)) }
		val zip = java.io.File(dir, "pack.zip").apply { writeBytes(ByteArray(10)) }
		val big = java.io.File(dir, "big.txt")
		big.outputStream().use { it.write(ByteArray(1200 * 1024)) }
		assertEquals(app.ui.files.FileRoute.EDITOR, app.ui.files.routeOf(md))
		assertNull(app.ui.files.openVerdict(md), "文本文件可打开")
		assertEquals(app.ui.files.FileRoute.IMAGE, app.ui.files.routeOf(png), "图片走图片预览")
		assertNull(app.ui.files.openVerdict(png), "图片可打开")
		assertTrue("file_read_document" in (app.ui.files.openVerdict(zip) ?: ""), "二进制给替代路径不装看不见：${app.ui.files.openVerdict(zip)}")
		assertTrue("超过编辑上限" in (app.ui.files.openVerdict(big) ?: ""), "超大文本给明确上限原因")
		assertTrue("（目录）" == app.ui.files.openVerdict(dir))
		dir.deleteRecursively()
	}

	@Test
	fun `all new panes are reachable from the tab table`() {
		// 新页必须真进导航（写了 Pane 不接页签 = 又一种「测试绿用户看不见」）
		// 2026-12-19 对齐手机端形态后：五子页挂在信息 tab（InfoTabPane）里
		val main = java.io.File("src/main/kotlin/app/Main.kt")
			.let { if (it.isFile) it else java.io.File("desktop-app/src/main/kotlin/app/Main.kt") }
			.readText(Charsets.UTF_8)
		val info = java.io.File("src/main/kotlin/app/ui/info/InfoTabPane.kt")
			.let { if (it.isFile) it else java.io.File("desktop-app/src/main/kotlin/app/ui/info/InfoTabPane.kt") }
			.readText(Charsets.UTF_8)
		for (pane in listOf("AutomationsPane", "MemoriesPane", "InfoHubPane", "FilesPane", "AgentsPane")) {
			assertTrue(pane in info, "$pane 没接进信息 tab 抽屉")
		}
		assertTrue("InfoTabPane" in main, "信息 tab 没接进主窗")
		// sync 页刻意不做（无引擎），不许被悄悄塞回来
		assertTrue("SyncPane" !in main && "SyncPane" !in info, "v1 无 Syncthing 引擎，假同步页不许进导航")
	}

	@Test
	fun `assistant row marks builtin`() {
		assertEquals("◆", app.ui.agents.assistantRow(JSONObject().put("name", "◆")))
		assertTrue("内置" in app.ui.agents.assistantRow(JSONObject().put("name", "默认").put("builtin", 1)))
		assertEquals("(无名)", app.ui.agents.assistantRow(JSONObject()))
	}
}
