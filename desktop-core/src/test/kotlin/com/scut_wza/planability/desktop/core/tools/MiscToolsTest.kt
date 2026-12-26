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
 * 第十三批门（会红）：
 * 1. **calendar_export_ics** 产出合法 iCalendar（BEGIN:VCALENDAR/VEVENT + DTSTART），时区换算正确；
 * 2. **memory_invalidate** 打标后 memory_search 不再返回，但库里仍在（失效不删），undo 可恢复可见；
 * 3. **plan_category_create** 校验（空名/超长/坏 kind/重名/place parent 不存在拒）；
 * 4. **file_library 六件**：list 递归树、read 文本、write 不覆盖/父目录自动建、mkdir、rename 不覆盖、
 *    delete 非空目录需 recursive、**路径穿越（..）全拒**、二进制标「二进制」不标「0 字」。
 */
class MiscToolsTest {

	private fun setup(): Triple<JsonStore, ToolExecutor, File> {
		val dir = Files.createTempDirectory("misc13").toFile()
		val store = JsonStore(dir)
		val exports = File(dir, "exports")
		val library = File(dir, "library")
		val ex = ToolExecutor(store, ApprovalPolicy("full")).also { e ->
			CoreTools(store).registerAll(e)
			MemoryAndSystemTools(store, dir, undoLast = {
				e.undoLastWrite()?.let { MemoryAndSystemTools.UndoResult(it.tool, it.collection, it.restored) }
			}).registerAll(e)
			MiscTools(store, exports).registerAll(e)
			LibraryFsTools(library).registerAll(e)
			e.setApprovalHandler { ToolExecutor.Decision.ALLOW_ONCE }
		}
		return Triple(store, ex, dir)
	}

	@Test
	fun `ics export produces valid vcalendar with utc times`(): Unit = runBlocking {
		val (store, ex, dir) = setup()
		// 建一条带时区的日程 2026-12-10T15:00:00+08:00 = 07:00 UTC
		val c = ex.execute(
			"schedule_create",
			JSONObject().put("title", "组会").put("startIso", "2026-12-10T15:00:00+08:00").put("endIso", "2026-12-10T16:00:00+08:00"),
		)
		assertTrue(c.ok, c.content)
		val id = store.live("schedules").first().getString("id")

		val r = ex.execute("calendar_export_ics", JSONObject().put("id", id))
		assertTrue(r.ok, r.content)
		val ics = File(dir, "exports/schedule_$id.ics").readText(Charsets.UTF_8)
		assertTrue(ics.contains("BEGIN:VCALENDAR"), ics)
		assertTrue(ics.contains("BEGIN:VEVENT"), ics)
		assertTrue(ics.contains("DTSTART:20261210T070000Z"), "东八 15:00 必须换算成 UTC 07:00：\n$ics")
		assertTrue(ics.contains("DTEND:20261210T080000Z"), ics)
		assertTrue(ics.contains("SUMMARY:组会"), ics)

		// 缺 id / 不存在
		assertFalse(ex.execute("calendar_export_ics", JSONObject()).ok)
		assertFalse(ex.execute("calendar_export_ics", JSONObject().put("id", "nope")).ok)
	}

	@Test
	fun `memory invalidate hides from search but keeps in store and is undoable`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		ex.execute("memory_add", JSONObject().put("name", "旧口味").put("body", "用户以前喜欢 A"))
		ex.execute("memory_add", JSONObject().put("name", "新口味").put("body", "用户现在喜欢 B"))

		val before = ex.execute("memory_search", JSONObject().put("query", "口味")).content
		assertTrue(before.contains("旧口味") && before.contains("新口味"), before)

		val inv = ex.execute(
			"memory_invalidate",
			JSONObject().put("names", "旧口味").put("reason", "已被新口味取代").put("replaced_by", "新口味"),
		)
		assertTrue(inv.ok, inv.content)

		val after = ex.execute("memory_search", JSONObject().put("query", "口味")).content
		assertFalse(after.contains("旧口味"), "失效记忆不能再被搜到：$after")
		assertTrue(after.contains("新口味"), after)
		// 失效不删：库里仍在
		assertEquals(2, store.live("memories").size)
		assertTrue(store.live("memories").first { it.optString("name") == "旧口味" }.has("invalidAt"))

		// 撤销后恢复可见
		ex.execute("undo_last_write", JSONObject())
		val restored = ex.execute("memory_search", JSONObject().put("query", "口味")).content
		assertTrue(restored.contains("旧口味"), "撤销 invalidate 后应恢复可见：$restored")

