package io.github.m0use001.planability.desktop.core.tools

import org.json.JSONObject
import java.io.File
import java.nio.file.Files

/**
 * 第十三批（手机对齐）：项目文件库六件 `file_library_list/read/write/mkdir/rename/delete`。
 *
 * 手机端的 file_library_* 操作的是「项目资料树」（每个项目绑定一个真实目录树）；
 * 桌面端对应物 = `dataDir/library/<项目名>/` 下的真实文件树，project 缺省 = 全局（目录名 `_global`）。
 *
 * ## 安全
 * - 全部路径 confine 在 library 根下：解析 canonical 后必须 `startsWith(libRoot)`（段级比较，防 `..` 穿越）；
 * - 二进制文件 list 里标「二进制」不标「0 字」（手机 2026-10-28 同款修复）；
 * - read 只读文本（>256KB 拒 / 二进制扩展名拒）；write 默认不覆盖、父目录自动建、>2MB 拒；
 * - delete 非空目录要 recursive=true 且提示不可撤销。
 *
 * ## 隐私口径（手机 2026-11-26 小说会话事故的同款规则）
 * 缺省 list/read 只在「全局 + 显式传 project 的项目」里找，**不跨所有项目盲搜**——
 * 别的项目的文件必须由用户显式点名 project 才可见。
 */
class LibraryFsTools(private val libraryRoot: File) {

	companion object {
		private val BINARY_EXT = setOf(
			"png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "pdf", "zip", "rar", "7z", "tar", "gz",
			"exe", "dll", "so", "apk", "jar", "class", "mp3", "mp4", "wav", "avi", "mov", "doc", "docx",
			"xls", "xlsx", "ppt", "pptx", "db", "sqlite",
		)
		private const val MAX_READ_BYTES = 256 * 1024
		private const val MAX_WRITE_BYTES = 2 * 1024 * 1024

		fun isBinaryName(name: String): Boolean =
			name.substringAfterLast('.', "").lowercase() in BINARY_EXT
	}

	private fun projectDir(project: String): File {
		val p = project.trim().ifBlank { "全局" }
		// 项目名也不能带路径穿越
		val safe = p.replace(Regex("""[\\/]"""), "_").replace("..", "_")
		return File(libraryRoot, if (safe == "全局" || safe.equals("global", true)) "_global" else safe)
	}

	/** confine：解析相对路径的 canonical，必须在 libraryRoot 之下。返回 null = 穿越/非法。 */
	private fun resolve(root: File, rel: String): File? {
		if (rel.isBlank()) return null
		if (rel.contains("..")) return null
		val base = root.canonicalFile
		val target = File(base, rel).canonicalFile
		return if (target.path.startsWith(base.path + File.separator) || target == base) target else null
	}

