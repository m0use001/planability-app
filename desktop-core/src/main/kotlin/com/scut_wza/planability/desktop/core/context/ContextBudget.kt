package io.github.m0use001.planability.desktop.core.context

/**
 * 上下文预算（Kotlin 版，移植 `desktop/src/main/ai/context-budget.ts` + `guards.ts` 的两个核心件）。
 *
 * ## 一条铁律：切点不许落在 `assistant(tool_calls) → tool*` 内部
 * OpenAI 风格服务端在 tool 轮与发起它的 assistant 消息被拆开时会**整请求 400**
 * （MiMo 报 "`tool_call_id` is not set"，即使每个 id 都在——因为给出 id 含义的那半被丢了）。
 * 这个失败在 UI 上表现为「模型不吭声」，极难归因，所以 [snapToolSafeCuts] 把切点
 * **移动**而不是删除（移动只会多留上下文，删掉另一半才会坏请求）。
 *
 * ## 压缩阶梯（顺序不可换）
 * 1. micro：只压缩中段的工具结果（head 是原始诉求、tail 是当前步骤，都不能动）；
 * 2. summary：有总结器时**先试总结**（总结保留意图，折叠销毁意图；先折叠就永远到不了总结）；
 * 3. fold：总结不可用/失败才折叠中段为一条标记（诚实上报 tier，不假装没发生）。
 *
 * ## manifest 必须与实际发出的数组同源
 * 分开算就会「面板显示的和账单不一致」。
 */
object ContextBudget {

	const val ELISION_MARKER = "（中间若干轮工具结果已折叠）"

	enum class Tier { NONE, MICRO, FOLD, SUMMARY }

	enum class PartKey { SYSTEM, TOOLS, MEMORY, TODO, LINKED, PERSONA, HISTORY }

	data class Config(
		val maxTokens: Int = 128_000,
		val triggerRatio: Double = 0.95,
		val head: Int = 2,
		val tail: Int = 12,
		val maxCharsPerTurn: Int = 4000,
		val minTokensBeforeCompaction: Int = 8_000,
		val toolTokens: Int = 0,
	)

	data class Message(
		val role: String, // system | user | assistant | tool
		val content: String,
		val toolName: String? = null,
		/** tool result 回灌必带（OpenAI 契约）：assistant.tool_calls[].id 的对应 id。
		 *  缺省 null = 旧调用点（无工具调用场景）；有 tool_calls 的回合 ToolLoop 必填——
		 *  本地 llama-server 宽松不校验，远端严格端点（云网关/LiteLLM）缺它直接 400
		 *  `missing field tool_call_id`（2026-12-14 cardE2e 对照实锤）。门：ToolLoopToolCallIdTest。 */
		val toolCallId: String? = null,
		/** tool_calls 的 JSON 长度也要计入 token（与 Electron estimateTokens 一致）。 */
		val toolCallsJson: String? = null,
	)

	data class ManifestRow(
		val key: PartKey,
		val label: String,
		val tokens: Int,
		val share: Double,
		val enabled: Boolean,
		val compacted: Boolean,
	)

	data class Manifest(
		val rows: List<ManifestRow>,
		val total: Int,
		val sum: Int,
		val limit: Int,
		val ratio: Double,
		val tier: Tier,
		val degraded: Boolean,
		val compacted: Boolean,
		val savedTokens: Int,
	)

	data class Result(
		val messages: List<Message>,
		val system: String,
		val manifest: Manifest,
	)

	data class Input(
		val history: List<Message>,
		val system: String,
		/** persona/memory/todo 三段的原文（能按下开关精确删除；缺了就如实报 rebuild 失败）。 */
		val systemParts: Map<PartKey, String> = emptyMap(),
		val toolTokens: Int = 0,
		/** 总结器（worker 槽）；缺省 = 总结层不可达。 */
		val summarizer: (suspend (List<Message>) -> String)? = null,
		val toggles: Map<PartKey, Boolean> = emptyMap(),
	)

	/** token 估算：字符数 / 4（与 Electron 同口径；中文偏保守但两端一致才有可比性）。 */
	fun estimateTokens(messages: List<Message>): Int {
		var chars = 0
		for (m in messages) {
			chars += m.content.length
			if (m.toolCallsJson != null) chars += m.toolCallsJson.length
		}
		return (chars + 3) / 4
	}

	private fun tokensOf(s: String): Int = (s.length + 3) / 4

	private fun enabled(toggles: Map<PartKey, Boolean>, key: PartKey): Boolean =
		toggles[key] != false // 缺省=开

