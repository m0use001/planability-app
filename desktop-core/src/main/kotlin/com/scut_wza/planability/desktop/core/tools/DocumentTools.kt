package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.shared.DocModel
import io.github.m0use001.planability.shared.OfficeWriter
import io.github.m0use001.planability.shared.PptxWriter
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

/**
 * 第十一批（手机对齐）：文档导出面 `file_export_document` `file_build_deck`。
 *
 * **复用 shared 的手写 OOXML 写器**（`OfficeWriter.writeDocx/writeXlsx`、`PptxWriter.write`）——
 * 桌面端不需要 POI 之类的第三方库就能产出真 docx/xlsx/pptx，这是 shared 早就准备好的纯 JVM 逻辑。
 *
 * ## 从手机端继承的三条硬约束
 * 1. **`.pptx` 必须走 file_build_deck**：模型很爱拿 file_export_document 顶着做 pptx，
 *    而它的内容格式是「每行一段」，写出来的 .pptx 是打不开的假货——用户拿到文件才发现，
 *    比当场报错糟糕得多。所以这里明确拒并指路。
 * 2. **写后回读闸**：文件非空 ≠ 内容对。docx/xlsx 生成后用 zip 结构 + 正文抽样读回来，
 *    读不到字/结构坏了 = 假成功 → 删掉空壳并报失败，不让用户拿走打不开的文件。
 *    （手机用 POI 读回；桌面端用 `java.util.zip` 直接验 OOXML 结构 + 关键文本，零依赖。）
 * 3. **文件名不许带路径**：导出目标是固定的 exports 目录，文件名里的 `/`、`\`、`..` 一律拒。
 */
class DocumentTools(private val exportDir: File) {

	companion object {
		/** 纯文本扩展名（照写，不报「不支持的格式」）。 */
		private val TEXT_EXT = setOf(
			"md", "txt", "htm", "html", "json", "xml", "yaml", "yml", "ics", "svg", "csv", "log",
		)

		/** 文件名合法性：不许带路径分隔符 / 上跳。 */
		fun isSafeName(name: String): Boolean =
			name.isNotBlank() && !name.contains('/') && !name.contains('\\') && !name.contains("..")
	}

	private fun extOf(name: String): String = name.substringAfterLast('.', "").lowercase()

	/** 写后回读：OOXML 必须是合法 zip 且含目标正文；返回 null = 通过，否则给原因。internal：file_edit_* 改写后复用同一道验证。 */
	internal fun verifyOoxml(file: File, expectText: String): String? {
		if (!file.isFile || file.length() == 0L) return "文件为空"
		val zip = try {
			ZipFile(file)
		} catch (e: Exception) {
			return "不是合法的 OOXML（zip 打不开）：${e.message}"
		}
		return zip.use { z ->
			val hasContentTypes = z.getEntry("[Content_Types].xml") != null
			if (!hasContentTypes) return@use "缺 [Content_Types].xml（结构不完整）"
			// 抽样正文：把目标里所有 xml 拼起来，检查关键片段是否真的写进去了
			val all = StringBuilder()
			z.entries().asSequence().filter { it.name.endsWith(".xml") }.take(20).forEach { e ->
				runCatching { z.getInputStream(e).readBytes().toString(Charsets.UTF_8) }
					.getOrNull()?.let { all.append(it) }
			}
			// 探针取**最小连续片段**（按非字母数字切分）：OOXML 正文分段/分单元格存储，
			// 段与段之间夹标签，把整段文字拼成一条长串去 contains 必然失败——那是判据错，不是写器错。
			val probes = Regex("""[\p{L}\p{N}]{2,}""").findAll(expectText)
				.map { it.value.take(8) }
				.distinct()
				.take(12)
				.toList()
			val hit = probes.count { all.contains(it) }
			when {
				probes.isEmpty() -> null
				hit == 0 -> "写入了但正文抽样读不到（试了 ${probes.size} 段，全未命中；首个期望「${probes.first()}」）"
				else -> null
			}
		}
	}

