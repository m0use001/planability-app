package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.mcp.McpHub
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
 * 第三批门（会红）。判据 = Electron `tools.ts` 的 note/schedule 补全与 extend 域行为：
 * 1. **`schedule_update` 只改传入字段**（改标题不能把时间清空——这是"修改 vs 替换"的分界）；
 * 2. **`assistant_edit` 不许改 key/builtin**（改了等于让模型接管内置人格）；
 * 3. `note_append` 不覆盖正文、空内容不做任何事；
 * 4. `note_search` 子串匹配 + 截断、`note_read` 全文；
 * 5. `mcp_list/connect/disconnect` 走真 McpHub（清单状态真变）；
 * 6. `skill_list` 从技能目录读 frontmatter 的 description。
 */
class ExtendToolsTest {

	private fun setup(withMcp: Boolean = false): Triple<JsonStore, ToolExecutor, File> {
		val dir = Files.createTempDirectory("extendtools").toFile()
		val store = JsonStore(dir)
		val mcp = if (withMcp) McpHub(dir) else null
		val ex = ToolExecutor(store, ApprovalPolicy("full")).also { e ->
			CoreTools(store).registerAll(e)
			LifeTools(store, dir).registerAll(e)
			ExtendTools(store, dir, mcp).registerAll(e)
			e.setApprovalHandler { ToolExecutor.Decision.ALLOW_ONCE }
		}
		return Triple(store, ex, dir)
	}

	@Test
	fun `schedule update only touches provided fields`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		val s = store.upsert(
			"schedules",
			JSONObject().put("title", "组会").put("date", "2026-12-09")
				.put("startIso", "2026-12-09T15:00:00+08:00").put("endIso", "2026-12-09T16:00:00+08:00"),
		)
		val id = s.getString("id")
		val r = ex.execute("schedule_update", JSONObject().put("id", id).put("title", "项目组会"))
		assertTrue(r.ok, r.content)
		assertTrue(r.content.contains("改动字段：title"), "改动字段要如实列出：${r.content}")

		val after = store.live("schedules").first { it.getString("id") == id }
		assertEquals("项目组会", after.getString("title"))
		// 关键：时间必须原样保留（"改标题不该把时间清空"）
		assertEquals("2026-12-09T15:00:00+08:00", after.getString("startIso"), "只改标题时 startIso 不能被清空")
		assertEquals("2026-12-09T16:00:00+08:00", after.getString("endIso"))

		// 什么都没传 → 明确回话，不落库
		val none = ex.execute("schedule_update", JSONObject().put("id", id))
		assertTrue(none.content.contains("没有任何要改的字段") || none.content.contains("没有给出任何要改的字段"), none.content)

