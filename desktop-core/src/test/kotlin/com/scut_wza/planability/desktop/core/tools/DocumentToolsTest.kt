package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * 第十一批门（会红）：
 * 1. **docx/xlsx 真结构**：产出的文件是合法 OOXML（zip + [Content_Types].xml），且正文可读回；
 * 2. **pptx 走专属工具**：file_export_document 遇 .pptx 必须拒并指路 file_build_deck；
 * 3. **file_build_deck** 产出合法 pptx，slides 空/非法 JSON/非 .pptx 名一律拒；
 * 4. **文件名安全**：带路径或 `..` 拒；
 * 5. **纯文本扩展名照写**（手机口径：AI 选错工具不该让用户拿不到文件）。
 */
class DocumentToolsTest {

	private fun setup(): Pair<ToolExecutor, File> {
		val dir = Files.createTempDirectory("docexport").toFile()
		val store = JsonStore(dir)
		val exports = File(dir, "exports")
		val ex = ToolExecutor(store, ApprovalPolicy("full")).also { e ->
			DocumentTools(exports).registerAll(e)
			e.setApprovalHandler { ToolExecutor.Decision.ALLOW_ONCE }
		}
		return ex to exports
	}

	@Test
	fun `docx export produces real ooxml with readable text`(): Unit = runBlocking {
		val (ex, exports) = setup()
		val r = ex.execute(
			"file_export_document",
			JSONObject().put("filename", "报告.docx").put("content", "# 标题\n\n正文第一段\n\n- 要点一\n- 要点二"),
		)
		assertTrue(r.ok, r.content)
		val f = File(exports, "报告.docx")
		assertTrue(f.isFile && f.length() > 0, "docx 必须真实落盘")
		ZipFile(f).use { z ->
			assertTrue(z.getEntry("[Content_Types].xml") != null, "必须是合法 OOXML")
			assertTrue(z.getEntry("word/document.xml") != null, "必须有正文部件")
			val doc = z.getInputStream(z.getEntry("word/document.xml")).readBytes().toString(Charsets.UTF_8)
			assertTrue(doc.contains("标题"), "正文要真写进去")
			assertTrue(doc.contains("要点一"))
		}
	}

	@Test
	fun `xlsx export produces real ooxml`(): Unit = runBlocking {
		val (ex, exports) = setup()
		val r = ex.execute(
			"file_export_document",
			JSONObject().put("filename", "表.xlsx").put("content", "姓名\t分数\n张三\t90\n李四\t85"),
		)
		assertTrue(r.ok, r.content)
		val f = File(exports, "表.xlsx")
		ZipFile(f).use { z ->
			assertTrue(z.getEntry("[Content_Types].xml") != null)
			assertTrue(z.getEntry("xl/workbook.xml") != null, "必须有工作簿部件")
		}
	}

	@Test
	fun `pptx is refused by export_document and points to build_deck`(): Unit = runBlocking {
		val (ex, _) = setup()
		val r = ex.execute(
			"file_export_document",
			JSONObject().put("filename", "演示.pptx").put("content", "x"),
		)
		assertFalse(r.ok, r.content)
		assertTrue(r.content.contains("file_build_deck"), "必须指路专属工具：${r.content}")
	}

	@Test
	fun `build_deck produces a real pptx`(): Unit = runBlocking {
		val (ex, exports) = setup()
		val slides = JSONArray()
			.put(JSONObject().put("title", "封面").put("layout", "title"))
			.put(
				JSONObject().put("title", "第一部分").put(
					"blocks", JSONArray().put(
						JSONObject().put("type", "bullets")
							.put("items", JSONArray().put("要点一").put("要点二")),
					),
				),
			)
		val r = ex.execute(
			"file_build_deck",
			JSONObject().put("filename", "演示.pptx").put("title", "我的演示").put("slides", slides.toString()),
		)
		assertTrue(r.ok, r.content)
		assertTrue(r.content.contains("2 页"), r.content)
		val f = File(exports, "演示.pptx")
		ZipFile(f).use { z ->
			assertTrue(z.getEntry("[Content_Types].xml") != null)
			assertTrue(z.entries().asSequence().count { it.name.startsWith("ppt/slides/slide") } >= 2, "至少两页")
		}
	}

	@Test
	fun `bad inputs are refused`(): Unit = runBlocking {
		val (ex, _) = setup()
		// 带路径
		assertFalse(ex.execute("file_export_document", JSONObject().put("filename", "../x.docx").put("content", "a")).ok)
		assertFalse(ex.execute("file_export_document", JSONObject().put("filename", "a/b.docx").put("content", "a")).ok)
		// 空内容
		assertFalse(ex.execute("file_export_document", JSONObject().put("filename", "x.docx").put("content", "")).ok)
		// 二进制扩展名拒
		assertFalse(ex.execute("file_export_document", JSONObject().put("filename", "x.exe").put("content", "a")).ok)
		// deck：非 .pptx / 空 slides / 坏 JSON
		assertFalse(ex.execute("file_build_deck", JSONObject().put("filename", "x.doc").put("slides", "[]")).ok)
		assertFalse(ex.execute("file_build_deck", JSONObject().put("filename", "x.pptx").put("slides", "")).ok)
		assertFalse(ex.execute("file_build_deck", JSONObject().put("filename", "x.pptx").put("slides", "not json")).ok)
		assertFalse(ex.execute("file_build_deck", JSONObject().put("filename", "x.pptx").put("slides", "[]")).ok)
	}

	@Test
	fun `plain text extensions are written as is`(): Unit = runBlocking {
		val (ex, exports) = setup()
		for (name in listOf("笔记.md", "页.html", "数据.json", "日历.ics")) {
			val r = ex.execute("file_export_document", JSONObject().put("filename", name).put("content", "# 内容 $name"))
			assertTrue(r.ok, "$name 应照写：${r.content}")
			assertTrue(File(exports, name).readText(Charsets.UTF_8).contains(name))
		}
	}
}
