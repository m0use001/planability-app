package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * 第四批门（会红）：
 * 1. `memory_forget` 接受 id **或** name（模型手上通常只有 name）；
 * 2. `usage_report` 从 tools_audit.jsonl 聚合成功/失败/耗时（没有文件时明确回话）；
 * 3. `plan_category_list` 只统计 tag（PC 无 place/folder），非法 kind 拒绝；
 * 4. `undo_last_write` 没栈时明确回话、有栈时回滚并报条数。
 */
class MemoryAndSystemToolsTest {

	private fun setup(undo: (suspend () -> MemoryAndSystemTools.UndoResult?)? = null): Pair<JsonStore, ToolExecutor> {
		val dir = Files.createTempDirectory("memsys").toFile()
		val store = JsonStore(dir)
		val ex = ToolExecutor(store, ApprovalPolicy("full")).also { e ->
			CoreTools(store).registerAll(e)
			MemoryAndSystemTools(store, dir, undo).registerAll(e)
			e.setApprovalHandler { ToolExecutor.Decision.ALLOW_ONCE }
		}
		return store to ex
	}

	@Test
	fun `memory forget accepts id or name`(): Unit = runBlocking {
		val (store, ex) = setup()
		store.upsert("memories", JSONObject().put("name", "构建习惯").put("description", "x").put("body", "y"))
		store.upsert("memories", JSONObject().put("name", "项目背景").put("description", "x").put("body", "y"))

		// 按 name 删
		val byName = ex.execute("memory_forget", JSONObject().put("name", "构建习惯"))
		assertTrue(byName.ok, byName.content)
		assertTrue(store.live("memories").none { it.optString("name") == "构建习惯" }, "按 name 必须删得掉")

		// 按 id 删
		val id = store.live("memories").first().getString("id")
		val byId = ex.execute("memory_forget", JSONObject().put("id", id))
		assertTrue(byId.ok, byId.content)
		assertTrue(store.live("memories").isEmpty())

		// 都没有 → FAIL
		assertFalse(ex.execute("memory_forget", JSONObject()).ok)
		// 找不到 → FAIL
		assertFalse(ex.execute("memory_forget", JSONObject().put("name", "不存在")).ok)
	}

	@Test
	fun `usage report aggregates audit jsonl`(): Unit = runBlocking {
		val dir = Files.createTempDirectory("usage").toFile()
		val store = JsonStore(dir)
		val ex = ToolExecutor(store, ApprovalPolicy("full")).also { e ->
			MemoryAndSystemTools(store, dir).registerAll(e)
		}
		// 没有文件 → 明确回话
		assertTrue(ex.execute("usage_report", JSONObject()).content.contains("暂无审计记录"))

		// 造审计行（与 JsonStore.audit 同格式）
		File(dir, "tools_audit.jsonl").writeText(
			listOf(
				"""{"tool":"todo_create","input":{},"ok":true,"ms":10,"at":1}""",
				"""{"tool":"todo_create","input":{},"ok":true,"ms":20,"at":2}""",
				"""{"tool":"todo_create","input":{},"ok":false,"ms":5,"at":3}""",
				"""{"tool":"now","input":{},"ok":true,"ms":1,"at":4}""",
			).joinToString("\n"),
			Charsets.UTF_8,
		)
		val out = ex.execute("usage_report", JSONObject()).content
		assertTrue(out.contains("todo_create: 成功 2 失败 1 累计 35ms"), out)
		assertTrue(out.contains("now: 成功 1 失败 0 累计 1ms"), out)
	}

	@Test
	fun `plan category list counts tags only`(): Unit = runBlocking {
		val (store, ex) = setup()
		assertTrue(ex.execute("plan_category_list", JSONObject()).content.contains("还没有任何在用标签"))

		store.upsert("todos", JSONObject().put("title", "a").put("tag", "学习"))
		store.upsert("todos", JSONObject().put("title", "b").put("tag", "学习"))
		store.upsert("schedules", JSONObject().put("title", "c").put("tag", "运动"))
		val out = ex.execute("plan_category_list", JSONObject().put("kind", "tag")).content
		assertTrue(out.contains("学习×2"), out)
		assertTrue(out.contains("运动×1"), out)
		// 降序：学习在前
		assertTrue(out.indexOf("学习") < out.indexOf("运动"), "按次数降序：$out")

		// PC 没有 place/folder 分类 → 明确拒绝
		val bad = ex.execute("plan_category_list", JSONObject().put("kind", "place"))
		assertFalse(bad.ok)
		assertTrue(bad.content.contains("PC 没有 place/folder"), bad.content)
	}

	@Test
	fun `undo last write reports when stack is empty or present`(): Unit = runBlocking {
		// 无撤销栈
		val (_, ex) = setup(undo = null)
		assertTrue(ex.execute("undo_last_write", JSONObject()).content.contains("没有可撤销"))

		// 有栈：回滚成功
		val (_, ex2) = setup(undo = { MemoryAndSystemTools.UndoResult("todo_create", "todos", 12) })
		val out = ex2.execute("undo_last_write", JSONObject()).content
		assertTrue(out.contains("已撤销：todo_create"), out)
		assertTrue(out.contains("恢复 12 条记录"), out)

		// 有栈但空
		val (_, ex3) = setup(undo = { null })
		assertTrue(ex3.execute("undo_last_write", JSONObject()).content.contains("没有可撤销"))
	}

	@Test
	fun `all four exist in contract`() {
		listOf("memory_forget", "usage_report", "plan_category_list", "undo_last_write")
			.forEach { assertTrue(ToolCatalog.byName(it) != null, "$it 不在契约里") }
	}
}
