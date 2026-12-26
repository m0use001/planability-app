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
 * 第七批门（会红）。判据 = 手机端 `WikiLinks` / `life-tools.ts` 的语义：
 * 1. **WikiLinks 解析**：围栏内不解析、别名/锚点、去重、超长当普通文本；
 * 2. **note_link 四动作**：backlinks（谁指向我）/ outlinks（我指向谁，含悬空）/ link / unlink；
 * 3. **library_search 桌面口径**：子串命中 + 片段 N/M + **明确说不是 BM25**；
 * 4. **file_list / file_read_text**：路径越界必拒、未配置工作区时停用（不放大范围）、大文件拒读。
 */
class LibraryToolsTest {

	private fun setup(workspace: File? = null): Triple<JsonStore, ToolExecutor, File> {
		val dir = Files.createTempDirectory("lib").toFile()
		val store = JsonStore(dir)
		val ex = ToolExecutor(store, ApprovalPolicy("full")).also { e ->
			LibraryTools(store, workspace).registerAll(e)
			e.setApprovalHandler { ToolExecutor.Decision.ALLOW_ONCE }
		}
		return Triple(store, ex, dir)
	}

	// ---- WikiLinks ----

	@Test
	fun `wiki links parse respects fences and dedups`() {
		val content = """
			正文提到 [[笔记A]] 和 [[笔记A|别名A]]。
			```kotlin
			// [[代码里的不算]]
			```
			还有 ![[嵌入B]] 与 [[笔记C#小节]]。
		""".trimIndent()
		val refs = WikiLinks.parse(content)
		val titles = refs.map { it.title }
		assertEquals(listOf("笔记A", "嵌入B", "笔记C"), titles, "围栏内的不算、按标题去重：$titles")
		// [[笔记A]] 先出现并占住 key，后面的 [[笔记A|别名A]] 被 putIfAbsent 跳过（手机同款：
		// 同一标题只保留首次出现的形态），所以这里 alias 为空是对的
		assertEquals("", refs[0].alias)
		assertEquals("小节", refs[2].anchor)
	}

	@Test
	fun `wiki links remove strips every variant`() {
		val content = "a [[X]] b [[X|别名]] c ![[X]] d [[Y]]"
		val out = WikiLinks.remove(content, "X")
		assertFalse(out.contains("[[X]]"), out)
		assertFalse(out.contains("[[X|别名]]"), out)
		assertFalse(out.contains("![[X]]"), out)
		assertTrue(out.contains("[[Y]]"), "别的链接不许动：$out")
	}

	@Test
	fun `unclosed fence swallows following links`() {
		// 未闭合围栏：后面全部不解析（手机同款：宁可漏，不可把代码当链接）
		val content = "```\n[[未闭合]]\n后面的 [[也算了]]"
		assertEquals(emptyList(), WikiLinks.parse(content))
	}

	// ---- note_link ----

	@Test
	fun `note link backlinks and outlinks`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		val a = store.upsert("notes", JSONObject().put("title", "笔记A").put("body", "正文 A，指向 [[笔记B]] 和 [[尚不存在]]"))
		val b = store.upsert("notes", JSONObject().put("title", "笔记B").put("body", "正文 B"))
		val aId = a.getString("id")
		val bId = b.getString("id")

		val outA = ex.execute("note_link", JSONObject().put("id", aId).put("action", "outlinks")).content
		assertTrue(outA.contains("《笔记B》（编号 $bId）"), outA)
		assertTrue(outA.contains("[[尚不存在]]（目标笔记还不存在）"), outA)

		val backB = ex.execute("note_link", JSONObject().put("id", bId).put("action", "backlinks")).content
		assertTrue(backB.contains("《笔记A》（编号 $aId）"), backB)

