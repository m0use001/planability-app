package app

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 主窗成品化门（2026-12-19 用户两次点名「这不像能用的软件」「跟手机端平板形态完全不同」）：
 * ① P0 验收骨架卡片（壳层/数据层/工具对账/「M1 全链 · CMP…」）不许回主界面；
 * ② 一级导航 = 手机端平板同构的 M3 NavigationRail 6 tab（同图标 首页/计划/专注/笔记/信息/我的）；
 * ③ 信息 tab 以对话为底、抽屉进五个子页（手机构型：信息抽屉子页集合同构）。
 */
class MainShellGuardTest {

	private fun src(rel: String): String =
		File("src/main/kotlin/app/$rel").let { if (it.isFile) it else File("desktop-app/src/main/kotlin/app/$rel") }
			.readText(Charsets.UTF_8)

	private val src = src("Main.kt")

	/** 只审页面表+主窗函数体（RAIL_TABS 在函数上方；自检/e2e 的验收文案是合法的，不属主界面）。 */
	private val mainPage: String = src.substringAfter("private val RAIL_TABS")
		.substringBefore("/** 自检")
		.lines().filterNot { it.trim().startsWith("//") }.joinToString("\n")

	@Test
	fun `acceptance skeleton cards never return to the main window`() {
		for (banned in listOf("M1 全链", "数据层（:desktop-core", "工具对账", "显示胶囊（拖我）", "11 集合共", "CMP 1.13.0")) {
			assertTrue(banned !in mainPage, "验收骨架文案回到了主窗：$banned")
		}
	}

	@Test
	fun `left navigation is a phone-like NavigationRail with the six tabs`() {
		assertTrue("NavigationRail(" in mainPage, "左导航必须是 M3 NavigationRail（对齐手机端平板形态）")
		for (tab in listOf(
			"\"home\", \"首页\"", "\"plan\", \"计划\"", "\"focus\", \"专注\"",
			"\"notes\", \"笔记\"", "\"info\", \"信息\"", "\"profile\", \"我的\"",
		)) assertTrue(tab in mainPage, "rail 缺 tab：$tab")
		for (icon in listOf("Rounded.Home", "Rounded.CalendarMonth", "Rounded.Timer", "Rounded.MenuBook", "Rounded.Info", "Rounded.Person")) {
			assertTrue(icon in mainPage, "rail 图标与手机端 tabSpecs 不同源：$icon")
		}
	}

	@Test
	fun `info tab hosts chat as base plus five drawer subpages`() {
		val info = src("ui/info/InfoTabPane.kt")
		assertTrue("ChatPane(" in info, "信息 tab 必须以对话为底（手机端信息 tab 同构）")
		for (pane in listOf("AutomationsPane", "MemoriesPane", "FilesPane", "AgentsPane", "InfoHubPane")) {
			assertTrue(pane in info, "信息抽屉缺子页：$pane")
		}
		val chat = src("ui/ChatPane.kt")
		assertTrue("onOpenSub" in chat, "会话板必须有抽屉入口（无入口=子页藏起来了）")
	}
}
