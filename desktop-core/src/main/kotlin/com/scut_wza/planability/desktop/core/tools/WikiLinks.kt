package io.github.m0use001.planability.desktop.core.tools

/**
 * `[[标题]]` / `[[标题|别名]]` / `[[标题#锚点]]` 解析（Kotlin 版，逐条移植手机
 * `app/.../ai/rag/WikiLinks.kt`）。
 *
 * 只做**笔记级**链接（跨笔记关联 + 反链），不做块级锚点——手机端结论：块级引用在纯文本
 * 编辑里收益低于成本，桌面端保持同一形态（跨端笔记内容要互通，链接语义必须一致）。
 *
 * 规则（每条都对应一个会真实发生的输入）：
 * - 代码块（``` 围栏，含未闭合的尾巴）里的 `[[x]]` **不解析**——写代码/示例时不该产生知识库边；
 * - 标题归一化 = 去首尾空白 + 连续空白压成一个；比较大小写不敏感；
 * - 标题最多 120 字、别名/锚点最多 60 字，超长视为普通文本（防正则病态匹配）；
 * - `![[x]]`（嵌入语法）同样算链接。
 */
object WikiLinks {

	data class Ref(val title: String, val alias: String = "", val anchor: String = "")

	// 组：1=标题，2=锚点（可空），3=别名（可空）。标题里不许出现 # 或 | —— 那是分隔符。
	private val REF = Regex("""!?\[\[([^\[\]|#\n]{1,120})(?:#([^\[\]|\n]{0,60}))?(?:\|([^\[\]\n]{0,60}))?]]""")

	/** 解析出所有引用（按标题去重，保留首次出现的别名/锚点）。 */
	fun parse(content: String): List<Ref> {
		if (content.isEmpty() || !content.contains("[[")) return emptyList()
		val body = stripFences(content)
		val out = LinkedHashMap<String, Ref>()
		REF.findAll(body).forEach { m ->
			val title = normalize(m.groupValues[1])
			if (title.isEmpty()) return@forEach
			val anchor = normalize(m.groupValues[2])
			val alias = m.groupValues[3].trim()
			out.putIfAbsent(title.lowercase(), Ref(title, alias, anchor))
		}
		return out.values.toList()
	}

	/** 归一化：去首尾空白 + 内部连续空白压成一个。 */
	fun normalize(title: String): String = title.trim().replace(Regex("\\s+"), " ")

	/** 删掉指向某标题的所有引用（带锚点/别名的变体一并删），用于 unlink。 */
	fun remove(content: String, title: String): String {
		val t = normalize(title)
		if (t.isEmpty()) return content
		val re = Regex(
			"""!?\[\[${Regex.escape(t)}(?:#[^\[\]|\n]{0,60})?(?:\|[^\[\]\n]{0,60})?]]""",
			RegexOption.IGNORE_CASE,
		)
		return re.replace(content, "")
	}

	/** 是否「提及但未链接」（Logseq get-unlinked-references 口径）。 */
	fun mentions(content: String, title: String): Boolean {
		val t = normalize(title)
		if (t.length < 2) return false // 单字标题会命中满篇，只制造噪音
		val body = stripFences(content).replace(REF, " ")
		return body.contains(t, ignoreCase = true)
	}

	/** 去掉 ``` 围栏块（含未闭合的尾巴），保留行结构。 */
	private fun stripFences(content: String): String {
		if (!content.contains("```")) return content
		val sb = StringBuilder(content.length)
		var inFence = false
		for (line in content.lineSequence()) {
			if (line.trimStart().startsWith("```")) {
				inFence = !inFence
				sb.append('\n')
			} else if (!inFence) {
				sb.append(line).append('\n')
			}
		}
		return sb.toString()
	}
}
