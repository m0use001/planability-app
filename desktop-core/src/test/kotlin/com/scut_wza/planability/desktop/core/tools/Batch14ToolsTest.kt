package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.model.DualSlotProvider
import io.github.m0use001.planability.desktop.core.store.JsonStore
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * 第十四批门（会红）：
 * 1. **file_export**：纯文本导出真落盘；办公扩展名拒并指路；`..` 拒；已存在拒；
 * 2. **model_switch**：清单内成功且写 kv `model.current`，清单外 [FAIL]；
 * 3. **kb_ask**：命中出证据包带 [编号]；零命中明说「没有覆盖」且**不打 [FAIL]**（拒答是正常业务结果）；
 * 4. **ask_expert / deep_plan**：未接入 fail closed；接入假 runner 后透传 + 分页；
 * 5. **digest_query**：按天过滤（今天/昨天）、offset 翻页、坏 day [FAIL]；
 * 6. **file_edit_document**：改 [P2] → 读回只见新文字，其余段原样；越界 index [FAIL]；
 * 7. **file_edit_sheet**：set 数字单元格 / addRow / delRow 读回逐条验证；
 * 8. **file_edit_deck**：改第 1 页标题 → 读回见新标题不见旧标题。
 */
class Batch14ToolsTest {

	private fun setup(): Setup {
		val dir = Files.createTempDirectory("batch14").toFile()
		val store = JsonStore(dir)
		val exports = File(dir, "exports")
		val ex = ToolExecutor(store, ApprovalPolicy("full")).also { e ->
			CoreTools(store).registerAll(e)
			DocumentTools(exports).registerAll(e)
			DocumentReadTools(exports).registerAll(e)
			Batch14Tools(store, exports, modelRegistry = { listOf("model-a", "model-b") }).registerAll(e)
			e.setApprovalHandler { ToolExecutor.Decision.ALLOW_ONCE }
		}
		return Setup(store, ex, exports)
	}

	private data class Setup(val store: JsonStore, val ex: ToolExecutor, val exports: File)

	// ---------------- 1. file_export ----------------

	@Test
	fun `file_export writes text and rejects office paths and duplicates`(): Unit = runBlocking {
		val (_, ex, exports) = setup()
		val ok = ex.execute("file_export", JSONObject().put("filename", "大纲.md").put("content", "# 标题\n正文"))
		assertTrue(ok.ok, ok.content)
		assertEquals("# 标题\n正文", File(exports, "大纲.md").readText(Charsets.UTF_8))

		// 办公格式指路专门工具
		val office = ex.execute("file_export", JSONObject().put("filename", "假.docx").put("content", "x"))
		assertFalse(office.ok, office.content)
		assertTrue(office.content.contains("file_build_deck"), office.content)
		// 穿越拒 / 已存在拒 / 空内容拒
		assertFalse(ex.execute("file_export", JSONObject().put("filename", "../evil.txt").put("content", "x")).ok)
		assertFalse(ex.execute("file_export", JSONObject().put("filename", "大纲.md").put("content", "x")).ok)
		assertFalse(ex.execute("file_export", JSONObject().put("filename", "新.md").put("content", "")).ok)
	}

	// ---------------- 2. model_switch ----------------

	@Test
	fun `model_switch writes kv only for enabled models`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		val ok = ex.execute("model_switch", JSONObject().put("model", "model-b"))
		assertTrue(ok.ok, ok.content)
		assertEquals("model-b", store.kvGet("model.current"))

