package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * 生活/系统域工具门（会红）。判据 = Electron `life-tools.ts` / `plan-tools.ts` 的既有行为：
 * 1. **focus**：`focus.json` 与计时器共用同一份（旧记录无 completed 按完成计）；
 * 2. **checkin**：按待办聚合 / 单待办明细 / 类型校验（number 必传 value）；
 * 3. **weekly**：**必须标明「统计口径」**（桌面没有 LLM 周小结存档，不能假装有）；
 * 4. **trash**：恢复后 `deletedAt` 真被去掉（这是"恢复"的唯一判据）；
 * 5. **notebook/note**：同名笔记本拒绝 / 笔记移动 / 软删进回收站。
 */
class LifeToolsTest {

	private fun setup(): Triple<JsonStore, LifeTools, File> {
		val dir = Files.createTempDirectory("lifetools").toFile()
		val store = JsonStore(dir)
		return Triple(store, LifeTools(store, dir), dir)
	}

	private fun executor(store: JsonStore, life: LifeTools, tier: String = "full") =
		ToolExecutor(store, ApprovalPolicy(tier)).also { ex ->
			CoreTools(store).registerAll(ex)
			life.registerAll(ex)
			ex.setApprovalHandler { ToolExecutor.Decision.ALLOW_ONCE }
		}

	@Test
	fun `focus add writes the same file the timer uses`(): Unit = runBlocking {
		val (store, life, dir) = setup()
		val ex = executor(store, life)
		assertTrue(ex.execute("focus_add", JSONObject().put("planned_min", 25)).ok)
		// 文件形状必须与 Electron 相同：数组，元素含 at/seconds/completed
		val arr = org.json.JSONArray(File(dir, "focus.json").readText(Charsets.UTF_8))
		assertEquals(1, arr.length())
		assertEquals(1500, arr.getJSONObject(0).getInt("seconds"))
		assertTrue(arr.getJSONObject(0).getBoolean("completed"))

		val q = ex.execute("focus_query", JSONObject().put("days", 7)).content
		assertTrue(q.contains("25 分钟"), q)
		assertTrue(q.contains("完成 1 次"), q)

		// 参数校验
		assertFalse(ex.execute("focus_add", JSONObject().put("planned_min", 0)).ok)
		assertFalse(ex.execute("focus_add", JSONObject().put("planned_min", 241)).ok)
	}

	@Test
	fun `focus query counts legacy rows without completed as completed`(): Unit = runBlocking {
		val (store, life, dir) = setup()
		// 旧记录（没有 completed 字段）—— Electron 语义：按完成计
		File(dir, "focus.json").writeText(
			"""[{"at":${System.currentTimeMillis()},"seconds":600}]""",
			Charsets.UTF_8,
		)
		val ex = executor(store, life)
		val q = ex.execute("focus_query", JSONObject().put("days", 7)).content
		assertTrue(q.contains("完成 1 次"), "旧记录没有 completed 字段必须按完成计：$q")
	}

	@Test
	fun `checkin add and query round trip`(): Unit = runBlocking {
		val (store, life, _) = setup()
		val ex = executor(store, life)
		val todo = store.upsert("todos", JSONObject().put("title", "称体重").put("date", "2026-12-09"))

		// number 类型不传 value → FAIL
		val bad = ex.execute(
			"checkin_add",
			JSONObject().put("todo_id", todo.getString("id")).put("kind", "number"),
		)
		assertFalse(bad.ok); assertTrue(bad.content.contains("必须传 value"), bad.content)

		val ok = ex.execute(
			"checkin_add",
			JSONObject().put("todo_id", todo.getString("id")).put("kind", "number")
				.put("value", 65.5).put("unit", "kg"),
		)
		assertTrue(ok.ok, ok.content)
		assertTrue(ok.content.contains("65.5 kg"), ok.content)

		// 单待办明细
		val detail = ex.execute("checkin_query", JSONObject().put("todo_id", todo.getString("id"))).content
		assertTrue(detail.contains("65.5 kg"), detail)
		// 全集聚合
		val all = ex.execute("checkin_query", JSONObject()).content
		assertTrue(all.contains("称体重"), all)
		assertTrue(all.contains("1 条"), all)

		// 不存在的待办
		assertFalse(ex.execute("checkin_query", JSONObject().put("todo_id", "nope")).ok)
	}

