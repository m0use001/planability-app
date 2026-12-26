package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * P4 调度半边门（会红）：
 * 1. **isDue 判据矩阵**：interval 新任务到点即跑（lastRun=0 语义）、未到间隔不跑、
 *    daily 今天目标已过且没跑过才跑、跑过不再触发、disabled/manual 永不到期；
 * 2. **automation_run**：名字精确→包含匹配→歧义拒→不存在拒；成功回报摘要 + **两份日志都落**
 *    （tasklog.json 行可被 automation_log 看见、md 有尾巴）+ lastRun 推进；
 * 3. **runner 未接入不静默**：run 报 [FAIL] 且失败行写进日志（回溯面是 log 工具存在的意义）；
 * 4. **manual 快捷指令**：create manual=true 可建（无触发但显式）、带触发参数互斥拒、
 *    引擎永不自动到期（dueNow 排除）、run 点得动；
 * 5. **actions/pin 诚实话术**：空表明说没有动作宿主、pin 拒并指路 manual。
 */
class AutomationEngineTest {

	private class Ctx(val store: AutomationTools.AutomationStore, val ex: ToolExecutor, val dir: File)

	private fun setup(runner: (suspend (JSONObject, String) -> String)? = null): Ctx {
		val dir = Files.createTempDirectory("autoeng").toFile()
		val store = AutomationTools.AutomationStore(dir)
		val ex = ToolExecutor(JsonStore(dir), ApprovalPolicy("full")).also { e ->
			AutomationTools(store).registerAll(e)
			AutomationEngine(store, e).registerAll()
			runner?.let { e.setAutomationRunner(it) }
			e.setApprovalHandler { ToolExecutor.Decision.ALLOW_ONCE }
		}
		return Ctx(store, ex, dir)
	}

	private fun localMs(d: LocalDate, h: Int, m: Int): Long =
		d.atTime(h, m).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

	// ---------------- 1. isDue 判据矩阵 ----------------

	@Test
	fun `isDue matrix`() {
		val now = System.currentTimeMillis()
		// interval：lastRun=0 的新任务第一拍就跑（Electron 同款）
		assertTrue(AutomationEngine.isDue(JSONObject().put("intervalMinutes", 60).put("lastRun", 0), now))
		assertFalse(AutomationEngine.isDue(JSONObject().put("intervalMinutes", 60).put("lastRun", now - 30 * 60_000L), now))
		assertTrue(AutomationEngine.isDue(JSONObject().put("intervalMinutes", 60).put("lastRun", now - 61 * 60_000L), now))
		// enabled=false / manual 永不到期
		assertFalse(AutomationEngine.isDue(JSONObject().put("intervalMinutes", 1).put("enabled", false), now))
		assertFalse(AutomationEngine.isDue(JSONObject().put("manual", true).put("lastRun", 0), now))
		// daily：今天 09:00 目标，现在 10:00 → 到期；lastRun 已在今日 09:30 → 不再触发；现在 08:00 → 未到
		val today = LocalDate.now()
		val at10 = localMs(today, 10, 0)
		val target09 = localMs(today, 9, 0)
		assertTrue(AutomationEngine.isDue(JSONObject().put("dailyHour", 9).put("lastRun", 0), at10))
		assertFalse(AutomationEngine.isDue(JSONObject().put("dailyHour", 9).put("lastRun", target09 + 30 * 60_000L), at10))
		assertFalse(AutomationEngine.isDue(JSONObject().put("dailyHour", 9), localMs(today, 8, 0)))
		// 无触发 → false
		assertFalse(AutomationEngine.isDue(JSONObject().put("name", "裸任务"), now))
	}

	// ---------------- 2+3. run 全链路 ----------------

