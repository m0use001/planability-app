package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * 第九批门（会红）。判据 = 手机端 `PlanWorkspaceTools.kt`：
 * 1. **plan_create/query/archive** 基本链路（归档=解绑不删除）；
 * 2. **plan_patch 批内全或无**：任一 op 校验失败 → 整批不写；
 * 3. **base_revision 冲突检测**：基于旧 rev 改必须拒绝；
 * 4. **client_key 幂等**：同批次重发不执行两次（模型重试/网络重发）；
 * 5. **attach/detach** 条目归属真变。
 */
class PlanWorkspaceToolsTest {

	private fun setup(): Pair<JsonStore, ToolExecutor> {
		val dir = Files.createTempDirectory("planws").toFile()
		val store = JsonStore(dir)
		val ex = ToolExecutor(store, ApprovalPolicy("full")).also { e ->
			PlanWorkspaceTools(store).registerAll(e)
			e.setApprovalHandler { ToolExecutor.Decision.ALLOW_ONCE }
		}
		return store to ex
	}

	@Test
	fun `create query archive round trip`(): Unit = runBlocking {
		val (store, ex) = setup()
		val created = ex.execute(
			"plan_create",
			JSONObject().put("title", "四级备考").put("goal", "12 月过线"),
		)
		assertTrue(created.ok, created.content)
		val plan = store.live("plans").first()
		val planId = plan.getString("id")
		assertEquals(1, plan.getInt("revision"))
		assertEquals("active", plan.getString("status"))

		val q = ex.execute("plan_query", JSONObject().put("plan_id", planId)).content
		assertTrue(q.contains("四级备考") && q.contains("12 月过线") && q.contains("rev=1"), q)

		// 加两条条目，归档后必须解绑但不删除
		val t = store.upsert("todos", JSONObject().put("title", "背单词").put("date", "2026-12-10").put("planId", planId))
		store.upsert("schedules", JSONObject().put("title", "模考").put("date", "2026-12-11").put("planId", planId))
		val arch = ex.execute("plan_archive", JSONObject().put("plan_id", planId))
		assertTrue(arch.ok, arch.content)
		assertTrue(arch.content.contains("2 条"), arch.content)

		assertEquals("archived", store.live("plans").first().getString("status"))
		val todo = store.live("todos").first { it.getString("id") == t.getString("id") }
		assertEquals("背单词", todo.getString("title"), "归档不能删条目")
		assertFalse(todo.has("planId"), "归档必须解绑")
	}

	@Test
	fun `patch is all or nothing`(): Unit = runBlocking {
		val (store, ex) = setup()
		ex.execute("plan_create", JSONObject().put("title", "计划A"))
		val planId = store.live("plans").first().getString("id")

		// 第二个 op 缺 title → 整批不写（第一个 create_todo 也不能落库）
		val ops = JSONArray()
			.put(JSONObject().put("op", "create_todo").put("title", "第一条"))
			.put(JSONObject().put("op", "create_todo")) // 缺 title
		val r = ex.execute("plan_patch", JSONObject().put("plan_id", planId).put("ops", ops))
		assertFalse(r.ok, r.content)
		assertTrue(r.content.contains("批次未写入任何修改"), r.content)
		assertEquals(0, store.live("todos").size, "整批回滚：第一条也不能落库")
		assertEquals(1, store.live("plans").first().getInt("revision"), "失败批次不许推进 revision")
	}

	@Test
	fun `base revision conflict is rejected`(): Unit = runBlocking {
		val (store, ex) = setup()
		ex.execute("plan_create", JSONObject().put("title", "计划A"))
		val planId = store.live("plans").first().getString("id")

		val okOps = JSONArray().put(JSONObject().put("op", "create_todo").put("title", "任务1"))
		val first = ex.execute("plan_patch", JSONObject().put("plan_id", planId).put("ops", okOps))
		assertTrue(first.ok, first.content)
		assertEquals(2, store.live("plans").first().getInt("revision"), "成功批次换 revision+1")

		// 基于旧 rev=1 再改 → 必须拒绝
		val stale = ex.execute(
			"plan_patch",
			JSONObject().put("plan_id", planId).put("base_revision", 1)
				.put("ops", JSONArray().put(JSONObject().put("op", "create_todo").put("title", "任务2"))),
		)
		assertFalse(stale.ok, stale.content)
		assertTrue(stale.content.contains("先 plan_query"), stale.content)
		assertEquals(1, store.live("todos").size, "冲突批次不许写入")
	}

