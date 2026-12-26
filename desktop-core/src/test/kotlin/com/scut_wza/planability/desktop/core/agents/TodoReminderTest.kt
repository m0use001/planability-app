package io.github.m0use001.planability.desktop.core.agents

import io.github.m0use001.planability.desktop.core.model.DualSlotProvider
import io.github.m0use001.planability.desktop.core.model.ProviderClient
import io.github.m0use001.planability.desktop.core.model.SlotConfig
import io.github.m0use001.planability.desktop.core.model.StreamEvent
import io.github.m0use001.planability.desktop.core.store.JsonStore
import io.github.m0use001.planability.desktop.core.tools.ApprovalPolicy
import io.github.m0use001.planability.desktop.core.tools.CoreTools
import io.github.m0use001.planability.desktop.core.tools.ToolExecutor
import java.nio.file.Files
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * 待办提醒段门（C2，PartKey.TODO 死段的根治判据）。
 *
 * ①纯函数：过滤（未来/done/非法日期全不进）、排序（先还最早的账）、cap+剩余如实报、无账 null；
 * ②接线：provider 有账 → 请求 system 真的带上文本，且 Context 事件 manifest 的 TODO 行
 *   tokens>0 且 enabled——**面板显示与实际注入同源**（这条会红：拆 put(TODO) 或拆注入都断）。
 */
class TodoReminderTest {

	private val today = LocalDate.of(2026, 12, 18)

	private fun todo(date: String, title: String, status: String = "open") =
		JSONObject().put("date", date).put("title", title).put("status", status)

	@Test
	fun `filters keep only due or overdue open items`() {
		val list = listOf(
			todo("2026-12-20", "明天的"),                     // 未来 → 不进
			todo("2026-12-18", "今天的", status = "done"),    // 完成 → 不进
			todo("2026-12-16", "交周报"),                     // 逾期 → 进
			todo("2026-12-18", "取快递"),                     // 今天 → 进
			todo("", "无日期"),                               // 非法 → 不进
			todo(" garbage ", "脏数据"),
			todo("2026-13-40", "越界日期"),                    // 校验拒
		)
		val rows = TodoReminder.rows(list, today)
		assertEquals(listOf("交周报", "取快递"), rows.map { it.title }, "按日期升序先还早账")
		val t = TodoReminder.text(list, today)!!
		assertTrue("逾期 12月16日] 交周报" in t && "今天] 取快递" in t, t)
		assertTrue("逾期 1 件" in t)
		assertNull(TodoReminder.text(listOf(todo("2026-12-20", "都还没到")), today), "无账=null 整段不出现")
	}

	@Test
	fun `cap reports the remainder honestly`() {
		val many = (1..12).map { todo("2026-12-0${it}", "账$it") }
		val t = TodoReminder.text(many, today, cap = 8)!!
		assertTrue("…另有 4 件未列" in t, t)
		assertTrue("账9" !in t && "账8" in t, "按日期升序恰好列 8 条")
	}

	@Test
	fun `date parser tolerates shapes and rejects junk`() {
		assertEquals(LocalDate.of(2026, 3, 5), TodoReminder.parseDate("2026-3-5"))
		assertEquals(LocalDate.of(2026, 12, 1), TodoReminder.parseDate("2026-12-01"))
		assertEquals(LocalDate.of(2026, 12, 1), TodoReminder.parseDate("2026.12.1"))
		assertNull(TodoReminder.parseDate("12-01"))
		assertNull(TodoReminder.parseDate("2026-1-32"))
		assertNull(TodoReminder.parseDate("null"))
	}

	// ---------- 接线行为（会红的部分） ----------

	@Test
	fun `todo provider injects into system and manifest row shares the source`() = runBlocking {
		val store = JsonStore(Files.createTempDirectory("todo-seg").toFile())
		val ex = ToolExecutor(store, ApprovalPolicy("full"))
		CoreTools(store).registerAll(ex)
		val bodies = mutableListOf<JSONObject>()
		val provider = object : DualSlotProvider(ProviderClient(), SlotConfig("https://x/v1", "m", key = "k")) {
			override fun streamMain(body: JSONObject): Flow<StreamEvent> {
				bodies += body
				return flow { emit(StreamEvent.Text("收到")); emit(StreamEvent.Finished(null)) }
			}
		}
		val loop = ToolLoop(provider, ex, todoProvider = { "【待办提醒】测试段：逾期 1 件" })
		val events = mutableListOf<ToolLoop.TurnEvent>()
		loop.run(
			io.github.m0use001.planability.desktop.core.db.AgentEntity(
				id = "agx", name = "测试", color = "#000", systemPrompt = "", tools = "[]",
				memoryScope = "[]", permMode = "auto", maxTurns = 5, builtin = 0, createdAt = 0, updatedAt = 0,
			),
			"s_todo", "说一句",
		).collect { events += it }
		val sys = bodies.first().getJSONArray("messages").getJSONObject(0).getString("content")
		assertTrue("【待办提醒】测试段" in sys, "provider 给了就必须进请求（拆注入这条红）")
		val ctx = events.filterIsInstance<ToolLoop.TurnEvent.Context>().first()
		val row = ctx.manifest.rows.first { it.key == io.github.m0use001.planability.desktop.core.context.ContextBudget.PartKey.TODO }
		assertTrue(row.tokens > 0 && row.enabled, "预算面板 TODO 行必须与实际注入同源（拆 put(TODO) 这条红）")
	}

	@Test
	fun `no provider means no phantom todo text`() = runBlocking {
		val store = JsonStore(Files.createTempDirectory("todo-off").toFile())
		val ex = ToolExecutor(store, ApprovalPolicy("full"))
		CoreTools(store).registerAll(ex)
		val bodies = mutableListOf<JSONObject>()
		val provider = object : DualSlotProvider(ProviderClient(), SlotConfig("https://x/v1", "m", key = "k")) {
			override fun streamMain(body: JSONObject): Flow<StreamEvent> {
				bodies += body
				return flowOf(StreamEvent.Text("ok"), StreamEvent.Finished(null))
			}
		}
		ToolLoop(provider, ex).run(
			io.github.m0use001.planability.desktop.core.db.AgentEntity(
				id = "agy", name = "测试", color = "#000", systemPrompt = "", tools = "[]",
				memoryScope = "[]", permMode = "auto", maxTurns = 5, builtin = 0, createdAt = 0, updatedAt = 0,
			),
			"s_todo_off", "说一句",
		).collect { }
		val sys = bodies.first().getJSONArray("messages").getJSONObject(0).getString("content")
		assertTrue("【待办提醒】" !in sys, "没接 provider 不许出现幻影段")
	}
}
