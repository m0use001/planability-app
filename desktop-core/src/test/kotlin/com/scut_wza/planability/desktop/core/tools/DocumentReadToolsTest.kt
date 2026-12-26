package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * 第十二批门（会红）：file_read_document 必须把第十一批**真实写出**的 docx/xlsx/pptx 读回文本。
 * 读写闭环 = 用 DocumentTools 生成，再用 DocumentReadTools 读回，比对关键内容。
 */
class DocumentReadToolsTest {

	private fun setup(): Triple<ToolExecutor, File, File> {
		val dir = Files.createTempDirectory("docread").toFile()
		val store = JsonStore(dir)
		val exports = File(dir, "exports")
		val ex = ToolExecutor(store, ApprovalPolicy("full")).also { e ->
			DocumentTools(exports).registerAll(e)
			DocumentReadTools(exports).registerAll(e)
			e.setApprovalHandler { ToolExecutor.Decision.ALLOW_ONCE }
		}
		return Triple(ex, exports, dir)
	}

	@Test
	fun `docx round trip text comes back`(): Unit = runBlocking {
		val (ex, _, _) = setup()
		val content = "# 项目说明\n\n这是正文第一段，包含中文与 English mixed。\n\n- 要点甲\n- 要点乙"
		assertTrue(
			ex.execute("file_export_document", JSONObject().put("filename", "a.docx").put("content", content)).ok,
		)
		val r = ex.execute("file_read_document", JSONObject().put("name", "exports/a.docx"))
		assertTrue(r.ok, r.content)
		assertTrue(r.content.contains("项目说明"), r.content)
		assertTrue(r.content.contains("要点甲"), r.content)
		assertTrue(r.content.contains("English mixed"), r.content)
	}

	@Test
	fun `xlsx round trip cells come back`(): Unit = runBlocking {
		val (ex, _, _) = setup()
		assertTrue(
			ex.execute(
				"file_export_document",
				JSONObject().put("filename", "b.xlsx").put("content", "姓名\t分数\n张三\t90\n李四\t85"),
			).ok,
		)
		val r = ex.execute("file_read_document", JSONObject().put("name", "exports/b.xlsx"))
		assertTrue(r.ok, r.content)
		// 共享串与数值都要回来
		assertTrue(r.content.contains("姓名"), r.content)
		assertTrue(r.content.contains("张三"), r.content)
		assertTrue(r.content.contains("90"), r.content)
	}

	@Test
	fun `pptx round trip slides come back`(): Unit = runBlocking {
		val (ex, _, _) = setup()
		val slides = JSONArray()
			.put(JSONObject().put("title", "年度总结").put("layout", "title"))
			.put(
				JSONObject().put("title", "数据页").put(
					"blocks", JSONArray().put(
						JSONObject().put("type", "bullets").put("items", JSONArray().put("营收增长").put("成本下降")),
					),
				),
			)
		assertTrue(
			ex.execute(
				"file_build_deck",
				JSONObject().put("filename", "c.pptx").put("title", "汇报").put("slides", slides.toString()),
			).ok,
		)
		val r = ex.execute("file_read_document", JSONObject().put("name", "exports/c.pptx"))
		assertTrue(r.ok, r.content)
		assertTrue(r.content.contains("年度总结"), r.content)
		assertTrue(r.content.contains("营收增长"), r.content)
		assertTrue(r.content.contains("页 2"), r.content)
	}

	@Test
	fun `xml escapes survive round trip`() {
		// &amp; 等转义必须反转回原文
		assertEquals("A&B <tag> \"q\"", DocumentReadTools.xmlUnescape("A&amp;B &lt;tag&gt; &quot;q&quot;"))
		assertEquals("中'文", DocumentReadTools.xmlUnescape("中&#39;文"))
		assertEquals("Ê", DocumentReadTools.xmlUnescape("&#x CA;".replace(" ", "")))
	}

	@Test
	fun `missing and invalid files get readable errors`(): Unit = runBlocking {
		val (ex, exports, _) = setup()
		val miss = ex.execute("file_read_document", JSONObject().put("name", "exports/不存在.docx"))
		assertFalse(miss.ok)
		assertTrue(miss.content.contains("不存在"), miss.content)

		// 假 docx（改扩展名的文本）必须报结构错误，不当成功
		exports.mkdirs()
		File(exports, "假.docx").writeText("这不是 zip")
		val fake = ex.execute("file_read_document", JSONObject().put("name", "exports/假.docx"))
		assertFalse(fake.ok, fake.content)
		assertTrue(fake.content.contains("[FAIL]"), fake.content)

		// 路径穿越拒
		assertFalse(ex.execute("file_read_document", JSONObject().put("name", "exports/../x.docx")).ok)
		// 缺参数
		assertFalse(ex.execute("file_read_document", JSONObject()).ok)
	}

	@Test
	fun `large text paginates with offset`(): Unit = runBlocking {
		val (ex, exports, _) = setup()
		// 造一个超过 12KB 的文本导出
		val big = buildString { repeat(1500) { append("第${it}行这是一段足够长的中文内容用来撑过分页阈值。\n") } }
		assertTrue(
			ex.execute("file_export_document", JSONObject().put("filename", "big.md").put("content", big)).ok,
		)
		val p0 = ex.execute("file_read_document", JSONObject().put("name", "exports/big.md"))
		assertTrue(p0.ok, p0.content)
		assertTrue(p0.content.contains("未完，续读传 offset=1"), p0.content)
		val p1 = ex.execute("file_read_document", JSONObject().put("name", "exports/big.md").put("offset", 1))
		assertTrue(p1.ok, p1.content)
		assertTrue(p1.content.contains("第 2 页"), p1.content)
		assertTrue(p1.content.length > 100, "第二页必须有内容")
	}
}