		// C 没有反链
		val c = store.upsert("notes", JSONObject().put("title", "孤立").put("body", "x"))
		val backC = ex.execute("note_link", JSONObject().put("id", c.getString("id")).put("action", "backlinks")).content
		assertTrue(backC.contains("还没有反链"), backC)
	}

	@Test
	fun `note link add and remove`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		val n = store.upsert("notes", JSONObject().put("title", "源笔记").put("body", "正文"))
		val id = n.getString("id")

		val added = ex.execute("note_link", JSONObject().put("id", id).put("action", "link").put("target", "目标笔记"))
		assertTrue(added.ok, added.content)
		assertTrue(added.content.contains("[[目标笔记]]"), added.content)
		assertTrue(added.content.contains("暂不存在"), "目标不存在要说明：${added.content}")
		assertTrue(store.live("notes").first().getString("body").contains("[[目标笔记]]"), "链接必须真写进正文")

		// 重复加 → 提示已存在
		val again = ex.execute("note_link", JSONObject().put("id", id).put("action", "link").put("target", "目标笔记"))
		assertTrue(again.content.contains("已有指向"), again.content)

		val removed = ex.execute("note_link", JSONObject().put("id", id).put("action", "unlink").put("target", "目标笔记"))
		assertTrue(removed.ok, removed.content)
		assertFalse(store.live("notes").first().getString("body").contains("[[目标笔记]]"))

		// 不存在的动作 / 笔记
		assertFalse(ex.execute("note_link", JSONObject().put("id", id).put("action", "bogus")).ok)
		assertFalse(ex.execute("note_link", JSONObject().put("id", "nope").put("action", "outlinks")).ok)
	}

	// ---- library_search ----

	@Test
	fun `library search hits with chunk numbers and declares it is not bm25`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		store.upsert("notes", JSONObject().put("title", "学习笔记").put("body", "前面无关内容".repeat(100) + "关键词在这里"))
		store.upsert("notes", JSONObject().put("title", "无关笔记").put("body", "完全不相干"))

		val out = ex.execute("library_search", JSONObject().put("query", "关键词")).content
		assertTrue(out.contains("《学习笔记》"), out)
		assertTrue(out.contains("片段"), "要有片段编号（模型引用用）：$out")
		assertTrue(out.contains("非 BM25"), "必须说明这是桌面端子串检索，不能假装是 BM25：$out")
		assertFalse(out.contains("无关笔记"), "无关笔记不该命中")

		// 零命中
		val none = ex.execute("library_search", JSONObject().put("query", "根本不存在的词")).content
		assertTrue(none.contains("零命中"), none)
	}

	// ---- file tools ----

	@Test
	fun `file tools are disabled without workspace`(): Unit = runBlocking {
		val (_, ex, _) = setup(workspace = null)
		val list = ex.execute("file_list", JSONObject())
		assertFalse(list.ok)
		assertTrue(list.content.contains("未配置工作区根目录"), list.content)
		val read = ex.execute("file_read_text", JSONObject().put("path", "a.txt"))
		assertFalse(read.ok)
		assertTrue(read.content.contains("未配置工作区根目录"), read.content)
	}

	@Test
	fun `file list and read stay inside workspace`(): Unit = runBlocking {
		val ws = Files.createTempDirectory("ws").toFile()
		File(ws, "notes").mkdirs()
		File(ws, "notes/a.md").writeText("hello 内容", Charsets.UTF_8)
		File(ws, "node_modules").mkdirs()
		val outside = Files.createTempDirectory("outside").toFile()
		File(outside, "secret.txt").writeText("机密", Charsets.UTF_8)

		val (_, ex, _) = setup(workspace = ws)

		val list = ex.execute("file_list", JSONObject()).content
		assertTrue(list.contains("[目录] notes/"), list)
		assertFalse(list.contains("node_modules"), "噪声目录不列：$list")

		val read = ex.execute("file_read_text", JSONObject().put("path", "notes/a.md")).content
		assertTrue(read.contains("hello 内容"), read)

		// 越界必拒
		val escape = ex.execute("file_read_text", JSONObject().put("path", "../secret.txt"))
		assertFalse(escape.ok, escape.content)

		val abs = ex.execute("file_read_text", JSONObject().put("path", File(outside, "secret.txt").absolutePath))
		assertFalse(abs.ok, "绝对路径越界必须拒：${abs.content}")

		// 大文件拒读
		File(ws, "big.txt").writeText("x".repeat(LibraryTools.MAX_READ_BYTES + 100), Charsets.UTF_8)
		val big = ex.execute("file_read_text", JSONObject().put("path", "big.txt"))
		assertFalse(big.ok)
		assertTrue(big.content.contains("文件太大"), big.content)

		ws.deleteRecursively()
		outside.deleteRecursively()
	}
}