		// replaced_by 不存在 → 拒
		assertFalse(
			ex.execute("memory_invalidate", JSONObject().put("names", "新口味").put("replaced_by", "不存在的")).ok,
		)
		// 找不到目标 → [FAIL]
		val miss = ex.execute("memory_invalidate", JSONObject().put("names", "不存在的记忆"))
		assertFalse(miss.ok)
		assertTrue(miss.content.startsWith("[FAIL]"), miss.content)
	}

	@Test
	fun `plan_category_create validation and place parent`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		assertTrue(ex.execute("plan_category_create", JSONObject().put("name", "工作")).ok)
		assertTrue(ex.execute("plan_category_create", JSONObject().put("name", "学校").put("kind", "place")).ok)

		// 重名拒 / 超长拒 / 空名拒 / 坏 kind 拒
		assertFalse(ex.execute("plan_category_create", JSONObject().put("name", "工作")).ok)
		assertFalse(ex.execute("plan_category_create", JSONObject().put("name", "x".repeat(21))).ok)
		assertFalse(ex.execute("plan_category_create", JSONObject().put("name", "  ")).ok)
		assertFalse(ex.execute("plan_category_create", JSONObject().put("name", "x").put("kind", "bogus")).ok)

		// place 带 parent：父地点存在 → 挂上去
		val sub = ex.execute("plan_category_create", JSONObject().put("name", "F3-312").put("kind", "place").put("parent", "学校"))
		assertTrue(sub.ok, sub.content)
		assertEquals("学校", store.live("categories").first { it.optString("name") == "F3-312" }.optString("parent"))

		// parent 不存在 → 拒
		assertFalse(
			ex.execute("plan_category_create", JSONObject().put("name", "X-1").put("kind", "place").put("parent", "不存在的楼")).ok,
		)
	}

	@Test
	fun `library fs six tools with confine and privacy default`(): Unit = runBlocking {
		val (_, ex, dir) = setup()
		val lib = File(dir, "library")

		// 缺省只列全局（不跨项目盲列）
		ex.execute("file_library_write", JSONObject().put("name", "全局笔记.txt").put("content", "hello"))
		ex.execute("file_library_write", JSONObject().put("project", "线代").put("name", "笔记.txt").put("content", "secret"))
		val listGlobal = ex.execute("file_library_list", JSONObject()).content
		assertTrue(listGlobal.contains("全局笔记.txt"), listGlobal)
		assertFalse(listGlobal.contains("secret"), "缺省 list 不许跨项目泄露内容：$listGlobal")
		assertFalse(listGlobal.contains("线代"), listGlobal)

		// 显式点名项目才能看到
		val listProj = ex.execute("file_library_list", JSONObject().put("project", "线代")).content
		assertTrue(listProj.contains("笔记.txt"), listProj)

		// read
		val r = ex.execute("file_library_read", JSONObject().put("name", "全局笔记.txt"))
		assertTrue(r.ok && r.content == "hello", r.content)

		// write 不覆盖 + 父目录自动建
		val dup = ex.execute("file_library_write", JSONObject().put("name", "全局笔记.txt").put("content", "x"))
		assertFalse(dup.ok, dup.content)
		assertTrue(dup.content.contains("overwrite=true"), dup.content)
		val sub = ex.execute("file_library_write", JSONObject().put("name", "a/b/c.txt").put("content", "deep"))
		assertTrue(sub.ok, sub.content)
		assertTrue(File(lib, "_global/a/b/c.txt").isFile)

		// mkdir / rename（不覆盖）
		assertTrue(ex.execute("file_library_mkdir", JSONObject().put("name", "子目录")).ok)
		assertFalse(ex.execute("file_library_rename", JSONObject().put("from", "全局笔记.txt").put("to", "a/b/c.txt")).ok)
		val rn = ex.execute("file_library_rename", JSONObject().put("from", "全局笔记.txt").put("to", "改名.txt"))
		assertTrue(rn.ok, rn.content)
		assertTrue(File(lib, "_global/改名.txt").isFile)

		// delete：非空目录需 recursive
		val delDir = ex.execute("file_library_delete", JSONObject().put("name", "a"))
		assertFalse(delDir.ok, delDir.content)
		assertTrue(delDir.content.contains("recursive=true"), delDir.content)
		assertTrue(ex.execute("file_library_delete", JSONObject().put("name", "a").put("recursive", true)).ok)
		assertFalse(File(lib, "_global/a").exists())

		// 路径穿越全拒
		assertFalse(ex.execute("file_library_read", JSONObject().put("name", "../secret")).ok)
		assertFalse(ex.execute("file_library_write", JSONObject().put("name", "../evil.txt").put("content", "x")).ok)
		assertFalse(ex.execute("file_library_delete", JSONObject().put("name", "..")).ok)
		assertFalse(File(lib.parentFile, "evil.txt").exists(), "穿越写必须被挡住")

		// 二进制标「二进制」
		ex.execute("file_library_write", JSONObject().put("name", "图.png").put("content", "x"))
		val l2 = ex.execute("file_library_list", JSONObject()).content
		assertTrue(l2.contains("图.png · 二进制"), l2)
		assertFalse(l2.contains("图.png · 1 字"), l2)
		assertFalse(ex.execute("file_library_read", JSONObject().put("name", "图.png")).ok)
	}
}
