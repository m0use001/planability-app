package io.github.m0use001.planability.desktop.core.tools

import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

/**
 * 第十二批（手机对齐）：读文档面 `file_read_document`——桌面零依赖版。
 *
 * 手机端用 POI 读 docx/xlsx/pptx；桌面端不引 POI，用 java.util.zip 直接解 OOXML
 * （三种格式都是 zip + XML）提取文本：
 * - docx → `word/document.xml` 的 `<w:t>`（按 `<w:p>` 分段）
 * - xlsx → `xl/sharedStrings.xml` 的共享串 + 每个 sheet 的 `<c>`（内联串 `<is>` / 引用 s=idx）
 * - pptx → `ppt/slides/slide*.xml` 的 `<a:t>`（按页分组）
 *
 * XML 转义反转：`&amp; &lt; &gt; &quot; &apos;` + 数字字符引用。
 *
 * ## 判据（手机端踩坑换来的）
 * - **上限与分页**：大文档不能整个塞给模型——超过 maxKB 截断并给 offset 续读；
 * - **文件不存在/不是 OOXML**：给可读原因，不给空串（[FAIL] 永不打头之外的失败前缀问题，
 *   本仓已三次栽在结果标记上，这里统一用 `[FAIL] ` 打头）。
 */
class DocumentReadTools(private val exportDir: File) {

