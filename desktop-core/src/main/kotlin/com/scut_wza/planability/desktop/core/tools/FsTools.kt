package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.shared.TextWindows
import org.json.JSONObject
import java.io.File

/**
 * 第八批（手机对齐）：真实文件面 `fs_list` `fs_read_text` `fs_search`
 * `fs_write_text` `fs_mkdir` `fs_move` `fs_delete`。
 *
 * 逐条对齐手机 `ai/ptl/FsShellTools.kt` 的语义，只把「Android 的 FsGuard」换成本平台的等价闸：
 *
 * | 手机 FsGuard | 桌面等价 |
 * |---|---|
 * | 根 = 外部存储目录 | 根 = **用户设置的工作区根**（未配置则全部停用，不放大范围） |
 * | Android/data、Android/obb 恒拒 | **Windows 系统目录恒拒**（Windows、Program Files、Users\*\AppData、System32 等） |
 * | canonical 逃逸拒绝 | `canonicalPath` + `Path.startsWith` 段级比较（`workspaceX` 兄弟目录也拒） |
 *
 * 行为对齐点（这些不是细节，是手机端踩过的坑）：
 * - `fs_write_text` 默认**不覆盖**（要 overwrite=true），>2MB 拒写；
 * - `fs_move` **不覆盖目标**（提示先删或改名）；
 * - `fs_delete` 目录非空要 `recursive=true`，且提示「不可撤销」；
 * - 大文件按 `maxKB` 读一段后走分页窗口（保证不 OOM），并注明窗口基于前 N KB；
 * - 二进制扩展名不给按文本读（指路文档/图片工具）。
 */
class FsTools(private val workspace: File?) {

