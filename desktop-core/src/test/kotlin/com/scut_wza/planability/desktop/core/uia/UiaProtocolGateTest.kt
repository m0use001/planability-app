package io.github.m0use001.planability.desktop.core.uia

import io.github.m0use001.planability.desktop.core.tools.ToolCatalog
import io.github.m0use001.planability.desktop.core.tools.UiaTools
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * UIA 侧车纯函数/结构门（#5 拍板批，会红）：
 * 协议构形与解析、脚本锚点（侧车行为契约面）、渲染面截断如实、契约注册通道。
 */
class UiaProtocolGateTest {

	@Test
	fun `request is one line and args escape safely`() {
		val f = UiaSidecar.frameRequest(3, "type", org.json.JSONObject().put("text", "行1\n行2 \"引\""))
		assertTrue("\n" !in f, "JSON-lines：值内换行必须被转义，不能裂成两行")
		val back = org.json.JSONObject(f)
		assertEquals(3, back.getInt("id"))
		assertEquals("行1\n行2 \"引\"", back.getJSONObject("args").getString("text"))
		assertNull(org.json.JSONObject(UiaSidecar.frameRequest(4, "ping", null)).opt("args"))
	}

	@Test
	fun `response parse tolerates junk`() {
		val t = UiaSidecar.parseResponse("""{"id":9,"ok":true,"data":"pong"}""")
		assertNotNull(t); assertEquals(9L, t.first); assertEquals("pong", t.second.getString("data")); assertNull(t.third)
		val e = UiaSidecar.parseResponse("""{"id":10,"ok":false,"err":"NO_INDEX:3"}""")
		assertNotNull(e); assertEquals("NO_INDEX:3", e!!.third)
		assertNull(UiaSidecar.parseResponse("Add-Type : 无法加载 …（PS 把警告吐到 stdout 的脏行）"))
	}

	@Test
	fun `script resource carries every command anchor`() {
		val s = UiaSidecar.scriptText()
		for (cmd in listOf("ping", "list", "snapshot", "click", "setvalue", "type", "key", "shot", "launch", "close", "closeidx", "closehwnd", "kill", "exit")) {
			assertTrue("'$cmd'" in s, "侧车脚本丢了命令分支 $cmd —— 工具层会全线 NO 应答")
		}
		assertTrue("UIAutomationClient" in s)
		assertTrue("dwFlags = 4" in s, "unicode 输入路径（KEYEVENTF_UNICODE）")
		assertTrue("PrintWindow(\$hwnd, \$dc, 2)" in s, "PW_RENDERFULLCONTENT 形状")
		assertTrue("NOT_LAUNCHED_BY_ME" in s, "kill 只准杀自己启动的（防模型强杀用户应用）")
		assertTrue("ConvertTo-Json" in s && "ReadLine" in s)
	}

	@Test
	fun `snapshot render is honest about truncation and addresses`() {
		val nodes = org.json.JSONArray()
			.put(org.json.JSONObject().put("i", 0).put("name", "记事本").put("type", "Window")
				.put("pat", org.json.JSONObject().put("window", true)).put("rect", org.json.JSONArray()))
			.put(org.json.JSONObject().put("i", 1).put("name", "第一行\n第二行").put("type", "Edit")
				.put("pat", org.json.JSONObject().put("value", true)).put("rect", org.json.JSONArray()))
		val out = UiaSidecar.renderSnapshot(org.json.JSONObject().put("nodes", nodes).put("truncated", true).put("window", "无标题"))
		assertTrue("i=1" in out && "pat=value" in out)
		val line1 = out.lines().first { "i=1" in it }
		assertTrue("第一行 第二行" in line1, "名字换行必须压成空格：行结构=$line1")
		assertTrue("截断" in out, "truncated 必须如实报")
		assertTrue("NO_WINDOW" in UiaSidecar.renderSnapshot(org.json.JSONObject().put("error", "NO_WINDOW")))
	}

	@Test
	fun `failure and honesty wording stays pinned in tool source`() {
		// 源码钉（先例 KbPanelStateTest：测试工作目录=模块目录，相对路径直读）：
		// 三处诚实话术被删=谎报入口，必红
		val src = java.nio.file.Files.readString(
			java.nio.file.Path.of("src/main/kotlin/io/github/m0use001/planability/desktop/core/tools/UiaTools.kt"),
		)
		assertTrue("回读核对" in src, "「发送≠生效」话术不许删（把回灌成功当写入成功=谎报）")
		assertTrue("别死认这个 pid" in src, "Store 转发面（stub pid≠窗口宿主）的如实提示不许删")
		assertTrue("NOT_LAUNCHED_BY_ME" in UiaSidecar.scriptText(), "kill 只能杀侧车自己启动的——防模型强杀用户应用")
		assertTrue(UiaTools.ACTION_CATALOG.split("；").size == UiaTools.DEFS.size, "automation_actions 目录与 DEFS 同源（两处清单必漂）")
	}

	@Test
	fun `contract injection is idempotent and visible`() {
		UiaTools.ensureContract()
		UiaTools.ensureContract() // 第二次必须是 no-op（重复注册会把 defs 拼两份）
		val names = ToolCatalog.allNames()
		for (n in listOf("desktop_windows", "desktop_snapshot", "desktop_click", "desktop_type",
			"desktop_key", "desktop_screenshot", "desktop_launch", "desktop_close")) {
			assertTrue(n in names, "$n 必须进契约（registerExtra 通道）")
		}
		val desktopCount = UiaTools.DEFS.size
		assertTrue(names.count { it.startsWith("desktop_") } == desktopCount, "desktop_* 恰好各一份（重复注入=红的理由）")
		assertTrue("desktop" in ToolCatalog.domains().keys, "域清单要有 desktop")
	}
}