	companion object {
		private const val DEFAULT_MAX_KB = 12

		/** XML 转义反转（含数字字符引用）。 */
		fun xmlUnescape(s: String): String {
			if (!s.contains('&')) return s
			val sb = StringBuilder(s.length)
			var i = 0
			while (i < s.length) {
				val c = s[i]
				if (c != '&') { sb.append(c); i++; continue }
				val semi = s.indexOf(';', i)
				if (semi < 0 || semi - i > 10) { sb.append('&'); i++; continue }
				when (val ent = s.substring(i + 1, semi)) {
					"amp" -> sb.append('&')
					"lt" -> sb.append('<')
					"gt" -> sb.append('>')
					"quot" -> sb.append('"')
					"apos" -> sb.append('\'')
					else -> {
						val num = if (ent.startsWith("#x") || ent.startsWith("#X")) ent.substring(2).toIntOrNull(16)
							else ent.removePrefix("#").toIntOrNull()
						if (num != null && num in 1..0x10FFFF) sb.appendCodePoint(num) else sb.append("&#").append(ent).append(';')
					}
				}
				i = semi + 1
			}
			return sb.toString()
		}

		/**
		 * 应用内预览入口（第十二批）：docx/xlsx/pptx → 抽取文本，与 `file_read_document`
		 * 同一解析（单一真源，桌面文件库右板预览用）。非 office 或解析失败返回 null。
		 */
		fun officeText(file: File): String? {
			val ext = file.extension.lowercase()
			if (ext !in setOf("docx", "xlsx", "pptx")) return null
			return runCatching {
				java.util.zip.ZipFile(file).use { z ->
					when (ext) {
						"docx" -> readDocx(z, DEFAULT_MAX_KB)
						"xlsx" -> readXlsx(z, DEFAULT_MAX_KB)
						else -> readPptx(z, DEFAULT_MAX_KB)
					}
				}
			}.getOrNull()?.let { (text, err) -> if (err) null else text }
		}

		/** 提取 XML 里某个标签的文本序列（朴素解析：OOXML 的目标标签不带子嵌套文本）。 */
		fun textsOf(xml: String, tag: String): List<String> {
			val out = mutableListOf<String>()
			var idx = 0
			val open = "<$tag"
			while (true) {
				val start = xml.indexOf(open, idx)
				if (start < 0) break
				// 标签可能是 <t> 或 <t ...>；取 > 后到 </t>
				val gt = xml.indexOf('>', start)
				if (gt < 0) break
				val close = xml.indexOf("</$tag>", gt)
				if (close < 0) break
				val selfClosed = xml[gt - 1] == '/'
				if (!selfClosed) {
					val body = xml.substring(gt + 1, close)
					if (body.isNotEmpty()) out += xmlUnescape(body)
				}
				idx = close + tag.length + 3
			}
			return out
		}

		// ---------------- docx ----------------

		fun readDocx(z: ZipFile, maxKB: Int): Pair<String, Boolean> {
			val e = z.getEntry("word/document.xml") ?: return "没有 word/document.xml（不是 docx？）" to true
			val xml = z.getInputStream(e).readBytes().toString(Charsets.UTF_8)
			// 按 <w:p 分段（简化：段内所有 <w:t> 连起来）
			val paras = mutableListOf<String>()
			var idx = 0
			while (true) {
				val start = xml.indexOf("<w:p ", idx).let { if (it < 0) xml.indexOf("<w:p>", idx) else it }
				if (start < 0) break
				val end = xml.indexOf("</w:p>", start)
				if (end < 0) break
				val seg = xml.substring(start, end)
				val text = textsOf(seg, "w:t").joinToString("")
				if (text.isNotBlank()) paras += text
				idx = end + 6
			}
			return paras.joinToString("\n") to false
		}

		// ---------------- xlsx ----------------

		fun readXlsx(z: ZipFile, maxKB: Int): Pair<String, Boolean> {
			// 共享字符串表
			val shared = mutableListOf<String>()
			z.getEntry("xl/sharedStrings.xml")?.let { e ->
				val xml = z.getInputStream(e).readBytes().toString(Charsets.UTF_8)
				// 每个 <si> 里可能多个 <t>
				var idx = 0
				while (true) {
					val start = xml.indexOf("<si>", idx)
					if (start < 0) break
					val end = xml.indexOf("</si>", start)
					if (end < 0) break
					shared += textsOf(xml.substring(start, end), "t").joinToString("")
					idx = end + 5
				}
			}
			val lines = mutableListOf<String>()
			// 每个 sheet：按 <row 分行，<c t="s"><v>idx</v></c> 引共享串，<c t="inlineStr"><is><t>..</t></is> 内联
			val sheetEntries = z.entries().asSequence()
				.map { it.name }
				.filter { it.matches(Regex("xl/worksheets/sheet\\d+\\.xml")) }
				.sorted()
				.toList()
			for ((si, name) in sheetEntries.withIndex()) {
				val xml = z.getInputStream(z.getEntry(name)).readBytes().toString(Charsets.UTF_8)
				if (si > 0) lines += ""
				lines += "--- sheet${si + 1} ---"
				var ridx = 0
				while (true) {
					val rs = xml.indexOf("<row ", ridx).let { if (it < 0) xml.indexOf("<row>", ridx) else it }
					if (rs < 0) break
					val re = xml.indexOf("</row>", rs)
					if (re < 0) break
					val row = xml.substring(rs, re)
					val cells = mutableListOf<String>()
					var cidx = 0
					while (true) {
						val cs = row.indexOf("<c ", cidx).let { if (it < 0) row.indexOf("<c>", cidx) else it }
						if (cs < 0) break
						val ce = row.indexOf("</c>", cs)
						if (ce < 0) break
						val cell = row.substring(cs, ce)
						val isShared = cell.contains("""t="s"""")
						val isInline = cell.contains("t=\"inlineStr\"") || cell.contains("<is>")
						when {
							isShared -> {
								val v = textsOf(cell, "v").firstOrNull()?.trim()?.toIntOrNull()
								cells += if (v != null && v in shared.indices) shared[v] else ""
							}
							isInline -> cells += textsOf(cell, "t").joinToString("")
							else -> cells += textsOf(cell, "v").joinToString("")
						}
						cidx = ce + 4
					}
					if (cells.any { it.isNotBlank() }) lines += cells.joinToString("\t")
					ridx = re + 6
				}
			}
			return lines.joinToString("\n") to false
		}

		// ---------------- pptx ----------------

		fun readPptx(z: ZipFile, maxKB: Int): Pair<String, Boolean> {
			val slides = z.entries().asSequence()
				.map { it.name }
				.filter { it.matches(Regex("ppt/slides/slide\\d+\\.xml")) }
				.sortedBy { Regex("\\d+").find(it)!!.value.toInt() }
				.toList()
			val out = mutableListOf<String>()
			slides.forEachIndexed { i, name ->
				val xml = z.getInputStream(z.getEntry(name)).readBytes().toString(Charsets.UTF_8)
				val texts = textsOf(xml, "a:t").filter { it.isNotBlank() }
				out += "--- 页 ${i + 1} ---"
				out += if (texts.isEmpty()) "（无文本）" else texts.joinToString("\n")
			}
			return out.joinToString("\n") to false
		}
	}

	fun registerAll(ex: ToolExecutor) {
		ex.register("file_read_document") { args, _ ->
			val name = args.optString("name").trim().ifBlank { args.optString("path").trim() }
			if (name.isBlank()) return@register "[FAIL] 缺 name（要读的文件名，如 exports/报告.docx）"
			if (name.contains("..")) return@register "[FAIL] 路径不合法（.. 拒绝）"
			// 只允许 exports/ 相对名——读面与写面对齐，不给任意文件读（任意路径读走 fs_read_text + 工作区 confine）
			val rel = name.removePrefix("exports/").trim()
			if (DocumentTools.isSafeName(rel) == false) return@register "[FAIL] 文件名不合法"
			val f = File(exportDir, rel)
			if (!f.isFile) return@register "[FAIL] 文件不存在：$name（先用 file_list 看有哪些导出）"

			val maxKB = args.optInt("maxKB", DEFAULT_MAX_KB).coerceIn(1, 128)
			val offset = args.optInt("offset", 0).coerceIn(0, Int.MAX_VALUE)
			val ext = rel.substringAfterLast('.', "").lowercase()
			if (ext !in setOf("docx", "xlsx", "pptx")) {
				// 非二进制文档直接按文本读
				val text = runCatching { f.readText(Charsets.UTF_8) }.getOrElse {
					return@register "[FAIL] 不是可读的文本文档（.$ext）"
				}
				return@register paginate("「$rel」", text, offset)
			}

			val zip = try {
				ZipFile(f)
			} catch (e: Exception) {
				return@register "[FAIL] 不是合法的 OOXML（zip 打不开）：${e.message}"
			}
			val (text, err) = zip.use { z ->
				when (ext) {
					"docx" -> readDocx(z, maxKB)
					"xlsx" -> readXlsx(z, maxKB)
					else -> readPptx(z, maxKB)
				}
			}
			if (err) return@register "[FAIL] 读 $rel 失败：$text"
			paginate("「$rel」", text, offset)
		}
	}

	/** 大文档分页：超 maxKB 截断并给 offset 续读（手机口径）。 */
	private fun paginate(title: String, text: String, offset: Int): String {
		val limit = 12 * 1024
		if (text.length <= limit && offset == 0) return "$title 内容：\n$text"
		val from = (offset * limit).coerceAtMost(text.length)
		if (from >= text.length) return "[FAIL] offset=$offset 已超内容长度（共 ${text.length} 字，每页 $limit）"
		val to = (from + limit).coerceAtMost(text.length)
		val head = if (offset == 0) "$title 内容（共 ${text.length} 字，每页 $limit）：\n" else "$title 第 ${offset + 1} 页：\n"
		val tail = if (to < text.length) "\n…未完，续读传 offset=${offset + 1}" else ""
		return head + text.substring(from, to) + tail
	}
}