	@Test
	fun `same client key is idempotent`(): Unit = runBlocking {
		val (store, ex) = setup()
		ex.execute("plan_create", JSONObject().put("title", "计划A"))
		val planId = store.live("plans").first().getString("id")

		val ops = JSONArray().put(JSONObject().put("op", "create_todo").put("title", "只建一次"))
		val args = JSONObject().put("plan_id", planId).put("ops", ops).put("client_key", "k-001")
		val first = ex.execute("plan_patch", args)
		assertTrue(first.ok, first.content)
		assertEquals(1, store.live("todos").size)

		// 同 key 重发（模型重试/网络重发）→ 不重复建
		val again = ex.execute("plan_patch", args)
		assertTrue(again.ok, again.content)
		assertTrue(again.content.contains("未重复执行"), again.content)
		assertEquals(1, store.live("todos").size, "幂等键必须防重复执行")
	}

	@Test
	fun `attach and detach change membership`(): Unit = runBlocking {
		val (store, ex) = setup()
		ex.execute("plan_create", JSONObject().put("title", "计划A"))
		val planId = store.live("plans").first().getString("id")
		val t = store.upsert("todos", JSONObject().put("title", "独立待办").put("date", "2026-12-10"))

		val attachOps = JSONArray().put(
			JSONObject().put("op", "attach").put("kind", "todo").put("id", t.getString("id")),
		)
		assertTrue(ex.execute("plan_patch", JSONObject().put("plan_id", planId).put("ops", attachOps)).ok)
		assertEquals(planId, store.live("todos").first().getString("planId"))

		// plan_query 能看到它
		val q = ex.execute("plan_query", JSONObject().put("plan_id", planId)).content
		assertTrue(q.contains("独立待办"), q)

		val detachOps = JSONArray().put(
			JSONObject().put("op", "detach").put("kind", "todo").put("id", t.getString("id")),
		)
		assertTrue(ex.execute("plan_patch", JSONObject().put("plan_id", planId).put("ops", detachOps)).ok)
		assertFalse(store.live("todos").first().has("planId"))
	}

	@Test
	fun `unknown plan is refused with guidance`(): Unit = runBlocking {
		val (_, ex) = setup()
		// 没有任何计划时 plan_query/plan_patch 必须明确指路 plan_create
		val q = ex.execute("plan_query", JSONObject())
		assertFalse(q.ok, q.content)
		assertTrue(q.content.contains("plan_create"), q.content)
		// 标题为空
		assertFalse(ex.execute("plan_create", JSONObject().put("title", "  ")).ok)
		// 指定不存在的 plan_id
		val bad = ex.execute("plan_query", JSONObject().put("plan_id", "nope"))
		assertFalse(bad.ok)
		assertTrue(bad.content.contains("不存在"), bad.content)
	}

	@Test
	fun `bad op names and too many ops are refused`(): Unit = runBlocking {
		val (store, ex) = setup()
		ex.execute("plan_create", JSONObject().put("title", "计划A"))
		val planId = store.live("plans").first().getString("id")

		val bad = JSONArray().put(JSONObject().put("op", "delete_everything"))
		val r = ex.execute("plan_patch", JSONObject().put("plan_id", planId).put("ops", bad))
		assertFalse(r.ok)
		assertTrue(r.content.contains("op 不认识"), r.content)

		val many = JSONArray()
		repeat(51) { many.put(JSONObject().put("op", "create_todo").put("title", "x$it")) }
		val r2 = ex.execute("plan_patch", JSONObject().put("plan_id", planId).put("ops", many))
		assertFalse(r2.ok)
		assertTrue(r2.content.contains("最多 50"), r2.content)

		// attach 到不存在的条目 → 整批拒
		val badAttach = JSONArray().put(JSONObject().put("op", "attach").put("kind", "todo").put("id", "nope"))
		val r3 = ex.execute("plan_patch", JSONObject().put("plan_id", planId).put("ops", badAttach))
		assertFalse(r3.ok)
		assertTrue(r3.content.contains("不存在"), r3.content)
	}

	@Test
	fun `all four plan tools exist in contract`() {
		listOf("plan_create", "plan_query", "plan_patch", "plan_archive")
			.forEach { assertTrue(ToolCatalog.byName(it) != null, "$it 不在契约里") }
	}
}
