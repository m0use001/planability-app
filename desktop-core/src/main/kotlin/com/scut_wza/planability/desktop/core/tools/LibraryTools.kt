package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONObject
import java.io.File

/**
 * 第七批（手机对齐）：`library_search` `note_link`，以及工作区文件面 `file_list` `file_read_text`。
 *
 * ## 为什么没有 kb_ask / pending_*
 * - **`kb_ask`**（手机 RAG 多轮召回 + 覆盖度拒答）依赖 `RagIndex`（BM25 分块索引）。桌面端没有
 *   这个索引层，硬做只能给个假覆盖度——**宁可先不做，也不给一个会撒谎的「本地没有」**；
 * - **`pending_*`**（助理中枢草稿流）的数据来源是手机的信息提取（抓群消息）。桌面端没有抓取源，
 *   做了就是永远空的草稿箱。等真有来源再补。
 *
 * ## `library_search` 的桌面口径（与手机的差异，必须说清）
 * 手机端走 BM25 分块检索；桌面端最小版按**笔记正文子串命中 + 分块片段**返回，并在回话里说明
 * 这是「桌面端子串检索」——不假装是 BM25。片段编号（片段 N/M）与手机同形，模型引用的方式不变。
 */
class LibraryTools(
	private val store: JsonStore,
	/** 工作区根（file_list / file_read_text 用）；null = 未配置，文件工具停用（不放大范围）。 */
	private val workspace: File? = null,
) {
	companion object {
		const val MAX_READ_BYTES = 256 * 1024
		const val MAX_LIST_ENTRIES = 500
		const val CHUNK_CHARS = 800
	}

	/** 工作区内的路径约束（与 [KernelServer.confine] 同一判定：Path.startsWith 段级比较）。 */
	private fun confine(rel: String): File? {
		val root = workspace?.canonicalFile ?: return null
		if (!root.isDirectory) return null
		val cleaned = rel.trim().replace('\\', '/').removePrefix("/")
		if (cleaned.contains('\u0000')) return null
		val cand = File(cleaned)
		val abs = (if (cand.isAbsolute) cand else File(root, cleaned)).canonicalFile
		return if (abs.toPath().startsWith(root.toPath())) abs else null
	}

	fun registerAll(ex: ToolExecutor) {
		// ---------------- library_search（桌面口径：子串 + 分块片段） ----------------
		ex.register("library_search") { args, _ ->
			val q = args.optString("query").trim()
			if (q.isEmpty()) return@register "[FAIL] 检索词为空"
			val limit = args.optInt("limit", 5).coerceIn(1, 12)
			val needle = q.lowercase()

			data class Hit(val noteId: String, val title: String, val chunkIndex: Int, val chunkTotal: Int, val snippet: String)
			val hits = mutableListOf<Hit>()

			for (n in store.live("notes")) {
				val body = n.optString("body")
				val title = n.optString("title")
				if (!(title + "\n" + body).lowercase().contains(needle)) continue
				// 分块：按 CHUNK_CHARS 切，取命中所在块（片段 N/M 与手机同形）
				val chunks = if (body.isEmpty()) listOf("") else body.chunked(CHUNK_CHARS)
				val idx = chunks.indexOfFirst { it.lowercase().contains(needle) }.coerceAtLeast(0)
				val chunk = chunks.getOrElse(idx) { body.take(CHUNK_CHARS) }
				hits += Hit(
					noteId = n.optString("id"),
					title = title.ifEmpty { "（无标题）" },
					chunkIndex = idx,
					chunkTotal = chunks.size,
					snippet = chunk.take(400),
				)
				if (hits.size >= limit) break
			}

			if (hits.isEmpty()) {
				return@register "全库没有相关内容（桌面端子串检索零命中；可换更短关键词，或用 note_search 查标题）"
			}
			"命中 ${hits.size} 段（桌面端子串检索，非 BM25）；noteId 可用于 note_read 读全文：\n\n" +
				hits.joinToString("\n\n") { h ->
					"noteId=${h.noteId} 《${h.title}》[片段${h.chunkIndex + 1}/${h.chunkTotal}]\n${h.snippet}"
				}
		}

		// ---------------- note_link（backlinks / outlinks / link / unlink） ----------------
		ex.register("note_link") { args, _ ->
			val id = args.optString("id")
			val note = store.live("notes").firstOrNull { it.optString("id") == id }
				?: return@register "[FAIL] 笔记 id=$id 不存在"
			val title = note.optString("title")
			val content = note.optString("body")
			val allNotes = store.live("notes")

			when (args.optString("action").trim().lowercase()) {
				"backlinks" -> {
					// 反链：谁的正文里 [[ 指向本篇标题 ]]
					val src = allNotes.filter { other ->
						other.optString("id") != id &&
							WikiLinks.parse(other.optString("body"))
								.any { it.title.equals(title, ignoreCase = true) }
					}
					if (src.isEmpty()) {
						"《$title》还没有反链（没有笔记用 [[链接]] 指向它）"
					} else {
						"指向《$title》的笔记（${src.size} 条）：\n" +
							src.joinToString("\n") { "《${it.optString("title")}》（编号 ${it.optString("id")}）" }
					}
				}

				"outlinks" -> {
					val refs = WikiLinks.parse(content)
					val lines = mutableListOf<String>()
					for (r in refs) {
						val target = allNotes.firstOrNull { it.optString("title").equals(r.title, ignoreCase = true) }
						if (target != null) {
							lines += "《${target.optString("title")}》（编号 ${target.optString("id")}）"
						} else {
							lines += "[[${r.title}]]（目标笔记还不存在）"
						}
					}
					if (lines.isEmpty()) {
						"《$title》正文里没有 [[链接]]"
					} else {
						"《$title》的出链：\n" + lines.joinToString("\n")
					}
				}

				"link" -> {
					val target = WikiLinks.normalize(args.optString("target"))
					if (target.isEmpty()) return@register "[FAIL] target（目标标题）为空"
					if (WikiLinks.parse(content).any { it.title.equals(target, ignoreCase = true) }) {
						return@register "《$title》已有指向「$target」的链接"
					}
					val merged = JSONObject(note.toString())
						.put("body", content.trimEnd() + "\n\n[[" + target + "]]")
					store.upsert("notes", merged)
					val exists = allNotes.any { it.optString("title").equals(target, ignoreCase = true) }
					"已在《$title》末尾加链接 [[$target]]" +
						if (exists) "" else "（目标笔记暂不存在，标题建好后会自动接上）"
				}

				"unlink" -> {
					val target = WikiLinks.normalize(args.optString("target"))
					if (target.isEmpty()) return@register "[FAIL] target（目标标题）为空"
					val after = WikiLinks.remove(content, target)
					if (after == content) return@register "《$title》里没有指向「$target」的链接"
					store.upsert("notes", JSONObject(note.toString()).put("body", after))
					"已从《$title》删除指向「$target」的链接"
				}

				else -> "[FAIL] action 只能是 backlinks / outlinks / link / unlink"
			}
		}

		// ---------------- file_list ----------------
		ex.register("file_list") { args, _ ->
			if (workspace == null) {
				return@register "[FAIL] 未配置工作区根目录，文件工具已停用。请先在设置里指定一个目录。"
			}
			val rel = args.optString("path").ifBlank { "." }
			val dir = confine(rel)
				?: return@register "[FAIL] 路径不在工作区内或不存在：$rel"
			if (!dir.isDirectory) return@register "[FAIL] 不是目录：$rel"

			val skipDirs = setOf(
				"node_modules", ".git", "dist", "out", "build", ".next", ".cache",
				"coverage", ".venv", "__pycache__",
			)
			val entries = (dir.listFiles() ?: emptyArray())
				.filter { it.name !in skipDirs }
				.sortedWith(compareBy({ if (it.isDirectory) 0 else 1 }, { it.name.lowercase() }))
				.take(MAX_LIST_ENTRIES)

			if (entries.isEmpty()) return@register "（目录为空）"
			val root = workspace.canonicalFile.toPath()
			entries.joinToString("\n") { f ->
				val relPath = root.relativize(f.toPath()).toString().replace('\\', '/')
				if (f.isDirectory) "[目录] $relPath/" else "[文件] $relPath (${f.length()} 字节)"
			}
		}

		// ---------------- file_read_text ----------------
		ex.register("file_read_text") { args, _ ->
			if (workspace == null) {
				return@register "[FAIL] 未配置工作区根目录，文件工具已停用。请先在设置里指定一个目录。"
			}
			val rel = args.optString("path").trim()
			if (rel.isEmpty()) return@register "[FAIL] 缺 path"
			val f = confine(rel) ?: return@register "[FAIL] 路径不在工作区内或不存在：$rel"
			if (!f.isFile) return@register "[FAIL] 不是文件：$rel"
			if (f.length() > MAX_READ_BYTES) {
				return@register "[FAIL] 文件太大（${f.length()} 字节 > $MAX_READ_BYTES）。请先用 file_list 确认，或说明要读的范围。"
			}
			val text = try {
				f.readText(Charsets.UTF_8)
			} catch (e: Exception) {
				return@register "[FAIL] 读取失败（可能是二进制文件）：${e.message ?: ""}"
			}
			// 分页（与 web_fetch 同口径：模型据此续读）
			val page = io.github.m0use001.planability.shared.TextWindows.page(
				text, args.optInt("offset", 0), args.optInt("limit", io.github.m0use001.planability.shared.TextWindows.DEFAULT_LIMIT),
			)
			page.render(rel)
		}
	}
}
