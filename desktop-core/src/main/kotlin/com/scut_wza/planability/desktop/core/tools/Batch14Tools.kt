package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.model.DualSlotProvider
import io.github.m0use001.planability.desktop.core.store.JsonStore
import io.github.m0use001.planability.shared.DocModel
import io.github.m0use001.planability.shared.PptxWriter
import io.github.m0use001.planability.shared.TextWindows
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import java.time.ZoneId
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * 第十四批（手机对齐）：把剩余 34 个缺口中**不依赖壳层宿主/外部设施**的九枚一次补齐。
 *
 * - **file_export**：纯文本导出（办公格式指路专门工具）；
 * - **model_switch**：切换默认模型（kv `model.current`，清单由壳层注入 `modelRegistry`）；
 * - **kb_ask**：知识库问答——桌面轻量版（词面召回 + 覆盖度拒答，不引向量模型，手机上 RagIndex 的下游等价物）；
 * - **ask_expert / deep_plan**：专家委托（壳层注入 `expertRunner`；未接入显式 [FAIL]，fail closed）；
 * - **digest_query**：信息提纯记录查询（只读分页，无产生源也不产假数据）；
 * - **file_edit_document / sheet / deck**：解包 → 改目标 XML → 重打包 → 写后回验，
 *   复用 shared 手写 OOXML 写器（PptxWriter.slideXmlOf）+ java.util.zip，零 office 依赖。
 *
 * ## 与手机端的语义对齐点
 * - edits/slides 的序号与 file_read_document 的 `[P1]`/页号严格同口径（正文非空段才计数）；
 * - kb_ask 证据包带 `[编号]` 引用，覆盖不足明说「知识库里没有」，不许编；
 * - deep_plan 透传 planner 专家（拆解由专家 prompt 承担，壳层 runner 内部管并行）。
 */