	@Test
	fun `run by name executes and logs both planes`() = runBlocking {
		var calls = 0
		val (store, ex, _) = setup { _, _ -> calls++; "今日要点：完成了三件事" }.let { Triple(it.store, it.ex, it.dir) }
		assertTrue(
			ex.execute("automation_create", JSONObject().put("name", "每日总结").put("prompt", "总结今天").put("intervalMinutes", 1440)).ok,
		)
		val r = ex.execute("automation_run", JSONObject().put("name", "每日总结"))
		assertTrue(r.ok, r.content)
		assertEquals(1, calls)
		assertTrue(r.content.contains("今日要点"), r.content)

		val id = store.list().first().optLong("id")
		val hist = store.taskHistory(id, 10)
		assertEquals(1, hist.size, "成功运行必须写 tasklog 行")
		assertTrue(hist.first().optBoolean("ok"))
		assertTrue(store.recentLog(id).contains("成功"), "md 人读日志必须有尾巴")
		assertTrue(store.list().first().optLong("lastRun") > 0, "跑完必须推进 lastRun")

		// automation_log 只读面看得见这次运行
		val log = ex.execute("automation_log", JSONObject().put("id", id))
		assertTrue(log.ok && log.content.contains("成功"), log.content)

		// 包含匹配 / 歧义 / 不存在
		assertTrue(ex.execute("automation_run", JSONObject().put("name", "总")).ok)
		ex.execute("automation_create", JSONObject().put("name", "每日总结备份").put("prompt", "x").put("intervalMinutes", 1440))
		// 完整名精确匹配仍然只命中一条；只有「片段」命中多条才算歧义
		val exact = ex.execute("automation_run", JSONObject().put("name", "每日总结"))
		assertTrue(exact.ok, "精确匹配优先：${exact.content}")
		val amb = ex.execute("automation_run", JSONObject().put("name", "总结"))
		assertFalse(amb.ok, "片段「总结」命中两条应拒：${amb.content}"); assertTrue(amb.content.contains("匹配到"), amb.content)
		assertFalse(ex.execute("automation_run", JSONObject().put("name", "没有这条")).ok)
	}

	@Test
	fun `run without runner fails loudly and still writes a failure row`() = runBlocking {
		val (store, ex, _) = setup().let { Triple(it.store, it.ex, it.dir) }
		ex.execute("automation_create", JSONObject().put("name", "通道未接").put("prompt", "跑").put("intervalMinutes", 60))
		val r = ex.execute("automation_run", JSONObject().put("name", "通道未接"))
		assertFalse(r.ok, "runner 未接入必须显式失败（fail closed，不静默假成功）")
		assertTrue(r.content.contains("执行通道未接入"), r.content)
		val id = store.list().first().optLong("id")
		assertEquals(1, store.taskHistory(id, 10).size, "失败也必须留痕——这正是 automation_log 工具存在的意义")
		assertFalse(store.taskHistory(id, 10).first().optBoolean("ok"))
	}

	// ---------------- 4. manual 快捷指令 ----------------

	@Test
	fun `manual shortcuts creatable excluded from auto due and runnable`() = runBlocking {
		val (store, ex, _) = setup { _, p -> "跑了：$p" }.let { Triple(it.store, it.ex, it.dir) }
		val ok = ex.execute("automation_create", JSONObject().put("name", "一键整理").put("prompt", "整理收件箱").put("manual", true))
		assertTrue(ok.ok, ok.content)
		// 与触发参数互斥
		assertFalse(
			ex.execute(
				"automation_create",
				JSONObject().put("name", "坏").put("prompt", "x").put("manual", true).put("intervalMinutes", 60),
			).ok,
		)
		// 裸任务（不给触发也不给 manual）仍被拒——pc-b 的 THE refusal 不许被我撑破
		assertFalse(ex.execute("automation_create", JSONObject().put("name", "裸").put("prompt", "x")).ok)

		// 引擎永不自动到期
		val rec = store.list().first()
		assertFalse(AutomationEngine.dueNow(store.list(), System.currentTimeMillis()).any { it.optLong("id") == rec.optLong("id") })

		// run 点得动
		assertTrue(ex.execute("automation_run", JSONObject().put("name", "一键整理")).ok)

		// list 显示「手动」
		assertTrue(ex.execute("automation_list", JSONObject()).content.contains("手动"), ex.execute("automation_list", JSONObject()).content)
	}

	// ---------------- 5. actions / pin 诚实话术 ----------------

	@Test
	fun `actions and pin are honest on desktop`() = runBlocking {
		val (_, ex, _) = setup().let { Triple(it.store, it.ex, it.dir) }
		// 2026-12-15（pc-b #5 批）：动作宿主已接入（UIA 侧车）——旧「根本没有动作表」话术作废，
		// 现在钉的是**新真相**：目录真实且与 UiaTools.DEFS 同源、steps 仍拒、pin 仍诚实
		val act = ex.execute("automation_actions", JSONObject())
		assertTrue(act.ok, act.content)
		assertTrue(act.content.contains("UIA 侧车"), act.content)
		assertTrue(act.content.contains("desktop_click"), "目录必须列真实动作名（与 UiaTools.DEFS 同源）")
		assertTrue(act.content.contains("流水线暂未开放"), "steps 未开放必须继续明说，不许因宿主接入而假全通")
		assertTrue(ex.execute("automation_actions", JSONObject().put("q", "点击")).content.contains("desktop_click"))

		val pin = ex.execute("automation_pin", JSONObject().put("name", "某条"))
		assertFalse(pin.ok, "pin 没有宿主必须 [FAIL]，不许假成功")
		assertTrue(pin.content.contains("manual"), pin.content)
	}
}