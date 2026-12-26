package io.github.m0use001.planability.desktop.core.agents

import io.github.m0use001.planability.desktop.core.context.ContextBudget

/**
 * worker 槽压缩摘要（P3，Electron `summarize.ts` 直译）。
 *
 * 摘要跑 **worker 槽** 不跑主槽——摘要与回答抢同一份配额，摘要挡住回答=用户等更久拿更少上下文。
 * 两条不是显然的事（Electron 注释原话）：
 * 1. **摘要失败绝不能让用户丢对话**：budget 对 ''/异常都回落折叠层；prompt 写成
 *    「总结做过的工作」而不是「总结这段文本」——否则模型老实复述「用户粘贴了文件转储」。
 * 2. **输入先截断再发送**：27k token 的中段自己就装不进预算，逐条 clip + 总量封顶，
 *    被截了就在 prompt 里说明。
 */
object Summarizer {

	/** 发送前逐条截断：文件转储不是重点（与压缩同理由）。 */
	const val MAX_CHARS_PER_TURN = 1500
	/** 交给摘要器的转录总字符上限。 */
	const val MAX_INPUT_CHARS = 24_000
	/** 摘要可接受上限；更长的基本是复述。 */
	const val MAX_SUMMARY_CHARS = 2000

	val SUMMARY_SYSTEM = listOf(
		"你在为一个长对话做压缩摘要。目标是让另一个 AI 在**看不到原始记录**的情况下仍能继续工作。",
		"",
		"要求：",
		"1. 只写做过什么、决定了什么、当前卡在哪、用户明确要求过什么。",
		"2. 保留具体的标识符、文件路径、数字、未完成事项。",
		"3. 不要复述工具输出的原文，也不要写「用户粘贴了一个文件」这类无信息量的句子。",
		"4. 用中文，不超过 400 字。",
	).joinToString("\n")

	/** 转录渲染：逐条 clip + 总量封顶；工具结果只留短标记（分得清「读过文件」和「写过文件」）。 */
	fun renderForSummary(messages: List<ContextBudget.Message>): Pair<String, Boolean> {
		var total = 0
		var clipped = false
		val lines = mutableListOf<String>()
		for (m in messages) {
			var content = m.content
			if (content.length > MAX_CHARS_PER_TURN) {
				content = content.take(MAX_CHARS_PER_TURN) + "…（本条已截断）"
				clipped = true
			}
			val label = when (m.role) {
				"tool" -> "工具结果"
				"assistant" -> "助手"
				else -> "用户"
			}
			val line = "【$label】$content"
			if (total + line.length > MAX_INPUT_CHARS) {
				lines += "…（更早的内容因长度限制未纳入摘要）"
				clipped = true
				break
			}
			total += line.length
			lines += line
		}
		return lines.joinToString("\n") to clipped
	}

	/** 摘要 prompt，输入被截时说明。 */
	fun summaryPrompt(transcript: String, clipped: Boolean): String =
		if (clipped) "以下是本次对话的较早部分（部分内容因长度限制被截断）：\n\n$transcript\n\n请按要求输出摘要。"
		else "以下是本次对话的较早部分：\n\n$transcript\n\n请按要求输出摘要。"

	/**
	 * 组装预算用 summarizer（`call` = worker 槽非流式调用，ShellWiring 传 `provider.summarize`）。
	 * **永不抛**：任何失败回 ''——budget 已处理回落，这里抛异常只会跳过「摘要降级」的用户告知。
	 */
	fun make(call: suspend (system: String, user: String) -> String): suspend (List<ContextBudget.Message>) -> String =
		{ messages ->
			try {
				val (text, clipped) = renderForSummary(messages)
				if (text.isBlank()) ""
				else {
					val out = call(SUMMARY_SYSTEM, summaryPrompt(text, clipped)).trim()
					if (out.isEmpty()) "" else out.take(MAX_SUMMARY_CHARS)
				}
			} catch (_: Exception) {
				// 有意静默：context-budget 会报 degraded 并告知用户；这里的栈只是噪声
				""
			}
		}
}