	/**
	 * 把头/中/尾的切点移动到不会劈开 tool 轮的位置。
	 *
	 * 尾：向左滑到发起该 tool 的 assistant 上（最近一轮保持完整）；
	 * 头：向右跳过 tool 响应串（头的职责是原样保留原始诉求，不从中抽消息）；
	 * 两切点交叉时头优先（否则同一条消息发两遍）。
	 */
	fun snapToolSafeCuts(messages: List<Message>, headCount: Int, tailCount: Int): Pair<Int, Int> {
		val n = messages.size
		fun isTool(i: Int): Boolean = i in 0 until n && messages[i].role == "tool"

		var tailStart = maxOf(0, n - tailCount)
		while (tailStart > 0 && isTool(tailStart)) tailStart--
		var headEnd = minOf(maxOf(headCount, 0), n)
		while (headEnd < n && isTool(headEnd)) headEnd++
		if (headEnd > tailStart) tailStart = headEnd
		return headEnd to tailStart
	}

	/** Tier 1：只压中段的长工具结果。 */
	private fun microCompact(msgs: List<Message>, maxChars: Int): Pair<List<Message>, Int> {
		var saved = 0
		val out = msgs.map { m ->
			val toolish = m.role == "tool" || m.toolCallsJson != null
			if (!toolish || m.content.length <= maxChars) m
			else {
				saved += m.content.length - maxChars
				m.copy(content = m.content.take(200) + "\n…（工具结果已压缩，原 " + m.content.length.toString() + " 字）")
			}
		}
		return out to saved
	}

	private fun rebuildSystem(
		full: String,
		parts: Map<PartKey, String>,
		on: Map<PartKey, Boolean>,
	): Pair<Boolean, String> {
		val keys = listOf(PartKey.PERSONA, PartKey.MEMORY, PartKey.TODO, PartKey.LINKED)
		val anyOff = keys.any { on[it] == false }
		if (!anyOff) return true to full
		val known = keys.mapNotNull { parts[it] }.filter { it.isNotEmpty() }
		if (known.isEmpty()) return false to full // 不能假装删掉了
		var out = full
		for (k in keys) {
			val text = parts[k] ?: continue
			if (on[k] != false) continue
			out = out.replace("\n\n$text", "").replace(text, "")
		}
		return true to out
	}

	suspend fun build(deps: Input, cfg: Config = Config()): Result {
		val c = cfg.copy(toolTokens = if (cfg.toolTokens > 0) cfg.toolTokens else deps.toolTokens)
		val trig = (c.maxTokens * c.triggerRatio).toInt()

		val historyOn = enabled(deps.toggles, PartKey.HISTORY)
		val systemOn = enabled(deps.toggles, PartKey.SYSTEM)
		val personaOn = enabled(deps.toggles, PartKey.PERSONA)
		val memoryOn = enabled(deps.toggles, PartKey.MEMORY)
		val todoOn = enabled(deps.toggles, PartKey.TODO)
		val linkedOn = enabled(deps.toggles, PartKey.LINKED)
		val toolsOn = enabled(deps.toggles, PartKey.TOOLS)

		val baseSystem = if (systemOn) deps.system else ""
		val onMap = mapOf(
			PartKey.PERSONA to personaOn,
			PartKey.MEMORY to memoryOn,
			PartKey.TODO to todoOn,
			PartKey.LINKED to linkedOn,
		)
		val rebuilt = rebuildSystem(baseSystem, deps.systemParts, onMap)

		var tier = Tier.NONE
		var degraded = false
		var messages: List<Message> = if (historyOn) deps.history.toList() else emptyList()
		var savedTokens = 0

		fun totalOf(msgs: List<Message>, sys: String): Int =
			estimateTokens(msgs) + c.toolTokens + tokensOf(sys)

		var total = totalOf(messages, baseSystem)

		// ---- Tier 1：micro ----
		if (historyOn && total > c.minTokensBeforeCompaction && total > trig) {
			val (micro, _) = microCompact(messages, c.maxCharsPerTurn / 2)
			val after = totalOf(micro, baseSystem)
			if (after < total) {
				savedTokens += total - after
				messages = micro
				total = after
				tier = Tier.MICRO
			}
		}

		// ---- Tier 3（先）：summary；失败或不满足则落 Tier 2 ----
		if (historyOn && total > trig) {
			val (headEnd, tailStart) = snapToolSafeCuts(messages, c.head, c.tail)
			val summarizer = deps.summarizer
			if (summarizer != null && tailStart > headEnd) {
				val head = messages.subList(0, headEnd).toList()
				val middle = messages.subList(headEnd, tailStart).toList()
				val tail = messages.subList(tailStart, messages.size).toList()
				try {
					val text = summarizer(middle)
					if (text.isNotBlank()) {
						val summaryMsg = Message(role = "user", content = "【前情摘要】" + text.trim())
						val next = head + summaryMsg + tail
						val after = totalOf(next, baseSystem)
						if (after < total) {
							savedTokens += total - after
							messages = next
							total = after
							tier = Tier.SUMMARY
						}
					}
				} catch (_: Exception) {
					// 总结失败绝不能丢对话：落到折叠层
					degraded = true
				}
			}

			// ---- Tier 2：fold（head 原样保留，只截 tail） ----
			if (total > trig) {
				val (h2, t2) = snapToolSafeCuts(messages, c.head, c.tail)
				val head = messages.subList(0, h2).toList()
				val tailMsg = messages.subList(t2, messages.size).toList().map { m ->
					if (m.content.length <= c.maxCharsPerTurn) m
					else m.copy(content = m.content.take(c.maxCharsPerTurn) + "…（已截断）")
				}
				val folded = head + Message(role = "user", content = ELISION_MARKER) + tailMsg
				val after = totalOf(folded, baseSystem)
				if (after < total) {
					savedTokens += total - after
					messages = folded
					total = after
					if (tier != Tier.SUMMARY) tier = Tier.FOLD
				}
			}
		}

		val finalSystem = if (rebuilt.first) rebuilt.second else baseSystem
		val manifest = buildManifest(
			messages = messages,
			historyOn = historyOn,
			toolTokens = c.toolTokens,
			toolsOn = toolsOn,
			system = finalSystem,
			parts = deps.systemParts,
			partOn = onMap,
			limit = c.maxTokens,
			tier = tier,
			degraded = degraded,
			savedTokens = savedTokens,
		)
		return Result(messages, finalSystem, manifest)
	}

