package io.github.m0use001.planability.desktop.core.tools

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * **工具清单对账门（会红）**：执行体覆盖率必须可度量，且「契约有、实现缺」的清单必须能报出来。
 *
 * 这不是「必须 100%」的门（P0/P1 阶段本就分批补齐），而是**防止无声漏做**的门：
 * - 契约名字集合必须来自 shared（108 个），不许本地维护第二份清单；
 * - 已注册的执行体必须**逐个**是契约里的名字（拼错/废弃名字立刻红）；
 * - 覆盖率与缺口清单要能打印出来，供日志与下一批排序使用。
 */
class ToolCoverageTest {

	@Test
	fun `registered impls are all in the shared contract`() {
		val ex = ToolExecutor(io.github.m0use001.planability.desktop.core.store.JsonStore(
			java.nio.file.Files.createTempDirectory("cov").toFile()
		))
		val dir = java.nio.file.Files.createTempDirectory("cov2").toFile()
		val store = io.github.m0use001.planability.desktop.core.store.JsonStore(dir)
		CoreTools(store).registerAll(ex)
		LifeTools(store, dir).registerAll(ex)
		ExtendTools(store, dir, io.github.m0use001.planability.desktop.core.mcp.McpHub(dir)).registerAll(ex)
		MemoryAndSystemTools(store, dir).registerAll(ex)
		PhoneAlignedPlanTools(store).registerAll(ex)
		WebTools(null).registerAll(ex)
		LibraryTools(store, null).registerAll(ex)
		FsTools(null).registerAll(ex)
		PlanWorkspaceTools(store).registerAll(ex)
		SettingsTools(store, ex).registerAll(ex)
		DocumentTools(java.io.File(dir, "exports")).registerAll(ex)
		DocumentReadTools(java.io.File(dir, "exports")).registerAll(ex)
		MiscTools(store, java.io.File(dir, "exports")).registerAll(ex)
		LibraryFsTools(java.io.File(dir, "library")).registerAll(ex)
		Batch14Tools(store, java.io.File(dir, "exports"), modelRegistry = { listOf("model-a") }).registerAll(ex)
		// pc-b P3 批1（[change] 补对账：ShellWiring 运行时已注册 automation 五件，对账门要跟上）
		AutomationTools(AutomationTools.AutomationStore(dir)).registerAll(ex)
		// pc-a P4 调度半边：run/actions/pin 三件（建在同一份 automations.json 上）
		AutomationEngine(AutomationTools.AutomationStore(dir), ex).registerAll()
		// pc-b 2026-12-15：browser×6 无头 CDP 宿主执行体（懒起进程，对账门只测注册名）
		io.github.m0use001.planability.desktop.core.tools.BrowserTools(
			io.github.m0use001.planability.desktop.core.browser.BrowserEngine(java.io.File(dir, "browser"))
		).registerAll(ex)
		// pc-b 2026-12-15：desktop 动作族八件（UIA 侧车懒起；registerExtra 通道进契约）
		io.github.m0use001.planability.desktop.core.tools.UiaTools(
			io.github.m0use001.planability.desktop.core.uia.UiaSidecar(java.io.File(dir, "uia"))
		).registerAll(ex)

		val contract = ex.contractNames()
		val registered = ex.registeredNames()
        // shared 契约本项目前 106 个（ToolDefs.BUILTIN）；数字写死是为了让「契约被误删」也红
		assertTrue(contract.size >= 106, "shared 契约不应少于 106 个工具（实际 ${contract.size}）")
		assertTrue(registered.isNotEmpty())

		val unknown = registered - contract
		assertTrue(unknown.isEmpty(), "已注册但不在契约里的工具（名字拼错或已废弃）：$unknown")

		val missing = ex.missingImpls()
		val pct = registered.size * 100 / contract.size
		println("TOOL_COVERAGE ${registered.size}/${contract.size} (${pct}%)")
		println("TOOL_MISSING ${missing.size}: ${missing.joinToString(", ")}")
		// 本批至少覆盖这两个域的关键工具（防止「注册了整个类却一个都没接上」的假绿）
		listOf(
			"now", "schedule_query", "schedule_create", "todo_query", "todo_create",
			"memory_search", "memory_add", "data_history",
			"focus_query", "focus_add", "checkin_query", "checkin_add",
			"weekly_query", "trash_query", "trash_restore",
			"notebook_list", "notebook_create", "note_edit", "note_delete",
			"file_export", "model_switch", "kb_ask", "ask_expert", "deep_plan",
			"digest_query", "file_edit_document", "file_edit_sheet", "file_edit_deck",
		).forEach { assertTrue(it in registered, "关键工具 $it 缺执行体") }
		listOf("automation_list", "automation_create", "automation_edit", "automation_delete", "automation_log",
			"file_read_image")
			.forEach { assertTrue(it in registered, "P3 批1 关键工具 $it 缺执行体") }
		listOf("automation_run", "automation_actions", "automation_pin")
			.forEach { assertTrue(it in registered, "P4 调度半边关键工具 $it 缺执行体") }
		assertTrue(registered.size >= 91, "P4 后执行体至少 91 个（实际 ${registered.size}）")
	}
}