	companion object {
		/** 恒拒的系统目录（小写前缀）。这些不是"用户的文件"，写删一次就是系统损坏。 */
		private val DENY_PREFIXES = listOf(
			"c:/windows", "c:/program files", "c:/program files (x86)",
			"c:/programdata", "c:/recycle.bin", "c:/system volume information",
			"c:/recovery", "c:/boot", "c:/perflogs",
		)

		/** 用户目录下的敏感子目录（凭据/浏览器数据）。 */
		private val DENY_USER_PARTS = listOf(
			"appdata/local/microsoft/credentials",
			"appdata/roaming/microsoft/credentials",
			"appdata/local/google/chrome/user data",
			"appdata/roaming/mozilla/firefox/profiles",
			"appdata/local/microsoft/edge/user data",
		)

		private val BINARY_EXT = setOf(
			"png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "pdf", "zip", "rar", "7z",
			"gz", "mp3", "mp4", "mov", "avi", "mkv", "docx", "xlsx", "pptx", "doc", "xls",
			"ppt", "so", "dll", "exe", "bin", "db", "class", "jar", "onnx", "apk",
		)

		fun isBinary(name: String): Boolean {
			val ext = name.substringAfterLast('.', "").lowercase()
			return ext in BINARY_EXT
		}

		fun humanSize(bytes: Long): String = when {
			bytes < 1024 -> "$bytes B"
			bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / 1024.0)
			else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
		}
	}

	private fun denyMessage(path: String): String? {
		val p = path.replace('\\', '/').lowercase()
		DENY_PREFIXES.firstOrNull { p.startsWith(it) }?.let {
			return "[FAIL] 拒绝访问系统目录：$it（不是用户文件，写删会造成系统损坏）"
		}
		DENY_USER_PARTS.firstOrNull { p.contains(it) }?.let {
			return "[FAIL] 拒绝访问凭据/浏览器数据目录：$it"
		}
		return null
	}

	/** 解析 + 约束；返回 null 表示被拒（reason 里是给模型看的话）。 */
	private fun resolve(rel: String): Pair<File?, String?> {
		val root = workspace?.canonicalFile
			?: return null to "[FAIL] 未配置工作区根目录，文件工具已停用。请先在设置里指定一个目录。"
		if (!root.isDirectory) {
			return null to "[FAIL] 工作区根目录不存在：${root.absolutePath}"
		}
		val raw = rel.trim()
		if (raw.isEmpty()) return null to "[FAIL] 缺 path"
		if (raw.contains('\u0000')) return null to "[FAIL] 路径含非法字符"
		denyMessage(raw)?.let { return null to it }

		val cand = File(raw)
		val abs = (if (cand.isAbsolute) cand else File(root, raw)).canonicalFile
		denyMessage(abs.path)?.let { return null to it }
		// 段级比较：workspaceX 这类前缀相似的兄弟目录必须判越界
		if (!abs.toPath().startsWith(root.toPath())) {
			return null to "[FAIL] 路径不在工作区内：$raw"
		}
		return abs to null
	}

	fun registerAll(ex: ToolExecutor) {
		ex.register("fs_list") { args, _ ->
			val (dir, err) = resolve(args.optString("path").ifBlank { "." })
			if (err != null) return@register err
			if (!dir!!.isDirectory) return@register "[FAIL] 不是目录：${dir.name}"
			val showHidden = args.optBoolean("showHidden", false)
			val kids = (dir.listFiles() ?: emptyArray())
				.filter { showHidden || !it.name.startsWith(".") }
				.sortedWith(compareBy({ if (it.isDirectory) 0 else 1 }, { it.name.lowercase() }))
			val shown = kids.take(300)
			val body = shown.joinToString("\n") { f ->
				if (f.isDirectory) "目录  ${f.name}/" else "文件  ${f.name}  ${humanSize(f.length())}"
			}.ifEmpty { "（空目录）" }
			val more = if (kids.size > shown.size) "\n…（还有 ${kids.size - shown.size} 项未列出）" else ""
			"${dir.name}（${kids.size} 项）\n$body$more"
		}

		ex.register("fs_read_text") { args, _ ->
			val (f, err) = resolve(args.optString("path"))
			if (err != null) return@register err
			if (!f!!.isFile) return@register "[FAIL] 不是文件：${f.name}"
			if (isBinary(f.name)) {
				return@register "[FAIL] .${f.extension} 是二进制文件，不能按文本读取（文档请用 file_read_document，图片请用 file_read_image）"
			}
			val capKb = args.optInt("maxKB", 200).coerceIn(1, 512)
			val capBytes = capKb * 1024L
			val raw = try {
				if (f.length() > capBytes) {
					f.inputStream().use { it.readNBytes(capBytes.toInt()) }.toString(Charsets.UTF_8)
				} else {
					f.readText(Charsets.UTF_8)
				}
			} catch (e: Exception) {
				return@register "[FAIL] 读取失败：${e.message ?: ""}"
			}
			val page = TextWindows.page(
				raw,
				args.optInt("offset", 0),
				args.optInt("limit", TextWindows.DEFAULT_LIMIT).coerceAtLeast(4000),
			)
			val note = if (f.length() > capBytes) {
				"\n…（原文件 ${humanSize(f.length())}，本次窗口基于前 ${capKb}KB 内容）"
			} else ""
			page.render(f.name) + note
		}

		ex.register("fs_search") { args, _ ->
			val (rootDir, err) = resolve(args.optString("root").ifBlank { "." })
			if (err != null) return@register err
			val q = args.optString("query").trim().lowercase()
			if (q.isEmpty()) return@register "[FAIL] query 不能为空"
			val lim = args.optInt("limit", 30).coerceIn(1, 100)
			val wsRoot = workspace!!.canonicalFile.toPath()
			val hits = mutableListOf<File>()

			fun walk(d: File, depth: Int) {
				if (hits.size >= lim || depth > 6) return
				val kids = d.listFiles() ?: return
				for (f in kids) {
					if (hits.size >= lim) return
					if (f.name.startsWith(".")) continue
					if (f.name.lowercase().contains(q)) hits += f
					if (f.isDirectory) walk(f, depth + 1)
				}
			}
			walk(rootDir!!, 0)

			if (hits.isEmpty()) {
				"[FAIL] 在 ${rootDir.name} 下没找到文件名含「$q」的文件（深度≤6）"
			} else {
				val body = hits.joinToString("\n") { f ->
					val rel = wsRoot.relativize(f.toPath()).toString().replace('\\', '/')
					rel + if (f.isDirectory) "  （目录）" else "  ${humanSize(f.length())}"
				}
				"找到 ${hits.size} 个（上限 $lim）\n$body"
			}
		}

		ex.register("fs_write_text") { args, _ ->
			val (f, err) = resolve(args.optString("path"))
			if (err != null) return@register err
			val content = args.optString("content")
			if (content.length > 2 * 1024 * 1024) {
				return@register "[FAIL] 内容超过 2MB，拒绝写入（请分段或改用导出）"
			}
			if (f!!.exists() && !args.optBoolean("overwrite", false)) {
				return@register "[FAIL] 目标已存在：${f.name}；要覆盖请传 overwrite=true"
			}
			val parent = f.parentFile
			if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
				return@register "[FAIL] 父目录创建失败：${parent.name}"
			}
			f.writeText(content, Charsets.UTF_8)
			"已写入 ${f.name}（${content.length} 字符 / ${humanSize(f.length())}）"
		}

		ex.register("fs_mkdir") { args, _ ->
			val (d, err) = resolve(args.optString("path"))
			if (err != null) return@register err
			if (d!!.isDirectory) return@register "目录已存在：${d.name}"
			if (!d.mkdirs()) return@register "[FAIL] 创建失败：${d.name}"
			"已创建 ${d.name}"
		}

		ex.register("fs_move") { args, _ ->
			val (from, e1) = resolve(args.optString("from"))
			if (e1 != null) return@register "[FAIL] 源路径：$e1"
			val (to, e2) = resolve(args.optString("to"))
			if (e2 != null) return@register "[FAIL] 目标路径：$e2"
			if (!from!!.exists()) return@register "[FAIL] 源不存在：${from.name}"
			if (to!!.exists()) return@register "[FAIL] 目标已存在：${to.name}（不覆盖；先 fs_delete 或换个名字）"
			to.parentFile?.mkdirs()
			if (!from.renameTo(to)) return@register "[FAIL] 移动失败（跨卷或权限问题）：${from.name}"
			"已移动 ${from.name} → ${to.name}"
		}

		ex.register("fs_delete") { args, _ ->
			val (f, err) = resolve(args.optString("path"))
			if (err != null) return@register err
			if (!f!!.exists()) return@register "[FAIL] 不存在：${f.name}"
			val recursive = args.optBoolean("recursive", false)
			if (f.isDirectory) {
				if (!recursive && (f.listFiles()?.isNotEmpty() == true)) {
					return@register "[FAIL] 目录非空：${f.name}；确认要连内容一起删请传 recursive=true"
				}
				if (!f.deleteRecursively()) return@register "[FAIL] 删除失败：${f.name}"
			} else if (!f.delete()) {
				return@register "[FAIL] 删除失败：${f.name}"
			}
			"已删除 ${f.name}（不可撤销：回收站只覆盖应用内数据，真实文件删了就是删了）"
		}

		// P3 批1（pc-b）：file_read_image 补执行体（Electron file-office-tools.ts 同语义）。
		// 只从文件头读尺寸——绝不整图解码，50MB 的图也不许读崩工具循环；桌面无 OCR，文案如实说。
		ex.register("file_read_image") { args, _ ->
			val (f, err) = resolve(args.optString("path"))
			if (err != null) return@register err
			val rel = args.optString("path").trim()
			if (!f!!.exists()) return@register "[FAIL] 文件不存在或无法访问：$rel"
			if (f.isDirectory) return@register "[FAIL] 这是一个目录，请用 file_list。"
			val buf = f.readBytes()

			val dim = imageDim(buf)
			if (dim == null) {
				return@register "[FAIL] 不是可识别的图片格式（PNG/JPEG/GIF/WEBP）：$rel"
			}
			val kb = String.format("%.1f", f.length() / 1024.0)
			val sizeText = if (dim.first > 0 && dim.second > 0) "${dim.first}×${dim.second}" else "尺寸未解析"
			"$rel\n格式：${dim.third}，尺寸：$sizeText，大小：$kb KB\n" +
				"（PC 端没有 OCR，不提取图片文字；需要图里的文字请用视觉模型或在手机上用 file_read_image）"
		}
	}

	/** 文件头读尺寸（Electron 同算法）：PNG 定长、JPEG 扫 SOF 段、GIF/WEBP 定长。 */
	private fun imageDim(buf: ByteArray): Triple<Int, Int, String>? {
		fun u16be(o: Int) = ((buf[o].toInt() and 0xFF) shl 8) or (buf[o + 1].toInt() and 0xFF)
		fun u16le(o: Int) = (buf[o].toInt() and 0xFF) or ((buf[o + 1].toInt() and 0xFF) shl 8)
		fun u32be(o: Int) = ((buf[o].toLong() and 0xFF) shl 24) or ((buf[o + 1].toLong() and 0xFF) shl 16) or
			((buf[o + 2].toLong() and 0xFF) shl 8) or (buf[o + 3].toLong() and 0xFF)
		return when {
			buf.size > 24 && u16be(0) == 0x8950 && u16be(2) == 0x4e47 ->
				Triple(u32be(16).toInt(), u32be(20).toInt(), "PNG")
			buf.size > 4 && (buf[0].toInt() and 0xFF) == 0xFF && (buf[1].toInt() and 0xFF) == 0xD8 -> {
				// JPEG：扫 marker，0xC0–0xCF 里除 C4/C8/CC 是 SOF
				var i = 2
				var found: Triple<Int, Int, String>? = null
				while (i + 9 < buf.size) {
					if ((buf[i].toInt() and 0xFF) != 0xFF) { i++; continue }
					val marker = buf[i + 1].toInt() and 0xFF
					val len = u16be(i + 2)
					if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
						found = Triple(u16be(i + 7), u16be(i + 5), "JPEG")
						break
					}
					i += 2 + len
				}
				found ?: Triple(0, 0, "JPEG")
			}
			buf.size > 10 && buf.copyOfRange(0, 3).toString(Charsets.US_ASCII) == "GIF" ->
				Triple(u16le(6), u16le(8), "GIF")
			buf.size > 30 && buf.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" &&
				buf.copyOfRange(8, 12).toString(Charsets.US_ASCII) == "WEBP" ->
				Triple(0, 0, "WEBP")
			else -> null
		}
	}
}