	private val LABELS = mapOf(
		PartKey.SYSTEM to "系统提示",
		PartKey.TOOLS to "工具定义",
		PartKey.MEMORY to "记忆注入",
		PartKey.TODO to "待办提醒",
		PartKey.LINKED to "勾选上下文",
		PartKey.PERSONA to "助手人格",
		PartKey.HISTORY to "对话历史",
	)

	private fun buildManifest(
		messages: List<Message>,
		historyOn: Boolean,
		toolTokens: Int,
		toolsOn: Boolean,
		system: String,
		parts: Map<PartKey, String>,
		partOn: Map<PartKey, Boolean>,
		limit: Int,
		tier: Tier,
		degraded: Boolean,
		savedTokens: Int,
	): Manifest {
		// system 行 = 整个提示减去可单独寻址的段落（否则重复计数，rows 之和 ≠ 真实 total）
		val partTotal = listOf(PartKey.PERSONA, PartKey.MEMORY, PartKey.TODO, PartKey.LINKED)
			.sumOf { k -> parts[k]?.let { tokensOf(it) } ?: 0 }
		val base = maxOf(0, tokensOf(system) - partTotal)

		val raw = linkedMapOf(
			PartKey.SYSTEM to PartRow(base, true),
			PartKey.TOOLS to PartRow(if (toolsOn) toolTokens else 0, toolsOn),
			PartKey.MEMORY to PartRow(
				if (partOn[PartKey.MEMORY] != false) parts[PartKey.MEMORY]?.let { tokensOf(it) } ?: 0 else 0,
				partOn[PartKey.MEMORY] != false,
			),
			PartKey.TODO to PartRow(
				if (partOn[PartKey.TODO] != false) parts[PartKey.TODO]?.let { tokensOf(it) } ?: 0 else 0,
				partOn[PartKey.TODO] != false,
			),
			PartKey.LINKED to PartRow(
				if (partOn[PartKey.LINKED] != false) parts[PartKey.LINKED]?.let { tokensOf(it) } ?: 0 else 0,
				partOn[PartKey.LINKED] != false,
			),
			PartKey.PERSONA to PartRow(
				if (partOn[PartKey.PERSONA] != false) parts[PartKey.PERSONA]?.let { tokensOf(it) } ?: 0 else 0,
				partOn[PartKey.PERSONA] != false,
			),
			PartKey.HISTORY to PartRow(if (historyOn) estimateTokens(messages) else 0, historyOn),
		)

		val total = raw.values.sumOf { it.tokens }
		val rows = raw.entries.map { (k, v) ->
			ManifestRow(
				key = k,
				label = LABELS[k] ?: k.name,
				tokens = v.tokens,
				share = if (total > 0) v.tokens.toDouble() / total else 0.0,
				enabled = v.enabled,
				compacted = (k == PartKey.HISTORY && tier != Tier.NONE),
			)
		}.sortedByDescending { it.tokens }

		return Manifest(
			rows = rows,
			total = total,
			sum = rows.sumOf { it.tokens },
			limit = limit,
			ratio = if (limit > 0) total.toDouble() / limit else 0.0,
			tier = tier,
			degraded = degraded,
			compacted = tier != Tier.NONE,
			savedTokens = savedTokens,
		)
	}

	private data class PartRow(val tokens: Int, val enabled: Boolean)

	/** 面板标题一行话。 */
	fun summary(m: Manifest): String {
		val pct = Math.round(m.ratio * 100.0).toInt()
		return when {
			m.degraded -> "$pct% · 摘要失败，已降级为折叠"
			m.tier == Tier.SUMMARY -> "$pct% · 已摘要中段（省 ${m.savedTokens} tokens）"
			m.tier == Tier.FOLD -> "$pct% · 已折叠中段（省 ${m.savedTokens} tokens）"
			m.tier == Tier.MICRO -> "$pct% · 已压缩工具结果（省 ${m.savedTokens} tokens）"
			else -> "$pct%"
		}
	}
}