	fun registerAll(ex: ToolExecutor) {
		// ---------------- file_export_document ----------------
		ex.register("file_export_document") { args, _ ->
			val filename = args.optString("filename").trim()
			val content = args.optString("content")
			if (!isSafeName(filename)) return@register "[FAIL] 文件名不合法（不能带路径或 ..）"
			if (content.isEmpty()) return@register "[FAIL] 文件名或内容为空"

			val ext = extOf(filename)
			exportDir.mkdirs()
			val out = File(exportDir, filename)

			when (ext) {
				"pptx" -> return@register "[FAIL] 本工具只生成 .docx / .xlsx / .csv 与纯文本，不做幻灯片。" +
					"要生成 PPT 请改用 file_build_deck：filename 以 .pptx 结尾，slides 传结构化 JSON 数组（layout/title/blocks）。"
				"docx" -> OfficeWriter.writeDocx(out, content)
				"xlsx" -> OfficeWriter.writeXlsx(out, content)
				"csv" -> out.writeText(content, Charsets.UTF_8)
				else -> {
					if (ext in TEXT_EXT || ext.isEmpty()) out.writeText(content, Charsets.UTF_8)
					else return@register "[FAIL] 不支持的格式：.$ext。可生成 .docx / .xlsx / .csv，以及任意纯文本扩展名" +
						"（.md / .txt / .htm / .html / .json / .xml / .yaml / .ics / .svg …）"
				}
			}

			if (!out.isFile || out.length() == 0L) return@register "[FAIL] 导出失败"
			// 写后回读闸（docx/xlsx）：结构 + 正文抽样
			if (ext == "docx" || ext == "xlsx") {
				val why = verifyOoxml(out, content)
				if (why != null) {
					out.delete()
					return@register "[FAIL] 生成失败：$filename 写入后回读校验没通过（$why）。已删除空壳文件，" +
						"请重试；若反复失败改用纯文本导出（.md/.txt）"
				}
			}
			"已导出 exports/$filename（${content.length} 字 / ${FsTools.humanSize(out.length())}），可在文件页查看或分享"
		}

		// ---------------- file_build_deck ----------------
		ex.register("file_build_deck") { args, _ ->
			val filename = args.optString("filename").trim()
			if (filename.isEmpty()) return@register "[FAIL] 文件名不能为空"
			if (!isSafeName(filename)) return@register "[FAIL] 文件名不能带路径"
			if (!filename.endsWith(".pptx", ignoreCase = true)) return@register "[FAIL] 演示文稿文件必须以 .pptx 结尾"

			val raw = args.optString("slides")
			if (raw.isBlank()) return@register "[FAIL] slides 不能为空"
			val arr = runCatching { JSONArray(raw) }.getOrNull()
				?: return@register "[FAIL] slides 必须是 JSON 数组字符串。正确形如" +
				"[{\"title\":\"封面\",\"layout\":\"title\"},{\"title\":\"第一部分\",\"blocks\":[{\"type\":\"bullets\",\"items\":[\"要点\"]}]}]"

			val themeObj = args.optJSONObject("theme")
				?: runCatching { JSONObject(args.optString("theme")) }.getOrNull()
			val deck = DocModel.deckFromJson(
				args.optString("title").ifBlank { filename.removeSuffix(".pptx") },
				DocModel.themeFromJson(themeObj),
				arr,
			)
			if (deck.slides.isEmpty()) return@register "[FAIL] slides 解析后没有任何页面，请检查 JSON 结构"

			exportDir.mkdirs()
			val out = File(exportDir, filename)
			val report = try {
				PptxWriter.write(out, deck)
			} catch (e: Exception) {
				return@register "[FAIL] 生成失败：${e.message ?: e.javaClass.simpleName}"
			}
			if (!out.isFile || out.length() == 0L) return@register "[FAIL] 写入失败"
			val why = verifyOoxml(out, deck.title)
			if (why != null) {
				out.delete()
				return@register "[FAIL] 生成失败：$filename 回读校验没通过（$why）。已删除空壳文件"
			}
			"已生成演示文稿 exports/$filename（${deck.slides.size} 页 / ${FsTools.humanSize(out.length())}）" +
				if (report.pictures > 0) "，含 ${report.pictures} 张图" else ""
		}
	}
}
