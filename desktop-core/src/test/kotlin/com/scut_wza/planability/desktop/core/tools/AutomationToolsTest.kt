package io.github.m0use001.planability.desktop.core.tools

import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * P3 批1 对账门（全部会红）—— automation 5 工具与 Electron `automation-tools.ts` **同输入同输出**：
 * - 关键文案逐条钉（创建/删除/编辑/列表/日志，含「（还没有自动化任务）」空态）；
 * - 校验规则同款：create 必须有触发（无触发=存下却不执行的旧事故，工具层拒绝）、
 *   kind=agent 必须带 workflowId、名称/指令长度上限；
 * - edit 空白=「没提这个字段」（不能拿 "" 清空 prompt）、数字/布尔在场即应用（含 0/false）、
 *   未知 id 不得当成功；
 * - log 不传 id = 合并全部任务按时间倒序（跨端 D1 对齐）。
 * fixture 用临时目录（automations.json / automation-logs/ 与 Electron 同形状）。
 */
class AutomationToolsTest {

	private fun newStore(dir: java.io.File = Files.createTempDirectory("automation").toFile()) =
		AutomationTools.AutomationStore(dir)

	private fun executor(store: AutomationTools.AutomationStore, tier: String = "full") =
		ToolExecutor(io.github.m0use001.planability.desktop.core.store.JsonStore(
			Files.createTempDirectory("automation-audit").toFile()
		), ApprovalPolicy(tier)).also { ex ->
			AutomationTools(store).registerAll(ex)
			// delete 是 DANGER：任何档都要弹卡，不设通道会 fail closed 挡住文案对账
			ex.setApprovalHandler { ToolExecutor.Decision.ALLOW_ONCE }
		}

	@Test
	fun `create validates like electron and persists to automations json`() = runBlocking {
		val store = newStore()
		val ex = executor(store)

		// 空名/空指令
		assertTrue(ex.execute("automation_create", JSONObject().put("name", " ").put("prompt", "x")).content
			.contains("[FAIL] 名称与指令都不能为空"))
		// 无触发 = THE refusal
		val noTrig = ex.execute("automation_create", JSONObject().put("name", "日报").put("prompt", "写日报"))
		assertTrue(noTrig.content.contains("[FAIL] 需要配置触发"), noTrig.content)
		assertTrue(noTrig.content.contains("永远不会执行"), "必须把后果说清楚")
		assertTrue(store.list().isEmpty(), "被拒的不能落库")
		// kind=agent 无 workflowId
		val noWf = ex.execute("automation_create", JSONObject()
			.put("name", "x").put("prompt", "p").put("kind", "agent").put("intervalMinutes", 60))
		assertTrue(noWf.content.contains("[FAIL] kind=agent 时必须给 workflowId"), noWf.content)
		// dailyHour 越界：Electron 顺序=先判触发后判范围，配 intervalMinutes 才走到范围校验
		val badH = ex.execute("automation_create", JSONObject()
			.put("name", "x").put("prompt", "p").put("intervalMinutes", 60).put("dailyHour", 25))
		assertTrue(badH.content.contains("[FAIL] dailyHour 必须在 0-23 之间"), badH.content)

		// 正常创建：interval 文案 + id=毫秒 + enabled 缺省 true
		val ok = ex.execute("automation_create", JSONObject()
			.put("name", "小时报").put("prompt", "写总结").put("intervalMinutes", 60))
		assertTrue(ok.content.contains("已创建自动化「小时报」") && ok.content.contains("每 1 小时"), ok.content)
		val rec = store.list().single()
		assertEquals(true, rec.optBoolean("enabled"), "enabled 缺省 true")
		assertTrue(rec.optLong("id") > 0 && rec.optLong("lastRun") == 0L)
		// daily 触发文案
		val ok2 = ex.execute("automation_create", JSONObject()
			.put("name", "早报").put("prompt", "p").put("dailyHour", 8).put("dailyMinute", 30))
		assertTrue(ok2.content.contains("每天 08:30"), ok2.content)
	}

	@Test
	fun `list empty state and row format match electron`() = runBlocking {
		val store = newStore()
		val ex = executor(store)
		assertEquals("（还没有自动化任务）", ex.execute("automation_list", JSONObject()).content)

		store.create(JSONObject().put("name", "早报").put("prompt", "p").put("dailyHour", 8).put("enabled", false))
		store.create(JSONObject().put("name", "跑流").put("prompt", "p").put("intervalMinutes", 90)
			.put("kind", "agent").put("workflowId", "wf1").put("taskText", "总结"))
		val out = ex.execute("automation_list", JSONObject()).content
		assertTrue(out.contains("  [停用]  每天 08:00  单次提问"), out)
		assertTrue(out.contains("workflow=wf1（有自定义目标）"), out)
		assertTrue(out.contains("每 1.5 小时"), "90 分钟要显示 1.5 小时（JS 数字口径）：$out")
	}