	@Test
	fun `weekly query declares its statistical basis`(): Unit = runBlocking {
		val (store, life, _) = setup()
		val ex = executor(store, life)
		store.upsert("todos", JSONObject().put("title", "写作业").put("status", "done").put("date", "2026-12-09"))
		store.upsert("schedules", JSONObject().put("title", "组会").put("date", "2026-12-09"))
		store.upsert("notes", JSONObject().put("title", "笔记A").put("body", "x"))
		val out = ex.execute("weekly_query", JSONObject()).content
		assertTrue(out.contains("统计口径"), "必须说明这是统计口径而非 LLM 周小结：$out")
		assertTrue(out.contains("没有 LLM 周小结存档"), out)
		assertTrue(out.contains("动了 1 条，其中完成 1 条"), out)
		assertTrue(out.contains("组会"), out)
	}

	@Test
	fun `trash restore really clears deletedAt`(): Unit = runBlocking {
		val (store, life, _) = setup()
		val ex = executor(store, life)
		val todo = store.upsert("todos", JSONObject().put("title", "要删的").put("date", "2026-12-09"))
		val id = todo.getString("id")
		assertTrue(store.softDelete("todos", id))
		assertEquals(0, store.live("todos").size, "软删后不该在活集合里")

		val trash = ex.execute("trash_query", JSONObject()).content
		assertTrue(trash.contains("要删的"), trash)
		assertTrue(trash.contains("待办："), trash)

		val restored = ex.execute("trash_restore", JSONObject().put("kind", "todo").put("id", id))
		assertTrue(restored.ok, restored.content)
		val back = store.load("todos").first { it.getString("id") == id }
		assertFalse(back.has("deletedAt"), "恢复必须真的去掉 deletedAt 字段")
		assertEquals(1, store.live("todos").size)

		// 再恢复一次 → FAIL（已经不在回收站）
		assertFalse(ex.execute("trash_restore", JSONObject().put("kind", "todo").put("id", id)).ok)
		// 非法 kind
		assertFalse(ex.execute("trash_restore", JSONObject().put("kind", "bogus").put("id", id)).ok)
	}

	@Test
	fun `notebook list create and note edit move`(): Unit = runBlocking {
		val (store, life, _) = setup()
		val ex = executor(store, life)

		assertTrue(ex.execute("notebook_list", JSONObject()).content.contains("还没有笔记本"))

		assertTrue(ex.execute("notebook_create", JSONObject().put("name", "学习")).ok)
		// 同名必须拒
		val dup = ex.execute("notebook_create", JSONObject().put("name", "学习"))
		assertFalse(dup.ok); assertTrue(dup.content.contains("已有同名"), dup.content)

		val nbId = store.live("notebooks").first().getString("id")
		val note = store.upsert("notes", JSONObject().put("title", "笔记一").put("body", "原文"))
		val noteId = note.getString("id")

		val lst = ex.execute("notebook_list", JSONObject()).content
		assertTrue(lst.contains("「学习」：0 篇"), lst)
		assertTrue(lst.contains("未归类 1 篇"), lst)

		// 编辑 + 移动
		val ed = ex.execute(
			"note_edit",
			JSONObject().put("id", noteId).put("title", "笔记一改").put("content", "新正文").put("notebook", "学习"),
		)
		assertTrue(ed.ok, ed.content)
		val after = store.live("notes").first { it.getString("id") == noteId }
		assertEquals("笔记一改", after.getString("title"))
		assertEquals("新正文", after.getString("body"))
		assertEquals(nbId, after.getString("notebookId"))

		// 什么都没传 → FAIL
		assertFalse(ex.execute("note_edit", JSONObject().put("id", noteId)).ok)
		// 不存在的笔记本 → FAIL 且指路 notebook_list
		val badNb = ex.execute("note_edit", JSONObject().put("id", noteId).put("notebook", "没有"))
		assertTrue(badNb.content.contains("notebook_list"), badNb.content)
	}

	@Test
	fun `note delete is soft and reappears in trash`(): Unit = runBlocking {
		val (store, life, _) = setup()
		val ex = executor(store, life)
		val note = store.upsert("notes", JSONObject().put("title", "要删的笔记").put("body", "x"))
		val r = ex.execute("note_delete", JSONObject().put("id", note.getString("id")))
		assertTrue(r.ok, r.content)
		assertTrue(r.content.contains("进了回收站"), r.content)
		assertEquals(0, store.live("notes").size)
		assertTrue(ex.execute("trash_query", JSONObject()).content.contains("《要删的笔记》"))
		// 不存在的笔记
		assertFalse(ex.execute("note_delete", JSONObject().put("id", "nope")).ok)
	}

	@Test
	fun `all ten tools exist in shared contract`() {
		val names = listOf(
			"focus_query", "focus_add", "checkin_query", "checkin_add", "weekly_query",
			"trash_query", "trash_restore", "notebook_list", "notebook_create", "note_edit", "note_delete",
		)
		names.forEach { n ->
			assertTrue(ToolCatalog.byName(n) != null, "$n 不在 shared ToolDefs 里")
		}
	}
}
