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
 * 撤销回路门（会红）：
 * 1. **写成功才入栈**：失败的写（[FAIL]）不产生可撤销项；
 * 2. **undo 回滚真数据**：create → undo → 集合回到写前；
 * 3. **软删墓碑不污染快照**：delete → undo → 记录恢复且 deletedAt 被清掉（深拷贝实证）；
 * 4. **栈是 LIFO**：两次写 → 两次 undo 依次回滚；
 * 5. **多集合批操作**（plan_patch）整体回滚；
 * 6. **undo_last_write 走通壳层 lambda 形态**（MemoryAndSystemTools.UndoResult）。
 */
class UndoStackTest {

	private fun setup(): Triple<JsonStore, ToolExecutor, ToolExecutor> {
		val dir = Files.createTempDirectory("undo").toFile()
		val store = JsonStore(dir)
		val ex = ToolExecutor(store, ApprovalPolicy("full")).also { e ->
			CoreTools(store).registerAll(e)
			PlanWorkspaceTools(store).registerAll(e)
			MemoryAndSystemTools(store, dir, undoLast = {
				e.undoLastWrite()?.let { MemoryAndSystemTools.UndoResult(it.tool, it.collection, it.restored) }
			}).registerAll(e)
			e.setApprovalHandler { ToolExecutor.Decision.ALLOW_ONCE }
		}
		return Triple(store, ex, ex)
	}

	@Test
	fun `successful write is undoable and rolls back data`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		val r = ex.execute("todo_create", JSONObject().put("title", "买牛奶").put("date", "2026-12-10"))
		assertTrue(r.ok, r.content)
		assertEquals(1, store.live("todos").size)
		assertEquals(1, ex.undoDepthForTest())

		val u = ex.execute("undo_last_write", JSONObject())
		assertTrue(u.ok, u.content)
		assertTrue(u.content.contains("todo_create"), u.content)
		assertEquals(0, store.live("todos").size, "撤销后待办必须消失")
		assertEquals(0, ex.undoDepthForTest())

		// 栈空再 undo → 明确说没有
		val u2 = ex.execute("undo_last_write", JSONObject())
		assertTrue(u2.ok)
		assertTrue(u2.content.contains("没有可撤销"), u2.content)
	}

	@Test
	fun `failed write does not enter undo stack`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		ex.execute("todo_create", JSONObject().put("title", "正常任务"))
		assertEquals(1, ex.undoDepthForTest())

		// 失败的写（空标题）不许入栈
		val bad = ex.execute("todo_create", JSONObject().put("title", "  "))
		assertFalse(bad.ok)
		assertEquals(1, ex.undoDepthForTest(), "失败的写不能产生可撤销项")
		assertEquals(1, store.live("todos").size)
	}

	@Test
	fun `undo is LIFO across two writes`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		ex.execute("todo_create", JSONObject().put("title", "第一条"))
		ex.execute("todo_create", JSONObject().put("title", "第二条"))
		assertEquals(2, store.live("todos").size)
		assertEquals(2, ex.undoDepthForTest())

		ex.execute("undo_last_write", JSONObject())
		assertEquals(1, store.live("todos").size)
		assertEquals("第一条", store.live("todos").first().getString("title"), "LIFO：先回滚第二条")

		ex.execute("undo_last_write", JSONObject())
		assertEquals(0, store.live("todos").size)
	}

	@Test
	fun `soft delete undo restores record without tombstone`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		ex.execute("todo_create", JSONObject().put("title", "会被删的"))
		ex.execute("undo_last_write", JSONObject()) // 撤掉 create，栈清空
		assertEquals(0, ex.undoDepthForTest())

		ex.execute("todo_create", JSONObject().put("title", "会被删的"))
		val id = store.live("todos").first().getString("id") // 第二次 create 的新 id
		val d = ex.execute("todo_delete", JSONObject().put("id", id))
		assertTrue(d.ok, d.content)
		assertEquals(0, store.live("todos").size, "软删后 live 看不到")
		assertEquals(1, store.load("todos").size, "但墓碑还在全量里")

		val u = ex.execute("undo_last_write", JSONObject())
		assertTrue(u.ok, u.content)
		val restored = store.live("todos").firstOrNull { it.getString("id") == id }
		assertTrue(restored != null, "撤销软删必须恢复记录")
		assertFalse(restored!!.has("deletedAt"), "恢复的记录不能带墓碑（深拷贝防污染实证）")
	}

	@Test
	fun `plan_patch batch undo restores all collections`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		ex.execute("plan_create", JSONObject().put("title", "计划A"))
		ex.execute("undo_last_write", JSONObject()) // 清掉 plan_create 的栈项，专注测 patch
		// 重新建计划（这次留在栈里也没关系，先拿到 planId）
		ex.execute("plan_create", JSONObject().put("title", "计划A"))
		val planId = store.live("plans").first().getString("id")
		val beforeTodos = store.live("todos").size

		val ops = JSONArray().put(JSONObject().put("op", "create_todo").put("title", "批内任务"))
		val p = ex.execute("plan_patch", JSONObject().put("plan_id", planId).put("ops", ops))
		assertTrue(p.ok, p.content)
		assertEquals(beforeTodos + 1, store.live("todos").size)
		val revBefore = store.live("plans").first().getInt("revision")

		val u = ex.execute("undo_last_write", JSONObject())
		assertTrue(u.ok, u.content)
		assertTrue(u.content.contains("plan_patch"), u.content)
		assertEquals(beforeTodos, store.live("todos").size, "patch 撤销要把新建的待办回滚掉")
		assertEquals(revBefore - 1, store.live("plans").first().getInt("revision"), "revision 也要回滚")
	}

	@Test
	fun `memory forget undo restores memory`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		ex.execute("memory_add", JSONObject().put("name", "用户喜欢深色主题").put("body", "b"))
		assertEquals(1, store.live("memories").size)
		ex.execute("memory_forget", JSONObject().put("name", "用户喜欢深色主题"))
		assertEquals(0, store.live("memories").size)

		val u = ex.execute("undo_last_write", JSONObject())
		assertTrue(u.ok, u.content)
		assertEquals(1, store.live("memories").size, "forget 可撤销")
		assertEquals("用户喜欢深色主题", store.live("memories").first().getString("name"))
	}
}