	@Test
	fun `edit blank is ignored numbers apply on presence`() = runBlocking {
		val store = newStore()
		val ex = executor(store)
		val rec = store.create(JSONObject().put("name", "日报").put("prompt", "原始指令").put("intervalMinutes", 60))

		// 空串 = 没提这个字段（不许清空）
		val r1 = ex.execute("automation_edit", JSONObject().put("id", rec.optLong("id")).put("prompt", ""))
		assertTrue(r1.ok, r1.content)
		assertTrue(r1.content.contains("这次没有清空指令"), "Electron 同款提醒")
		assertEquals("原始指令", store.list().single().optString("prompt"))
		// 无字段可改
		assertTrue(ex.execute("automation_edit", JSONObject().put("id", rec.optLong("id"))).content
			.contains("[FAIL] 没有给出任何要改的字段"))
		// 未知 id 不得当成功
		assertTrue(ex.execute("automation_edit", JSONObject().put("id", 999).put("name", "x")).content
			.contains("[FAIL] 没有编号为 999"))
		// event/assistantKey 显式拒绝（桌面引擎不认）
		assertTrue(ex.execute("automation_edit", JSONObject().put("id", rec.optLong("id")).put("event", "boot")).content
			.contains("[FAIL] 桌面自动化暂不支持"))
		// enabled=false 与 intervalMinutes=0 在场即应用
		val r2 = ex.execute("automation_edit", JSONObject().put("id", rec.optLong("id"))
			.put("enabled", false).put("intervalMinutes", 0).put("dailyHour", 9))
		assertTrue(r2.content.contains("停用") && r2.content.contains("每天 09:00"), r2.content)
		val after = store.list().single()
		assertEquals(false, after.optBoolean("enabled"))
		assertEquals(9, after.optInt("dailyHour"))
	}

	@Test
	fun `delete validates and removes`() = runBlocking {
		val store = newStore()
		val ex = executor(store)
		assertTrue(ex.execute("automation_delete", JSONObject().put("id", 42)).content
			.contains("[FAIL] 没有编号为 42 的自动化任务"))
		val rec = store.create(JSONObject().put("name", "删我").put("prompt", "p").put("intervalMinutes", 10))
		val out = ex.execute("automation_delete", JSONObject().put("id", rec.optLong("id"))).content
		assertTrue(out.contains("已删除自动化「删我」") && out.contains("它不再执行"), out)
		assertTrue(store.list().isEmpty())
	}

	@Test
	fun `log merges all tasks newest first and validates id`() = runBlocking {
		val dir = Files.createTempDirectory("automation-log").toFile()
		val store = newStore(dir)
		val ex = executor(store)
		val a = store.create(JSONObject().put("name", "甲").put("prompt", "p").put("intervalMinutes", 60))
		val b = store.create(JSONObject().put("name", "乙").put("prompt", "p").put("dailyHour", 7))

		// 结构化 tasklog（Electron <id>.tasklog.json 同形状）
		val logDir = java.io.File(dir, "automation-logs").apply { mkdirs() }
		java.io.File(logDir, "${a.optLong("id")}.tasklog.json").writeText(
			JSONArray().put(JSONObject().put("at", 1000L).put("ok", false).put("error", "超时")
				.put("runId", "r1")).toString(), Charsets.UTF_8)
		java.io.File(logDir, "${b.optLong("id")}.tasklog.json").writeText(
			JSONArray().put(JSONObject().put("at", 2000L).put("ok", true)).toString(), Charsets.UTF_8)

		// 指定 id：结构化 + md 尾巴两份都给
		val single = ex.execute("automation_log", JSONObject().put("id", a.optLong("id"))).content
		assertTrue(single.contains("运行记录") && single.contains("失败") && single.contains("超时") && single.contains("run=r1"), single)
		// 无效 id
		assertTrue(ex.execute("automation_log", JSONObject().put("id", 999)).content
			.contains("[FAIL] 没有编号为 999"))
		// 不传 id：合并全部任务，时间倒序（2000 的乙在前）
		val merged = ex.execute("automation_log", JSONObject()).content
		assertTrue(merged.contains("最近执行记录（2 条，全部任务，按时间倒序）"), merged)
		assertTrue(merged.indexOf("乙") < merged.indexOf("甲"), "按时间倒序乙在前：$merged")
		assertTrue(merged.contains("成功") && merged.contains("失败"), merged)
		// 全空态
		val empty = executor(newStore())
		assertEquals("（所有任务都还没有结构化运行记录）", empty.execute("automation_log", JSONObject()).content)
	}

	@Test
	fun `nextId avoids collisions deterministically`() {
		// 纯函数门（必红，不靠计时）：撞号 +1 直到唯一；空集不撞；连续占用全跳过
		assertEquals(100L, AutomationTools.AutomationStore.nextId(emptyList(), 100L))
		assertEquals(101L, AutomationTools.AutomationStore.nextId(listOf(100L), 100L))
		assertEquals(103L, AutomationTools.AutomationStore.nextId(listOf(100L, 101L, 102L), 100L))
		// 只避让 100（同毫秒但没撞）——比 now 大的既有号不影响
		assertEquals(100L, AutomationTools.AutomationStore.nextId(listOf(105L), 100L))
	}

	@Test
	fun `create ids never collide even within the same millisecond`() {
		// 真竞态根修（pc-b 12-14）：裸 currentTimeMillis 同毫秒连建 → 编号撞车，
		// 两个任务的 <id>.tasklog.json 互覆盖、edit/delete 按 id 会打错目标（全量跑撞过）。
		val dir = Files.createTempDirectory("automation-id").toFile()
		val store = newStore(dir)
		val ids = (1..40).map {
			store.create(JSONObject().put("name", "任务$it").put("prompt", "p").put("intervalMinutes", 60))
				.optLong("id")
		}
		assertEquals(ids.size, ids.distinct().size, "连建 40 条不许撞号：$ids")
		dir.deleteRecursively()
	}
}
