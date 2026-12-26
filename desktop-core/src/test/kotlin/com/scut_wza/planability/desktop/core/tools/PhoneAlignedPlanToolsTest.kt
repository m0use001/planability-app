package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONObject
import java.nio.file.Files
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * 第五批门（会红）——判据是**手机端** `ai/ptl/PlanTools.kt` 的行为，不是 Electron：
 * 1. `timeline_query`：`days` 一次展开一段（上限 31 天）；每天一块、首行日期头 + 「共 N 项：」；
 *    每行 `起-止 类型 标题 [@地点]`；重复日程按当天实例展开；带时刻的**未完成**待办才进时间轴；
 * 2. `schedule_delete_today`：**是「跳过这一天」不是删除**——原日程保留，写 exceptions；
 * 3. 日期解析接受 yyyy-MM-dd / 今天 / 明天 / M-d。
 */
class PhoneAlignedPlanToolsTest {

	private fun setup(): Pair<JsonStore, ToolExecutor> {
		val dir = Files.createTempDirectory("phoneplan").toFile()
		val store = JsonStore(dir)
		val ex = ToolExecutor(store, ApprovalPolicy("full")).also { e ->
			PhoneAlignedPlanTools(store).registerAll(e)
			e.setApprovalHandler { ToolExecutor.Decision.ALLOW_ONCE }
		}
		return store to ex
	}

	@Test
	fun `timeline query lists day blocks with header`(): Unit = runBlocking {
		val (store, ex) = setup()
		val today = LocalDate.now().toString()
		store.upsert(
			"schedules",
			JSONObject().put("title", "高数课").put("date", today)
				.put("startIso", "${today}T09:00:00+08:00").put("endIso", "${today}T10:30:00+08:00")
				.put("place", "教三"),
		)
		store.upsert(
			"todos",
			JSONObject().put("title", "交作业").put("date", today).put("time", "20:00").put("status", "open"),
		)
		// 已完成的带时刻待办**不进**时间轴（手机口径：filter { !it.done && it.due > 0 }）
		store.upsert(
			"todos",
			JSONObject().put("title", "已交的").put("date", today).put("time", "21:00").put("status", "done"),
		)

		val out = ex.execute("timeline_query", JSONObject()).content
		assertTrue(out.contains("共 2 项"), "应只有日程 + 未完成带时刻待办：$out")
		assertTrue(out.contains("09:00-10:30 日程 高数课 @教三"), out)
		assertTrue(out.contains("20:00-20:30 待办 交作业"), "待办无地点时不带 @：$out")
		assertFalse(out.contains("已交的"), "已完成的待办不进时间轴：$out")
		assertTrue(out.lines().first().contains("共 2 项："), "首行是日期头：$out")
	}

	@Test
	fun `timeline query expands repeat into that day instance`(): Unit = runBlocking {
		val (store, ex) = setup()
		val today = LocalDate.now().toString()
		// 每周三的重复日程，锚点=今天（今天不一定是周三，所以用 daily 更稳）
		store.upsert(
			"schedules",
			JSONObject().put("title", "每日英语").put("date", today).put("repeat", "daily")
				.put("startIso", "${today}T08:00:00+08:00").put("endIso", "${today}T08:30:00+08:00"),
		)
		val out = ex.execute("timeline_query", JSONObject()).content
		assertTrue(out.contains("每日英语"), "重复日程当天要出现：$out")
	}

	@Test
	fun `timeline query supports days range and caps at 31`(): Unit = runBlocking {
		val (store, ex) = setup()
		val start = LocalDate.now().toString()
		store.upsert(
			"schedules",
			JSONObject().put("title", "远期会").put("date", LocalDate.now().plusDays(5).toString())
				.put("startIso", LocalDate.now().plusDays(5).toString() + "T09:00:00+08:00"),
		)
		val one = ex.execute("timeline_query", JSONObject()).content
		assertFalse(one.contains("远期会"), "只查一天时不该出现 5 天后的事件：$one")

		val many = ex.execute("timeline_query", JSONObject().put("days", 7)).content
		assertTrue(many.contains("远期会"), "days=7 应展开到那天：$many")

		// 上限 31 天（防刷屏）
		val cap = ex.execute("timeline_query", JSONObject().put("days", 365)).content
		// 365 被截到 31 → 第 5 天仍在窗口内
		assertTrue(cap.contains("远期会"))
	}

	@Test
	fun `timeline query accepts relative day words`(): Unit = runBlocking {
		val (_, ex) = setup()
		val t = ex.execute("timeline_query", JSONObject().put("day", "今天"))
		assertTrue(t.ok, t.content)
		val tm = ex.execute("timeline_query", JSONObject().put("day", "明天"))
		assertTrue(tm.ok, tm.content)
		// 看不懂的日期 → 明确失败
		assertFalse(ex.execute("timeline_query", JSONObject().put("day", "随便哪天")).ok)
	}

	@Test
	fun `schedule delete today means skip that day not delete`(): Unit = runBlocking {
		val (store, ex) = setup()
		val today = LocalDate.now().toString()
		val s = store.upsert(
			"schedules",
			JSONObject().put("title", "每周例会").put("date", today).put("repeat", "weekly:1"),
		)
		val id = s.getString("id")
		val r = ex.execute("schedule_delete_today", JSONObject().put("id", id).put("date", today))
		assertTrue(r.ok, r.content)
		assertTrue(r.content.contains("例外"), r.content)
		assertTrue(r.content.contains("原日程保留"), r.content)

		// 关键：日程还在（没被删），只是多了一条 exceptions
		val after = store.live("schedules").first { it.getString("id") == id }
		assertEquals("每周例会", after.getString("title"))
		assertTrue(after.has("exceptions"), "例外日必须记在 exceptions 上")
		assertTrue(after.getJSONArray("exceptions").toString().contains(today))

		// 不存在的 id → FAIL
		assertFalse(ex.execute("schedule_delete_today", JSONObject().put("id", "nope")).ok)
	}

	@Test
	fun `empty timeline says so plainly`(): Unit = runBlocking {
		val (_, ex) = setup()
		val out = ex.execute("timeline_query", JSONObject()).content
		assertTrue(out.contains("没有已排的日程或带时刻的待办"), out)
	}
}