class Batch14Tools(
	private val store: JsonStore,
	private val exportDir: File,
	/** 已启用模型清单（壳层注入，缺省空 = 一个都不许切）。 */
	private val modelRegistry: () -> List<String> = { emptyList() },
	/** kb_ask 语义路（P5 可注入；null/未启用 = 纯词面召回并在头里如实标注）。 */
	private val semantic: io.github.m0use001.planability.desktop.core.rag.SemanticKb? = null,
) {

	/** 写后回读闸复用（verifyOoxml 是实例成员；exportDir 同一个，isSafeName 走 companion）。 */
	private val docTools = DocumentTools(exportDir)

	companion object {
		const val TAG = "Batch14Tools"

		private const val MAX_EXPORT_BYTES = 2 * 1024 * 1024

		/** 办公格式不许走纯文本导出（契约写明「办公格式不要用本工具」）。 */
		private val OFFICE_EXT = setOf("docx", "xlsx", "pptx")

		/** ask_expert 白名单（契约列死四类）。 */
		val EXPERT_AGENTS = mapOf(
			"planner" to "日程规划与时间安排",
			"digest" to "信息提纯与要点",
			"tutor" to "教学讲解",
			"writer" to "写作润色",
		)

		// ---------- 纯函数（测试直接调） ----------

		/** day 词 → LocalDate：今天/昨天/yyyy-MM-dd；null = 不合法。 */
		fun parseDay(day: String): LocalDate? {
			val s = day.trim().ifEmpty { "今天" }
			val today = LocalDate.now()
			return when (s) {
				"今天" -> today
				"昨天" -> today.minusDays(1)
				"明天" -> today.plusDays(1)
				else -> runCatching { LocalDate.parse(s) }.getOrNull()
			}
		}

		/** 列号（1 起）→ Excel 记法。1→A，27→AA。 */
		fun colName(col: Int): String {
			var n = col
			val sb = StringBuilder()
			while (n > 0) {
				n--
				sb.insert(0, ('A' + n % 26))
				n /= 26
			}
			return sb.toString()
		}

		/** 单元格 XML：数字走 `<v>`，其余 inlineStr（与原 writeXlsx 产出形状一致，样式 s="2"）。 */
		fun cellXml(ref: String, value: Any?): String {
			val raw = value?.toString()?.trim() ?: ""
			val num = if (raw.isNotEmpty() && raw.toDoubleOrNull() != null) raw else null
			return if (num != null) """<c r="$ref" s="2"><v>$num</v></c>"""
			else """<c r="$ref" s="2" t="inlineStr"><is><t xml:space="preserve">${escXml(raw)}</t></is></c>"""
		}

		/** XML 文本转义（只转必需三元组，其余实体由读侧处理）。 */
		// XML 实体字符串用拼接构造（字面量里的 &xxx; 序列在编辑器/剪切链路里会被吃掉，曾实测踩坑）
		private const val AMP = "&" + "amp;"
		private const val LT = "&" + "lt;"
		private const val GT = "&" + "gt;"
		private const val QUOT = "&" + "quot;"
		private const val NBSP = "&" + "nbsp;"

		fun escXml(s: String): String =
			s.replace("&", AMP).replace("<", LT).replace(">", GT)

		/** 轻量实体反转义（搜索结果正文用；& 最后还原）。 */
		fun unesc(s: String): String = s
			.replace(LT, "<").replace(GT, ">").replace(QUOT, "\"")
			.replace("'", "'").replace(NBSP, " ")
			.replace(AMP, "&")

		/** 读 zip 条目字节；不存在返回 null。 */
		fun readEntry(z: ZipFile, name: String): ByteArray? =
			z.getEntry(name)?.let { z.getInputStream(it).readBytes() }

		/**
		 * 复制 zip 全部条目，按 replace 替换/新增同名条目；写 [out]。
		 * 用于 OOXML 原地改 XML 后重打包（不动其余部件）。
		 */
		fun rewriteZip(src: File, out: File, replace: Map<String, ByteArray>) {
			ZipFile(src).use { z ->
				ZipOutputStream(FileOutputStream(out)).use { zo ->
					val it = z.entries()
					while (it.hasMoreElements()) {
						val e = it.nextElement()
						val data = replace[e.name] ?: z.getInputStream(e).readBytes()
						zo.putNextEntry(ZipEntry(e.name))
						zo.write(data)
						zo.closeEntry()
					}
					replace.keys.filter { k -> z.getEntry(k) == null }.forEach { k ->
						zo.putNextEntry(ZipEntry(k))
						zo.write(replace[k])
						zo.closeEntry()
					}
				}
			}
		}

		// ---------- docx 段落改写（纯函数，可测） ----------

		/**
		 * 按 `[Pn]` 编号改 docx 段落文字。编号口径与 DocumentReadTools.readDocx 完全一致：
		 * `<w:p` 起、`</w:p>` 止算一段，**正文非空**（段内 `<w:t>` 拼起来非空白）才计入编号。
		 *
		 * 替换策略：段内第一个 `<w:t>` 写新文本（保留 run 内其余属性），其余清空——
		 * 不拆 run、不动段落属性，格式原样保留；text 为空 = 清空该段（保留空段结构，不并段）。
		 * 返回 (新 xml, 实际命中的段号列表)；段号越界抛 IllegalArgumentException。
		 */
		fun editDocxXml(xml: String, edits: List<Pair<Int, String>>): Pair<String, List<Int>> {
			data class Seg(val start: Int, val close: Int)
			val segByNo = LinkedHashMap<Int, Seg>()
			var idx = 0
			while (true) {
				val start = xml.indexOf("<w:p ", idx).let { if (it < 0) xml.indexOf("<w:p>", idx) else it }
				if (start < 0) break
				val close = xml.indexOf("</w:p>", start)
				if (close < 0) break
				val text = W_T.findAll(xml.substring(start, close)).joinToString("") { it.groupValues[1] }
				if (text.isNotBlank()) segByNo[segByNo.size + 1] = Seg(start, close)
				idx = close + 6
			}
			if (segByNo.isEmpty()) throw IllegalArgumentException("docx 里没有可编辑的正文段落")
			var out = xml
			val applied = mutableListOf<Int>()
			for ((index, text) in edits.sortedByDescending { segByNo[it.first]?.start ?: Int.MAX_VALUE }) {
				val seg = segByNo[index] ?: throw IllegalArgumentException("没有 [P$index]（正文非空段共 ${segByNo.size} 段）")
				out = out.substring(0, seg.start) + replaceParagraph(out.substring(seg.start, seg.close), text) + out.substring(seg.close)
				applied += index
			}
			return out to applied.reversed()
		}

		/** 替换单段（seg 不含 `</w:p>` 尾标签）。 */
		private fun replaceParagraph(seg: String, newText: String): String {
			var first = true
			val replaced = W_T.replace(seg) { m ->
				val gt = m.value.indexOf('>')
				val head = m.value.substring(0, gt + 1)
				if (newText.isNotEmpty() && first) {
					first = false
					"$head${escXml(newText)}</w:t>"
				} else "$head</w:t>"
			}
			return if (newText.isNotEmpty() && first) {
				replaced + "<w:r><w:t xml:space=\"preserve\">${escXml(newText)}</w:t></w:r>"
			} else replaced
		}

		private val W_T = Regex("""<w:t(?:\s[^>]*)?>([\s\S]*?)</w:t>""")

		// ---------- sheet 改写（纯函数，可测） ----------

		/**
		 * sheet xml 里找 sheet 名 → rId → rels target → 条目名。
		 * 返回 (条目名, sheet xml)；任一环节缺失返回 null。
		 */
		fun sheetEntryOf(z: ZipFile, sheetName: String): Pair<String, String>? {
			val wb = readEntry(z, "xl/workbook.xml")?.toString(Charsets.UTF_8) ?: return null
			val sheetEl = SHEET.findAll(wb).firstOrNull { el ->
				NAME_AT.find(el.value)?.groupValues?.get(1)?.let { unesc(it) } == sheetName
			} ?: return null
			val rid = RID_AT.find(sheetEl.value)?.groupValues?.get(1) ?: return null
			val rels = readEntry(z, "xl/_rels/workbook.xml.rels")?.toString(Charsets.UTF_8) ?: return null
			val relEl = REL.findAll(rels).firstOrNull { Regex("""Id="$rid"""").containsMatchIn(it.value) } ?: return null
			val target = TARGET_AT.find(relEl.value)?.groupValues?.get(1) ?: return null
			val entry = if (target.startsWith("/")) target.removePrefix("/") else "xl/" + target
			val xml = readEntry(z, entry)?.toString(Charsets.UTF_8) ?: return null
			return entry to xml
		}

		private val SHEET = Regex("""<sheet\s[^>]*/>""")
		private val NAME_AT = Regex("""name="([^"]*)"""")
		private val RID_AT = Regex("""r:id="([^"]*)"""")
		private val REL = Regex("""<Relationship\s[^>]*/>""")
		private val TARGET_AT = Regex("""Target="([^"]*)"""")

		/**
		 * 在 sheet xml 里改一个单元格（cell ref 形如 B3）。
		 * 已有 `<c>` → 整体替换（数字走 `<v>`、文本走 inlineStr，形状与 writeXlsx 一致）；
		 * 单元格不存在 → 插进对应 `<row>`；行也不存在 → 追加新行。
		 */
		fun setCellXml(sheetXml: String, ref: String, value: Any?): String {
			val cell = cellXml(ref, value)
			val cRe = Regex("""<c r="$ref"(?:\s[^>]*)?(?:/>|>[\s\S]*?</c>)""")
			// 替换一律走 lambda 形态：cell 里可能带 $（金额等），字符串替换形态会把 $ 当组引用吞掉
			if (cRe.containsMatchIn(sheetXml)) return cRe.replace(sheetXml) { cell }
			val rowNo = Regex("""\d+$""").find(ref)!!.value.toInt()
			val rowRe = Regex("""<row r="$rowNo"(?:\s[^>]*)?(?:/>|>[\s\S]*?</row>)""")
			return if (rowRe.containsMatchIn(sheetXml)) {
				rowRe.replace(sheetXml) { m ->
					val v = m.value
					if (v.endsWith("/>")) v.removeSuffix("/>") + ">" + cell + "</row>"
					else v.replace("</row>", "$cell</row>")
				}
			} else sheetXml.replace("</sheetData>", """<row r="$rowNo">$cell</row></sheetData>""")
		}

		/** 末尾追加一行（行号 = 现有最大行 + 1）。 */
		fun addRowXml(sheetXml: String, values: List<Any?>, newRowNo: Int): String =
			sheetXml.replace(
				"</sheetData>",
				"""<row r="$newRowNo">${values.mapIndexed { i, v -> cellXml("${colName(i + 1)}$newRowNo", v) }.joinToString("")}</row></sheetData>""",
			)

		/** 删第 rowNo 行；不存在抛 IllegalArgumentException。 */
		fun delRowXml(sheetXml: String, rowNo: Int): String {
			val rowRe = Regex("""<row r="$rowNo"(?:\s[^>]*)?(?:/>|>[\s\S]*?</row>)""")
			if (!rowRe.containsMatchIn(sheetXml)) throw IllegalArgumentException("第 $rowNo 行不存在")
			return sheetXml.replace(rowRe, "")
		}

		/**
		 * model_switch 的装配路径：把切到的模型名装回主槽（调用方负责从 kv/config.json 解析出值；
		 * 重启生效——kvPut 虽已发 KV 事件，热装等设置页批次接 observe 时再做）。null/空白 = 不动。
		 * 调用方决定是否套 localMode：本地槽 model="local" 是哨兵值（服务端不消费），本地模式不装配。
		 */
		fun applyModelCurrent(model: String?, provider: DualSlotProvider) {
			val cur = model?.trim()?.takeIf { it.isNotEmpty() } ?: return
			val main = provider.mainSlot()
			if (cur != main.model) provider.setMain(main.copy(model = cur))
		}

		private val ROW_R = Regex("""<row r="(\d+)"""")
		private val A_T = Regex("""<a:t(?:\s[^>]*)?>([\s\S]*?)</a:t>""")
	}

	// ---------- HTTP（搜索兜底源共用） ----------

	/**
	 * exports 目录内路径解析（契约 path 形如 `exports/周报.docx`，与 file_read_document 同款剥前缀；
	 * confine：禁 `..`，canonical 必须在 exportDir 之下）。
	 */
	private fun resolveInExport(raw: String): File? {
		val rel = raw.trim().removePrefix("exports/").trim()
		if (rel.isBlank() || rel.contains("..")) return null
		val base = exportDir.canonicalFile
		val t = File(base, rel).canonicalFile
		return if (t.path.startsWith(base.path + File.separator)) t else null
	}

	fun registerAll(ex: ToolExecutor) {
		// ---------------- file_export（纯文本导出） ----------------
		ex.register("file_export") { args, _ ->
			val filename = args.optString("filename").trim()
			if (!DocumentTools.isSafeName(filename)) {
				return@register "[FAIL] filename 不合法（不要带路径分隔符或 ..；办公格式用 file_export_document/file_build_deck）"
			}
			val ext = filename.substringAfterLast('.', "").lowercase()
			if (ext in OFFICE_EXT) {
				return@register "[FAIL] $ext 是办公格式，请用 file_export_document / file_build_deck（本工具只导纯文本）"
			}
			val content = args.optString("content")
			if (content.isEmpty()) return@register "[FAIL] content 为空"
			if (content.toByteArray(Charsets.UTF_8).size > MAX_EXPORT_BYTES) {
				return@register "[FAIL] 内容超过 2MB，拒写（防模型一口气灌爆文件）"
			}
			exportDir.mkdirs()
			val out = File(exportDir, filename)
			if (out.exists()) return@register "[FAIL] exports/$filename 已存在（换个文件名）"
			out.writeText(content, Charsets.UTF_8)
			"已导出 exports/$filename（${content.length} 字），可在文件页查看或系统分享"
		}

		// ---------------- model_switch（切换默认模型） ----------------
		ex.register("model_switch") { args, _ ->
			val model = args.optString("model").trim()
			if (model.isEmpty()) return@register "[FAIL] model 为空"
			val enabled = modelRegistry()
			if (model !in enabled) {
				return@register "[FAIL] 模型「$model」不在已启用清单里（当前启用：${enabled.joinToString("、").ifEmpty { "（空）" }}；先在模型管理启用）"
			}
			store.kvPut("model.current", model)
			"已把默认对话模型切到「$model」（写入了设置项 model.current；重启后由壳层装配到主槽）"
		}

		// ---------------- kb_ask（词面召回 + 语义路 RRF 融合 + 覆盖度拒答） ----------------
		ex.register("kb_ask") { args, _ ->
			val q = args.optString("query").trim()
			if (q.isEmpty()) return@register "[FAIL] query 为空"
			val tag = args.optString("tag").trim()
			val topK = args.optInt("topK", 6).coerceIn(1, 20)
			val terms = q.lowercase().split(Regex("""[\s,，。；;、!！?？:：()（）\[\]""']+""")).filter { it.length >= 2 }
			var notes = store.live("notes")
			if (tag.isNotEmpty()) {
				notes = notes.filter { n ->
					val arr = n.optJSONArray("tags")
					arr != null && (0 until arr.length()).any { arr.optString(it) == tag }
				}
			}
			// 口径单源上收到 NoteRec.of（pc-b）：设置页 statusNote 与这里必须同判据，防漂移
			val recs = notes.map { io.github.m0use001.planability.desktop.core.rag.NoteRec.of(it) }
			val lexIds = recs
				.map { r ->
					val hay = (r.title + "\n" + r.body).lowercase()
					r.id to terms.count { hay.contains(it) }
				}
				.filter { it.second > 0 }
				.sortedByDescending { it.second }
				.take(20)
				.map { it.first }
			// 语义路：没启用/没下载 = 空（手机 NoteVectors 同语义，上层自然退回纯词面）
			val vecIds = semantic?.search(q, recs)?.map { it.first } ?: emptyList()
			val fused = io.github.m0use001.planability.desktop.core.rag.RagFuse.fuseVector(lexIds, vecIds)
			val byId = recs.associateBy { it.id }
			val status = semantic?.statusNote(recs) ?: "语义路未接入"
			val header = "已检索 ${notes.size} 条笔记（$status；query 拆词 ${terms.size} 个，取前 $topK）"
			if (fused.isEmpty()) {
				"$header\n知识库里没有覆盖「$q」的记录——请明确告知用户这一点，不要编造。"
			} else {
				val pack = fused.take(topK).mapIndexed { i, id ->
					val r = byId[id] ?: return@mapIndexed ""
					val semanticOnly = id !in lexIds && id in vecIds
					"[${i + 1}] ${r.title.ifEmpty { "（无标题）" }}（id=${r.id}）" +
						(if (semanticOnly) "【语义命中：词面无重叠，近义/换说法】" else "") + "\n" +
						r.body.take(400)
				}.filter { it.isNotEmpty() }.joinToString("\n---\n")
				"$header，命中 ${fused.size} 条证据包（引用请用 [编号]）：\n\n$pack"
			}
		}

		// ---------------- ask_expert / deep_plan（专家委托） ----------------
		ex.register("ask_expert") { args, _ ->
			val agent = args.optString("agent").trim().lowercase()
			if (agent !in EXPERT_AGENTS) return@register "[FAIL] agent 要 planner/digest/tutor/writer"
			val question = args.optString("question").trim()
			if (question.isEmpty()) return@register "[FAIL] question 为空"
			val answer = ex.runExpert(agent, question)
				?: return@register "[FAIL] 专家智能体未接入（壳层未装配 expertRunner；ask_expert 暂不可用）"
			if (answer.isBlank()) return@register "[FAIL] 专家「$agent」返回了空答案"
			TextWindows.page(answer, args.optInt("offset", 0), args.optInt("limit", TextWindows.DEFAULT_LIMIT))
				.render("专家回答[$agent]")
		}

		ex.register("deep_plan") { args, _ ->
			val task = args.optString("task").trim()
			if (task.isEmpty()) return@register "[FAIL] task 为空"
			val answer = ex.runExpert("planner", "请把下面这个复杂任务拆解为不超过 4 个子任务，分头规划后汇总成一份带步骤的方案（目标与约束保留在案）：\n$task")
				?: return@register "[FAIL] 规划器未接入（壳层未装配 expertRunner；deep_plan 暂不可用）"
			if (answer.isBlank()) return@register "[FAIL] 规划器返回了空答案"
			TextWindows.page(answer, args.optInt("offset", 0), args.optInt("limit", TextWindows.DEFAULT_LIMIT))
				.render("规划结果")
		}

		// ---------------- digest_query（提纯记录只读分页） ----------------
		ex.register("digest_query") { args, _ ->
			val day = parseDay(args.optString("day"))
				?: return@register "[FAIL] day 解析失败：${args.optString("day")}（要 yyyy-MM-dd 或 今天/昨天）"
			val zone = ZoneId.systemDefault()
			val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
			val end = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
			val offset = args.optInt("offset", 0).coerceAtLeast(0)
			val items = store.live("chat_digests")
				.filter { val d = it.optLong("date", 0); d in start until end }
				.sortedByDescending { it.optLong("date", 0) }
				.drop(offset)
			if (items.isEmpty()) "（$day 没有提纯记录）"
			else items.joinToString("\n---\n") { m ->
				val body = m.optString("digest").ifEmpty { m.optString("summary") }
				"${m.optString("sourceGroup").ifEmpty { "（未注明来源）" }}\n$body"
			}
		}

		// ---------------- file_edit_document（docx 段落替换） ----------------
		ex.register("file_edit_document") { args, _ ->
			val rel = args.optString("path").trim()
			val src = resolveInExport(rel)
				?: return@register "[FAIL] 路径不合法或越出 exports 目录：$rel"
			if (!src.isFile) return@register "[FAIL] 文件不存在：$rel"
			if (!src.name.lowercase().endsWith(".docx")) {
				return@register "[FAIL] 只支持 .docx（xlsx 用 file_edit_sheet，pptx 用 file_edit_deck）"
			}
			val editsRaw = args.optString("edits").trim()
			if (editsRaw.isEmpty()) {
				return@register "[FAIL] 缺 edits（JSON 数组，每项 {\"index\":2,\"text\":\"新文字\"}）"
			}
			val editsArr = runCatching { JSONArray(editsRaw) }.getOrNull()
				?: return@register "[FAIL] edits 不是合法 JSON 数组"
			if (editsArr.length() == 0) return@register "[FAIL] edits 为空数组"
			val edits = mutableListOf<Pair<Int, String>>()
			for (i in 0 until editsArr.length()) {
				val o = editsArr.optJSONObject(i) ?: return@register "[FAIL] edits[$i] 不是对象"
				val idx = o.optInt("index", -1)
				if (idx < 1) return@register "[FAIL] edits[$i].index 必须 ≥1（与 file_read_document 的 [P1] 编号一致）"
				edits += idx to o.optString("text")
			}
			val outName = args.optString("out").trim()
				.ifEmpty { src.nameWithoutExtension + "_改.docx" }
			if (!DocumentTools.isSafeName(outName) || !outName.lowercase().endsWith(".docx")) {
				return@register "[FAIL] out 必须是合法文件名且以 .docx 结尾"
			}
			val out = File(exportDir, outName)
			if (out.exists()) return@register "[FAIL] exports/$outName 已存在（换个 out 名）"

			val (newXml, applied) = try {
				ZipFile(src).use { z ->
					val xml = readEntry(z, "word/document.xml")?.toString(Charsets.UTF_8)
						?: return@register "[FAIL] 不是合法 docx（缺 word/document.xml）"
					editDocxXml(xml, edits)
				}
			} catch (e: IllegalArgumentException) {
				return@register "[FAIL] ${e.message}"
			}
			exportDir.mkdirs()
			rewriteZip(src, out, mapOf("word/document.xml" to newXml.toByteArray(Charsets.UTF_8)))
			val probe = edits.map { it.second }.filter { it.isNotBlank() }.joinToString(" ")
				val err = if (probe.isNotBlank()) {
					docTools.verifyOoxml(out, probe)
				} else {
				runCatching { ZipFile(out).use { if (it.getEntry("word/document.xml") == null) "缺 word/document.xml" else null } }
					.getOrElse { it.message }
			}
			if (err != null) {
				out.delete()
				return@register "[FAIL] 写回验证失败：$err（已删除残缺输出，原文件未动）"
			}
			"已改写 ${applied.size} 段（${applied.joinToString("、") { "[P$it]" }}），输出 exports/$outName（原文件未动）"
		}

		// ---------------- file_edit_sheet（xlsx 单元格/行） ----------------
		ex.register("file_edit_sheet") { args, _ ->
			val rel = args.optString("path").trim()
			val src = resolveInExport(rel)
				?: return@register "[FAIL] 路径不合法或越出 exports 目录：$rel"
			if (!src.isFile || !src.name.lowercase().endsWith(".xlsx")) {
				return@register "[FAIL] 只支持已存在的 .xlsx：$rel"
			}
			val opsRaw = args.optString("ops").trim()
			if (opsRaw.isEmpty()) return@register "[FAIL] 缺 ops（JSON 数组）"
			val opsArr = runCatching { JSONArray(opsRaw) }.getOrNull()
				?: return@register "[FAIL] ops 不是合法 JSON 数组"
			if (opsArr.length() == 0) return@register "[FAIL] ops 为空数组"

			val outName = args.optString("out").trim()
				.ifEmpty { src.nameWithoutExtension + "_改.xlsx" }
			if (!DocumentTools.isSafeName(outName) || !outName.lowercase().endsWith(".xlsx")) {
				return@register "[FAIL] out 必须是合法文件名且以 .xlsx 结尾"
			}
			val out = File(exportDir, outName)
			if (out.exists()) return@register "[FAIL] exports/$outName 已存在（换个 out 名）"

			val replace = LinkedHashMap<String, ByteArray>()
			var opCount = 0
			try {
				ZipFile(src).use { z ->
					for (i in 0 until opsArr.length()) {
						val o = opsArr.optJSONObject(i) ?: throw IllegalArgumentException("ops[$i] 不是对象")
						val op = o.optString("op").trim()
						val sheetName = o.optString("sheet").trim()
						if (sheetName.isEmpty() && op != "addRow") {
							throw IllegalArgumentException("ops[$i] 缺 sheet（要改哪个工作表）")
						}
						val (entry, curXml) = if (op == "addRow" && sheetName.isEmpty()) {
							sheetEntryOf(z, "Sheet1") ?: throw IllegalArgumentException("找不到默认工作表 Sheet1")
						} else {
							sheetEntryOf(z, sheetName) ?: throw IllegalArgumentException("没有叫「$sheetName」的工作表")
						}
						val cur = replace[entry]?.toString(Charsets.UTF_8) ?: curXml
						val newXml = when (op) {
							"set" -> {
								val ref = cellRefOf(o)
									?: throw IllegalArgumentException("ops[$i].set 缺 cell（B3 记法）或 row/col")
								if (!o.has("value")) throw IllegalArgumentException("ops[$i].set 缺 value")
								setCellXml(cur, ref, o.opt("value"))
							}
							"addRow" -> {
								val values = o.optJSONArray("values")
									?: throw IllegalArgumentException("ops[$i].addRow 缺 values 数组")
								val maxRow = ROW_R.findAll(cur).map { it.groupValues[1].toInt() }.maxOrNull() ?: 0
								addRowXml(cur, (0 until values.length()).map { values.opt(it) }, maxRow + 1)
							}
							"delRow" -> {
								val row = o.optInt("row", -1)
								if (row < 1) throw IllegalArgumentException("ops[$i].delRow 缺 row（≥1）")
								delRowXml(cur, row)
							}
							else -> throw IllegalArgumentException("ops[$i].op 要 set/addRow/delRow（给了 $op）")
						}
						replace[entry] = newXml.toByteArray(Charsets.UTF_8)
						opCount++
					}
				}
			} catch (e: IllegalArgumentException) {
				return@register "[FAIL] ${e.message}"
			}
			exportDir.mkdirs()
			rewriteZip(src, out, replace)
			val probe = replace.values.joinToString(" ") { it.toString(Charsets.UTF_8) }
			val err = docTools.verifyOoxml(out, probe.takeIf { it.isNotBlank() } ?: " ")
			if (err != null) {
				out.delete()
				return@register "[FAIL] 写回验证失败：$err（已删除残缺输出，原文件未动）"
			}
			"已完成 $opCount 个操作，输出 exports/$outName（原文件未动）"
		}

		// ---------------- file_edit_deck（pptx 整页替换） ----------------
		ex.register("file_edit_deck") { args, _ ->
			val rel = args.optString("path").trim()
			val src = resolveInExport(rel)
				?: return@register "[FAIL] 路径不合法或越出 exports 目录：$rel"
			if (!src.isFile || !src.name.lowercase().endsWith(".pptx")) {
				return@register "[FAIL] 只支持已存在的 .pptx：$rel"
			}
			val slidesRaw = args.optString("slides").trim()
			if (slidesRaw.isEmpty()) return@register "[FAIL] 缺 slides（JSON 数组）"
			val slidesArr = runCatching { JSONArray(slidesRaw) }.getOrNull()
				?: return@register "[FAIL] slides 不是合法 JSON 数组"
			if (slidesArr.length() == 0) return@register "[FAIL] slides 为空数组"

			val outName = args.optString("out").trim()
				.ifEmpty { src.nameWithoutExtension + "_改.pptx" }
			if (!DocumentTools.isSafeName(outName) || !outName.lowercase().endsWith(".pptx")) {
				return@register "[FAIL] out 必须是合法文件名且以 .pptx 结尾"
			}
			val out = File(exportDir, outName)
			if (out.exists()) return@register "[FAIL] exports/$outName 已存在（换个 out 名）"

			val replace = LinkedHashMap<String, ByteArray>()
			val notesSkipped = mutableListOf<Int>()
			try {
				ZipFile(src).use { z ->
					for (i in 0 until slidesArr.length()) {
						val o = slidesArr.optJSONObject(i) ?: throw IllegalArgumentException("slides[$i] 不是对象")
						val pageNo = o.optInt("pageNo", -1)
						if (pageNo < 1) throw IllegalArgumentException("slides[$i].pageNo 必须 ≥1（与读取时看到的页号一致）")
						val entry = "ppt/slides/slide$pageNo.xml"
						if (z.getEntry(entry) == null) throw IllegalArgumentException("没有第 $pageNo 页")
						val blocks = parseBlocks(o.optJSONArray("blocks"))
							?: throw IllegalArgumentException("slides[$i].blocks 不合法（type 要 bullets/para/table/picture）")
						val slide = DocModel.Slide(
							title = o.optString("title"),
							subtitle = o.optString("subtitle"),
							blocks = blocks,
							notes = "",
							pageNo = pageNo,
						)
						replace[entry] = PptxWriter.slideXmlOf(slide, DocModel.Theme()).toByteArray(Charsets.UTF_8)
						val notes = o.optString("notes")
						if (notes.isNotBlank()) {
							val nEntry = "ppt/notesSlides/notesSlide$pageNo.xml"
							val nXml = readEntry(z, nEntry)?.toString(Charsets.UTF_8)
							if (nXml == null) {
								notesSkipped += pageNo
							} else {
								var first = true
								val newNotes = A_T.replace(nXml) { m ->
									val gt = m.value.indexOf('>')
									val head = m.value.substring(0, gt + 1)
									if (first) { first = false; "$head${escXml(notes)}</a:t>" } else "$head</a:t>"
								}
								replace[nEntry] = newNotes.toByteArray(Charsets.UTF_8)
							}
						}
					}
				}
			} catch (e: IllegalArgumentException) {
				return@register "[FAIL] ${e.message}"
			}
			exportDir.mkdirs()
			rewriteZip(src, out, replace)
			val probe = (0 until slidesArr.length()).mapNotNull { i ->
				slidesArr.optJSONObject(i)?.optString("title")?.takeIf { it.isNotBlank() }
			}.joinToString(" ")
			val err = if (probe.isNotBlank()) docTools.verifyOoxml(out, probe) else null
				?: runCatching { ZipFile(out).use { null } }.getOrElse { "zip 打不开：${it.message}" }
			if (err != null) {
				out.delete()
				return@register "[FAIL] 写回验证失败：$err（已删除残缺输出，原文件未动）"
			}
			val pages = replace.keys.filter { it.startsWith("ppt/slides/") }.map { it.removePrefix("ppt/slides/slide").removeSuffix(".xml").toInt() }.sorted()
			"已改写第 ${pages.joinToString("、")} 页，输出 exports/$outName（原文件未动）" +
				if (notesSkipped.isEmpty()) "" else "；第 ${notesSkipped.joinToString("、")} 页原文件没有备注页，notes 未写入"
		}
	}

	/** cell ref：支持 "B3" 或 row/col 两种记法；都没有返回 null。 */
	private fun cellRefOf(o: JSONObject): String? {
		val c = o.optString("cell").trim().uppercase()
		if (c.isNotEmpty()) return if (Regex("""^[A-Z]+\d+$""").matches(c)) c else null
		val r = o.optInt("row", -1)
		val col = o.optInt("col", -1)
		return if (r >= 1 && col >= 1) colName(col) + r else null
	}

	private fun parseBlocks(arr: JSONArray?): List<DocModel.Block>? {
		if (arr == null) return emptyList()
		val out = mutableListOf<DocModel.Block>()
		for (i in 0 until arr.length()) {
			val b = arr.optJSONObject(i) ?: return null
			when (b.optString("type")) {
				"bullets", "bullet" -> {
					val items = b.optJSONArray("items") ?: return null
					out += DocModel.Block.Bullets((0 until items.length()).map { items.optString(it) })
				}
				"para", "paragraph" -> out += DocModel.Block.Para(b.optString("text"), b.optBoolean("bold", false))
				"table" -> {
					val rows = b.optJSONArray("rows") ?: return null
					out += DocModel.Block.Table((0 until rows.length()).map { r ->
						val a = rows.optJSONArray(r) ?: return null
						(0 until a.length()).map { a.optString(it) }
					})
				}
				"picture", "image" -> out += DocModel.Block.Picture(b.optString("path"), b.optString("caption"))
				else -> return null
			}
		}
		return out
	}
}