	private fun treeLines(dir: File, base: File, depth: Int, out: StringBuilder) {
		dir.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name }))?.forEach { f ->
			val indent = "  ".repeat(depth + 1)
			if (f.isDirectory) {
				out.appendLine("$indent${f.name}/ （${f.listFiles()?.size ?: 0} 项）")
				treeLines(f, base, depth + 1, out)
			} else {
				val label = if (isBinaryName(f.name)) "二进制" else "${f.length()} 字"
				out.appendLine("$indent${f.name} · $label")
			}
		}
	}

	fun registerAll(ex: ToolExecutor) {
		// ---------------- file_library_list ----------------
		ex.register("file_library_list") { args, _ ->
			val project = args.optString("project").trim()
			libraryRoot.mkdirs()
			val targets = if (project.isNotEmpty()) {
				// 显式点名项目：项目名要在 projects 集合里存在（或就是 全局）
				listOf(project)
			} else {
				// 缺省只列全局（隐私口径：不跨项目盲列）
				listOf("全局")
			}
			val sb = StringBuilder()
			for (p in targets) {
				val root = projectDir(p)
				root.mkdirs()
				sb.appendLine("【$p】")
				if (!root.exists() || root.listFiles().isNullOrEmpty()) {
					sb.appendLine("  （空）")
				} else {
					treeLines(root, root, 0, sb)
				}
			}
			sb.toString().trim().ifEmpty { "（空）" }
		}

		// ---------------- file_library_read ----------------
		ex.register("file_library_read") { args, _ ->
			val name = args.optString("name").trim()
			if (name.isEmpty()) return@register "[FAIL] 缺 name（file_library_list 里的相对路径）"
			val project = args.optString("project").trim()
			val root = projectDir(project)
			val f = resolve(root, name) ?: return@register "[FAIL] 路径不合法或越出文件库根"
			if (!f.isFile) return@register "[FAIL] 不是文件：$name"
			if (isBinaryName(f.name)) return@register "[FAIL] 二进制文件不按文本读：$name"
			if (f.length() > MAX_READ_BYTES) {
				return@register "[FAIL] 文件过大（${FsTools.humanSize(f.length())} > 256KB），请用 fs_read_text 分页读"
			}
			runCatching { f.readText(Charsets.UTF_8) }.getOrElse {
				return@register "[FAIL] 读取失败（可能不是 UTF-8 文本）：${it.message}"
			}
		}

		// ---------------- file_library_write ----------------
		ex.register("file_library_write") { args, ctx ->
			val name = args.optString("name").trim()
			val content = args.optString("content")
			if (name.isEmpty() || content.isEmpty()) return@register "[FAIL] name 或 content 为空"
			if (content.toByteArray(Charsets.UTF_8).size > MAX_WRITE_BYTES) {
				return@register "[FAIL] 内容超过 2MB，拒写（防模型一口气灌爆文件）"
			}
			val project = args.optString("project").trim()
			val root = projectDir(project)
			val f = resolve(root, name) ?: return@register "[FAIL] 路径不合法或越出文件库根"
			if (f.exists() && !args.optBoolean("overwrite", false)) {
				return@register "[FAIL] 文件已存在：$name（要覆盖传 overwrite=true）"
			}
			f.parentFile?.mkdirs()
			f.writeText(content, Charsets.UTF_8)
			"已写入 $name（${content.length} 字 / ${FsTools.humanSize(f.length())}）" +
				(project.ifBlank { "「全局」" })
		}

		// ---------------- file_library_mkdir ----------------
		ex.register("file_library_mkdir") { args, _ ->
			val name = args.optString("name").trim()
			if (name.isEmpty()) return@register "[FAIL] 缺 name"
			val project = args.optString("project").trim()
			val root = projectDir(project)
			val f = resolve(root, name) ?: return@register "[FAIL] 路径不合法或越出文件库根"
			if (f.exists()) return@register "[FAIL] 已存在：$name"
			f.mkdirs()
			"已创建目录 $name"
		}

		// ---------------- file_library_rename ----------------
		ex.register("file_library_rename") { args, _ ->
			val from = args.optString("from").trim()
			val to = args.optString("to").trim()
			if (from.isEmpty() || to.isEmpty()) return@register "[FAIL] from/to 不能为空"
			val project = args.optString("project").trim()
			val root = projectDir(project)
			val src = resolve(root, from) ?: return@register "[FAIL] 源路径不合法"
			val dst = resolve(root, to) ?: return@register "[FAIL] 目标路径不合法或越出文件库根"
			if (!src.exists()) return@register "[FAIL] 源不存在：$from"
			if (dst.exists()) return@register "[FAIL] 目标已存在：$to（不覆盖）"
			dst.parentFile?.mkdirs()
			if (!src.renameTo(dst)) return@register "[FAIL] 重命名失败（跨盘或被占用）：$from → $to"
			"已重命名：$from → $to"
		}

		// ---------------- file_library_delete ----------------
		ex.register("file_library_delete") { args, _ ->
			val name = args.optString("name").trim()
			if (name.isEmpty()) return@register "[FAIL] 缺 name"
			val recursive = args.optBoolean("recursive", false)
			val project = args.optString("project").trim()
			val root = projectDir(project)
			val f = resolve(root, name) ?: return@register "[FAIL] 路径不合法或越出文件库根"
			if (!f.exists()) return@register "[FAIL] 不存在：$name"
			if (f.isDirectory && f.listFiles()?.isNotEmpty() == true && !recursive) {
				return@register "[FAIL] 目录非空（${f.listFiles()!!.size} 项），删除要传 recursive=true（不可撤销）"
			}
			f.deleteRecursively()
			"已删除 $name" + (if (recursive && f.isDirectory) "（整目录，不可撤销）" else "")
		}
	}
}