		val bad = ex.execute("model_switch", JSONObject().put("model", "没启用"))
		assertFalse(bad.ok, bad.content)
		assertTrue(bad.content.contains("model-a"), "失败话术要报当前启用清单：${bad.content}")
		assertEquals("model-b", store.kvGet("model.current"), "失败的切换不许写 kv")
	}

	@Test
	fun `model current installs into main slot on apply`(): Unit = runBlocking {
		val (store, _, _) = setup()
		val provider = DualSlotProvider(main = io.github.m0use001.planability.desktop.core.model.SlotConfig("http://x/v1", "old-model"))

		// 空值 → 不动
		Batch14Tools.applyModelCurrent(null, provider)
		Batch14Tools.applyModelCurrent("  ", provider)
		assertEquals("old-model", provider.mainSlot().model)

		// 有值 → 主槽换名（装配方从 kv 或 config.json 解析后传入）
		Batch14Tools.applyModelCurrent("model-b", provider)
		assertEquals("model-b", provider.mainSlot().model, "model_switch 的目标必须能被装配回主槽（否则切换是假的）")
	}

	// ---------------- 3. kb_ask ----------------

	@Test
	fun `kb_ask returns cited evidence pack or honest no-coverage`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		store.upsert("notes", JSONObject().put("title", "线代笔记").put("body", "特征值与对角化是期末重点"))
		store.upsert("notes", JSONObject().put("title", "菜谱").put("body", "红烧肉要焯水"))

		val hit = ex.execute("kb_ask", JSONObject().put("query", "期末 考什么"))
		assertTrue(hit.ok, hit.content)
		assertTrue(hit.content.contains("[1]"), hit.content)
		assertTrue(hit.content.contains("线代笔记"), hit.content)
		assertFalse(hit.content.contains("菜谱"), "不相关的笔记不该进证据包：${hit.content}")

		val miss = ex.execute("kb_ask", JSONObject().put("query", "量子力学"))
		assertTrue(miss.ok, "拒答是正常返回不是失败：${miss.content}")
		assertTrue(miss.content.contains("没有覆盖"), miss.content)

		// tag 过滤：带 tag 的才进检索面
		store.upsert("notes", JSONObject().put("title", "旧线代").put("body", "特征值旧说法").put("tags", JSONArray().put("archived")))
		val tagged = ex.execute("kb_ask", JSONObject().put("query", "特征值").put("tag", "archived"))
		assertTrue(tagged.content.contains("旧线代"), tagged.content)
		assertFalse(tagged.content.contains("[1] 线代笔记"), "带 tag 时只检索该 tag：${tagged.content}")
	}

	// ---------------- 4. ask_expert / deep_plan ----------------

	@Test
	fun `expert delegation fails closed until wired then pages answers`(): Unit = runBlocking {
		val (_, ex, _) = setup()
		val notWired = ex.execute("ask_expert", JSONObject().put("agent", "planner").put("question", "排期"))
		assertFalse(notWired.ok, "未接入必须显式失败（fail closed）：${notWired.content}")
		val planNotWired = ex.execute("deep_plan", JSONObject().put("task", "做规划"))
		assertFalse(planNotWired.ok, planNotWired.content)
		assertFalse(ex.execute("ask_expert", JSONObject().put("agent", "bogus").put("question", "x")).ok)

		var seenAgent = ""
		var seenQuestion = ""
		val long = "甲".repeat(9000) + "TAIL"
		ex.setExpertRunner { agent, question ->
			seenAgent = agent; seenQuestion = question
			if (agent == "planner" && question.contains("复杂任务")) long else "答[$agent]：$question"
		}
		val wired = ex.execute("ask_expert", JSONObject().put("agent", "tutor").put("question", "讲讲特征值"))
		assertTrue(wired.ok, wired.content)
		assertTrue(wired.content.contains("答[tutor]：讲讲特征值"), wired.content)
		assertEquals("tutor", seenAgent)

		val paged = ex.execute(
			"deep_plan",
			JSONObject().put("task", "复杂任务：调研并写方案").put("offset", 9000),
		)
		assertTrue(paged.ok, paged.content)
		assertTrue(paged.content.contains("TAIL"), "offset 续读要能拿到尾部：${paged.content.take(200)}")
		assertTrue(seenQuestion.contains("调研并写方案"), "deep_plan 要把 task 透传给 planner")
	}

	// ---------------- 5. digest_query ----------------

	@Test
	fun `digest_query filters by day and pages with offset`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		val zone = ZoneId.systemDefault()
		val todayNoon = LocalDate.now().atStartOfDay(zone).toInstant().toEpochMilli() + 12 * 3_600_000L
		val yestNoon = LocalDate.now().minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() + 12 * 3_600_000L
		store.upsert("chat_digests", JSONObject().put("sourceGroup", "班级群").put("date", todayNoon).put("digest", "今天的要点"))
		store.upsert("chat_digests", JSONObject().put("sourceGroup", "家群").put("date", todayNoon - 3_600_000L).put("digest", "今天较早的要点"))
		store.upsert("chat_digests", JSONObject().put("sourceGroup", "工作群").put("date", yestNoon).put("digest", "昨天的要点"))

		val today = ex.execute("digest_query", JSONObject())
		assertTrue(today.ok, today.content)
		assertTrue(today.content.contains("今天的要点"), today.content)
		assertFalse(today.content.contains("昨天的要点"), "缺省只查今天：${today.content}")

		val paged = ex.execute("digest_query", JSONObject().put("offset", 1))
		assertTrue(paged.content.contains("今天较早的要点"), "offset=1 跳过最新一条：${paged.content}")
		assertFalse(paged.content.contains("班级群"), paged.content)

		val yest = ex.execute("digest_query", JSONObject().put("day", "昨天"))
		assertTrue(yest.content.contains("昨天的要点"), yest.content)

		val empty = ex.execute("digest_query", JSONObject().put("day", "2020-01-01"))
		assertTrue(empty.ok && empty.content.contains("没有提纯记录"), empty.content)
		assertFalse(ex.execute("digest_query", JSONObject().put("day", "坏日期")).ok)
	}

	// ---------------- 6. file_edit_document ----------------

	@Test
	fun `docx paragraph edit replaces only targeted paragraph`(): Unit = runBlocking {
		val (_, ex, exports) = setup()
		assertTrue(
			ex.execute(
				"file_export_document",
				JSONObject().put("filename", "源.docx").put("content", "第一段\n第二段\n第三段"),
			).ok,
		)
		val before = ex.execute("file_read_document", JSONObject().put("name", "exports/源.docx")).content
		assertTrue(before.contains("[P2] 第二段") || before.contains("第二段"), before)

		val edited = ex.execute(
			"file_edit_document",
			JSONObject().put("path", "exports/源.docx")
				.put("edits", JSONArray().put(JSONObject().put("index", 2).put("text", "全新文字"))),
		)
		assertTrue(edited.ok, edited.content)
		assertTrue(edited.content.contains("_改.docx"), edited.content)

		val after = ex.execute("file_read_document", JSONObject().put("name", "exports/源_改.docx")).content
		assertTrue(after.contains("全新文字"), after)
		assertTrue(after.contains("第一段") && after.contains("第三段"), "未列出的段落不许被碰：$after")
		assertFalse(after.contains("第二段"), "被替换段的旧文字必须消失：$after")

		assertFalse(File(exports, "源.docx").length() == 0L, "原文件保持未动")
		val oob = ex.execute(
			"file_edit_document",
			JSONObject().put("path", "exports/源.docx")
				.put("edits", JSONArray().put(JSONObject().put("index", 99).put("text", "x"))),
		)
		assertFalse(oob.ok, oob.content)
	}

	// ---------------- 7. file_edit_sheet ----------------

	@Test
	fun `xlsx set addRow delRow round-trip`(): Unit = runBlocking {
		val (_, ex, _) = setup()
		assertTrue(
			ex.execute(
				"file_export_document",
				JSONObject().put("filename", "表.xlsx").put("content", "姓名\t分数\n张三\t90\n李四\t85"),
			).ok,
		)
		val set1 = ex.execute(
			"file_edit_sheet",
			JSONObject().put("path", "exports/表.xlsx").put(
				"ops",
				JSONArray()
					.put(JSONObject().put("op", "set").put("sheet", "Sheet1").put("cell", "B2").put("value", 95))
					.put(JSONObject().put("op", "addRow").put("sheet", "Sheet1").put("values", JSONArray().put("王五").put(70))),
			),
		)
		assertTrue(set1.ok, set1.content)
		val after1 = ex.execute("file_read_document", JSONObject().put("name", "exports/表_改.xlsx")).content
		assertTrue(after1.contains("95"), "set B2=95 要写进去：$after1")
		assertTrue(after1.contains("王五"), "addRow 要在末尾加行：$after1")
		assertTrue(after1.contains("张三") && after1.contains("李四"), after1)

		val del = ex.execute(
			"file_edit_sheet",
			JSONObject().put("path", "exports/表_改.xlsx").put(
				"ops",
				JSONArray().put(JSONObject().put("op", "delRow").put("sheet", "Sheet1").put("row", 2)),
			).put("out", "表_删行.xlsx"),
		)
		assertTrue(del.ok, del.content)
		val after2 = ex.execute("file_read_document", JSONObject().put("name", "exports/表_删行.xlsx")).content
		assertFalse(after2.contains("张三"), "delRow 2 后张三所在行必须消失：$after2")
		assertTrue(after2.contains("李四") && after2.contains("王五"), after2)

		// 坏 op / 缺 sheet / 越界行都 [FAIL]
		assertFalse(
			ex.execute(
				"file_edit_sheet",
				JSONObject().put("path", "exports/表.xlsx").put(
					"ops",
					JSONArray().put(JSONObject().put("op", "delRow").put("sheet", "Sheet1").put("row", 99)),
				),
			).ok,
		)
		assertFalse(
			ex.execute(
				"file_edit_sheet",
				JSONObject().put("path", "exports/表.xlsx").put(
					"ops",
					JSONArray().put(JSONObject().put("op", "set").put("sheet", "不存在").put("cell", "A1").put("value", 1)),
				),
			).ok,
		)
	}

	// ---------------- 8. file_edit_deck ----------------

	@Test
	fun `pptx slide edit replaces page title only`(): Unit = runBlocking {
		val (_, ex, _) = setup()
		val slides = JSONArray()
			.put(
				JSONObject().put("title", "旧标题").put(
					"blocks",
					JSONArray().put(JSONObject().put("type", "bullets").put("items", JSONArray().put("要点一").put("要点二"))),
				),
			)
			.put(
				JSONObject().put("title", "第二页").put(
					"blocks",
					JSONArray().put(JSONObject().put("type", "para").put("text", "正文页")),
				),
			)
		assertTrue(
			ex.execute(
				"file_build_deck",
				JSONObject().put("filename", "汇报.pptx").put("slides", slides),
			).ok,
		)
		val edited = ex.execute(
			"file_edit_deck",
			JSONObject().put("path", "exports/汇报.pptx").put(
				"slides",
				JSONArray().put(
					JSONObject().put("pageNo", 1).put("title", "新标题")
						.put("blocks", JSONArray().put(JSONObject().put("type", "bullets").put("items", JSONArray().put("新要点")))),
				),
			),
		)
		assertTrue(edited.ok, edited.content)

		val after = ex.execute("file_read_document", JSONObject().put("name", "exports/汇报_改.pptx")).content
		assertTrue(after.contains("新标题"), after)
		assertTrue(after.contains("新要点"), after)
		assertFalse(after.contains("旧标题"), "被替换页的旧标题必须消失：$after")
		assertTrue(after.contains("第二页"), "没列出的页不许被碰：$after")

		val noPage = ex.execute(
			"file_edit_deck",
			JSONObject().put("path", "exports/汇报.pptx").put(
				"slides",
				JSONArray().put(JSONObject().put("pageNo", 9).put("title", "x")),
			),
		)
		assertFalse(noPage.ok, noPage.content)
	}
}