		// 不存在的 id
		assertTrue(ex.execute("schedule_update", JSONObject().put("id", "nope").put("title", "x")).content.contains("未找到"))
	}

	@Test
	fun `schedule update can clear repeat explicitly`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		val s = store.upsert(
			"schedules",
			JSONObject().put("title", "英语角").put("date", "2026-12-09").put("repeat", "weekly:3"),
		)
		val id = s.getString("id")
		val r = ex.execute("schedule_update", JSONObject().put("id", id).put("repeat", "none"))
		assertTrue(r.ok, r.content)
		val after = store.live("schedules").first { it.getString("id") == id }
		assertFalse(after.has("repeat"), "repeat=none 必须真的清掉字段")
	}

	@Test
	fun `note append and search and read`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		val n = store.upsert("notes", JSONObject().put("title", "读书笔记").put("body", "第一段"))
		val id = n.getString("id")

		val ap = ex.execute("note_append", JSONObject().put("id", id).put("text", "第二段"))
		assertTrue(ap.ok, ap.content)
		assertTrue(ap.content.contains("追加 3 字"), ap.content)
		assertEquals("第一段\n\n第二段", store.live("notes").first().getString("body"), "追加不能覆盖正文")

		// 空 text 不做任何事
		val empty = ex.execute("note_append", JSONObject().put("id", id).put("text", "   "))
		assertFalse(empty.ok, "空追加必须是失败（[FAIL] 前缀）")
		assertTrue(empty.content.contains("不做任何事"), empty.content)
		assertEquals("第一段\n\n第二段", store.live("notes").first().getString("body"))

		val found = ex.execute("note_search", JSONObject().put("query", "第二")).content
		assertTrue(found.contains("读书笔记"), found)
		assertTrue(found.contains("[${id}]"), found)

		val full = ex.execute("note_read", JSONObject().put("id", id)).content
		assertTrue(full.contains("第一段") && full.contains("第二段"), full)

		assertTrue(ex.execute("note_search", JSONObject().put("query", "不存在的词")).content.contains("无匹配"))
		assertTrue(ex.execute("note_read", JSONObject().put("id", "nope")).content.contains("未找到"))
	}

	@Test
	fun `assistant edit refuses to change key and builtin`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		val a = store.upsert(
			"assistants",
			JSONObject().put("key", "builtin_x").put("name", "内置助手")
				.put("systemPrompt", "原提示").put("builtin", 1),
		)
		val id = a.getString("id")

		val r = ex.execute(
			"assistant_edit",
			JSONObject().put("id", id).put("name", "改了名")
				// 恶意/误用：试图改 key 与 builtin
				.put("key", "hijacked").put("builtin", 0),
		)
		assertTrue(r.ok, r.content)
		val after = store.live("assistants").first { it.getString("id") == id }
		assertEquals("改了名", after.getString("name"))
		assertEquals("builtin_x", after.getString("key"), "key 绝不许被模型改")
		assertEquals(1, after.getInt("builtin"), "builtin 绝不许被模型改")

		// create 校验
		assertFalse(ex.execute("assistant_create", JSONObject().put("name", "").put("systemPrompt", "")).ok)
		assertTrue(ex.execute("assistant_create", JSONObject().put("name", "新助手").put("systemPrompt", "你是助手")).ok)
		assertEquals(2, store.live("assistants").size)

		// list 带 id/key/builtin 标记
		val lst = ex.execute("assistant_list", JSONObject()).content
		assertTrue(lst.contains("builtin_x") && lst.contains("内置"), lst)

		// delete 是软删
		assertTrue(ex.execute("assistant_delete", JSONObject().put("id", id)).ok)
		assertEquals(1, store.live("assistants").size)
	}

	@Test
	fun `mcp tools drive the real hub`(): Unit = runBlocking {
		val (_, ex, _) = setup(withMcp = true)
		assertTrue(ex.execute("mcp_list", JSONObject()).content.contains("没有配置"))
	}

	@Test
	fun `mcp list connect disconnect reflect hub state`(): Unit = runBlocking {
		val dir = Files.createTempDirectory("extend-mcp").toFile()
		val store = JsonStore(dir)
		val hub = McpHub(dir)
		val ex = ToolExecutor(store, ApprovalPolicy("full")).also { e ->
			ExtendTools(store, dir, hub).registerAll(e)
			e.setApprovalHandler { ToolExecutor.Decision.ALLOW_ONCE }
		}
		val def = hub.add("本地服务", "http://127.0.0.1:3000/mcp", now = 1_700_000_000_000)
		val lst = ex.execute("mcp_list", JSONObject()).content
		assertTrue(lst.contains("本地服务") && lst.contains("已停用"), lst)

		val on = ex.execute("mcp_connect", JSONObject().put("id", def.id))
		assertTrue(on.ok, on.content)
		assertTrue(hub.list().first().enabled, "connect 必须真的改 hub 状态")

		val off = ex.execute("mcp_disconnect", JSONObject().put("id", def.id))
		assertTrue(off.ok, off.content)
		assertFalse(hub.list().first().enabled)

		assertTrue(ex.execute("mcp_connect", JSONObject().put("id", "nope")).content.contains("未找到"))
	}

	@Test
	fun `skill list reads frontmatter description`(): Unit = runBlocking {
		val dir = Files.createTempDirectory("extend-skills").toFile()
		val skills = File(dir, "skills").also { it.mkdirs() }
		File(skills, "周计划.md").writeText(
			"---\nname: 周计划\ndescription: 按周排任务\n---\n\n正文",
			Charsets.UTF_8,
		)
		val store = JsonStore(dir)
		val ex = ToolExecutor(store, ApprovalPolicy("full")).also { e ->
			ExtendTools(store, dir, null, skills).registerAll(e)
		}
		val out = ex.execute("skill_list", JSONObject()).content
		assertTrue(out.contains("周计划"), out)
		assertTrue(out.contains("按周排任务"), "frontmatter 的 description 要读出来：$out")

		// 没目录 → 明确回「没有可用技能」
		val emptyEx = ToolExecutor(store, ApprovalPolicy("full")).also { e ->
			ExtendTools(store, dir, null, File(dir, "no-skills")).registerAll(e)
		}
		assertTrue(emptyEx.execute("skill_list", JSONObject()).content.contains("没有可用技能"))
	}

	@Test
	fun `all batch three tools exist in contract`() {
		listOf(
			"note_search", "note_read", "note_append", "schedule_update",
			"assistant_list", "assistant_create", "assistant_edit", "assistant_delete",
			"mcp_list", "mcp_connect", "mcp_disconnect", "skill_list",
		).forEach { assertTrue(ToolCatalog.byName(it) != null, "$it 不在 shared 契约里") }
	}
}
