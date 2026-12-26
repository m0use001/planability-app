package io.github.m0use001.planability.desktop.core.context

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * 上下文预算验收门（全部会红）。判据来自 Electron `test/context-budget.test.cjs` 的既有语义：
 * 1. **切点不劈 tool 轮**（snapToolSafeCuts 的三条规则 + 交叉时头优先）；
 * 2. **阶梯顺序**：summary 在 fold 之前；总结失败降级 fold 且**不丢对话**；
 * 3. **head 原样保留**（fold 只截 tail——截指令=静默改任务）；
 * 4. **manifest 与实发同源**（rows 之和 == total）；
 * 5. **toggles 关掉即不发送**，且 persona/memory/todo 能精确从 system 里删掉；
 * 6. 短对话不折腾（minTokensBeforeCompaction）。
 */
class ContextBudgetTest {

	private fun msg(role: String, content: String, toolName: String? = null, calls: String? = null) =
		ContextBudget.Message(role, content, toolName, calls)

	// ---- 0. 与 Electron 真源的常量对齐门 ----

	@Test
	fun `default budget constants match electron context-budget`() {
		// 真源：desktop/src/main/ai/context-budget.ts 的 DEFAULT_BUDGET（两端手工双份，漂移这里会红）。
		// 128k 是 GLM 上下文；95% 留出回复空间；head/tail/micro 截断长度同源。
		val c = ContextBudget.Config()
		assertEquals(128_000, c.maxTokens, "maxTokens 漂移")
		assertEquals(0.95, c.triggerRatio, "triggerRatio 漂移")
		assertEquals(2, c.head, "head 漂移")
		assertEquals(12, c.tail, "tail 漂移")
		assertEquals(4_000, c.maxCharsPerTurn, "maxCharsPerTurn 漂移")
		assertEquals(8_000, c.minTokensBeforeCompaction, "minTokensBeforeCompaction 漂移")
	}

	// ---- 1. 切点 ----

	@Test
	fun `snap cuts never split a tool round`() {
		// u a(tool_calls) t t a u ：tail=3 会落在 tool 上 → 必须滑到发起它的 assistant
		val msgs = listOf(
			msg("user", "原始诉求"),
			msg("assistant", "", calls = "[\"a\"]"),
			msg("tool", "结果1"),
			msg("tool", "结果2"),
			msg("assistant", "我做了"),
			msg("user", "下一问"),
		)
		val (headEnd, tailStart) = ContextBudget.snapToolSafeCuts(msgs, headCount = 1, tailCount = 3)
		assertTrue(msgs[tailStart].role != "tool", "尾切点不能落在 tool 响应上（实际 $tailStart=${msgs[tailStart].role}）")
		assertTrue(msgs[headEnd].role != "tool", "头切点不能落在 tool 响应上")
		assertTrue(tailStart >= headEnd, "头尾不许交叉（否则同一消息发两遍）")

		// 头切在 tool 上时必须右移跳过整串
		val msgs2 = listOf(
			msg("user", "问"),
			msg("assistant", "", calls = "[\"a\"]"),
			msg("tool", "r1"),
			msg("tool", "r2"),
			msg("user", "后续"),
		)
		val (h2, t2) = ContextBudget.snapToolSafeCuts(msgs2, headCount = 2, tailCount = 1)
		assertEquals(4, h2, "头切点必须跳过 tool 串到 user")
		assertTrue(t2 >= h2)
	}

	@Test
	fun `short history crossing cuts makes head win`() {
		val msgs = (1..3).map { msg("user", "m$it") }
		val (headEnd, tailStart) = ContextBudget.snapToolSafeCuts(msgs, headCount = 3, tailCount = 2)
		assertEquals(headEnd, tailStart, "交叉时头优先")
	}

	// ---- 2/3. 阶梯与 head 保留 ----

	@Test
	fun `summary tier is tried before fold and preserves head verbatim`() = runBlocking {
		// 要让阶梯到达 summary 层，中段必须"micro 压不动"：
		// 每条工具结果都短于 maxCharsPerTurn/2（默认 2000 字符），但条数多到总量超阈值。
		val chunk = "y".repeat(1_500)
		val middle = (1..120).flatMap { i ->
			listOf(
				msg("assistant", "", calls = "[\"c$i\"]"),
				msg("tool", chunk),
			)
		}
		val history = listOf(msg("user", "原始诉求：帮我整理这周的日程")) + middle + listOf(
			msg("user", "现在几点"),
		)
		var summarizeCalled = false
		val r = ContextBudget.build(
			ContextBudget.Input(
				history = history,
				system = "你是助手",
				toolTokens = 0,
				summarizer = { summarizeCalled = true; "之前聊了整理日程" },
				toggles = emptyMap(),
			),
			ContextBudget.Config(maxTokens = 10_000, triggerRatio = 0.95, minTokensBeforeCompaction = 100, tail = 4),
		)
		assertTrue(summarizeCalled, "有总结器时必须先试总结（不是先折叠）")
		assertEquals(ContextBudget.Tier.SUMMARY, r.manifest.tier)
		assertTrue(r.messages.any { it.content.startsWith("【前情摘要】") }, "摘要消息必须在：${r.messages.map { it.content.take(20) }}")
		assertEquals("原始诉求：帮我整理这周的日程", r.messages.first().content, "head 必须逐字保留")
	}

	@Test
	fun `summarizer failure degrades to fold without losing conversation`() = runBlocking {
		val chunk = "y".repeat(1_500) // micro 压不动（< maxCharsPerTurn/2）
		val history = listOf(msg("user", "原始诉求")) +
			(1..120).flatMap { i ->
				listOf(
					msg("assistant", "", calls = "[\"c$i\"]"),
					msg("tool", chunk),
				)
			} +
			listOf(msg("user", "现在几点"))
		val r = ContextBudget.build(
			ContextBudget.Input(
				history = history,
				system = "sys",
				summarizer = { throw IllegalStateException("worker 挂了") },
			),
			ContextBudget.Config(maxTokens = 10_000, minTokensBeforeCompaction = 100, tail = 4),
		)
		assertTrue(r.manifest.degraded, "总结失败必须标 degraded")
		assertEquals(ContextBudget.Tier.FOLD, r.manifest.tier, "降级到折叠层")
		assertEquals("原始诉求", r.messages.first().content, "对话的头部不能丢")
		assertTrue(r.messages.any { it.content == ContextBudget.ELISION_MARKER }, "折叠标记必须在")
		assertTrue(r.messages.last().content == "现在几点", "最新一轮不能丢")
	}

	@Test
	fun `micro tier compacts only tool results`() = runBlocking {
		// head 一条用户消息（micro 不许压它），中段若干巨大工具结果，tail 一条
		val history = mutableListOf(msg("user", "u".repeat(5000))) // 用户消息不该被 micro 压
		history += msg("assistant", "", calls = "[\"c1\"]")
		history += List(6) { msg("tool", "t".repeat(50_000)) }     // 工具结果该被压
		history += msg("user", "tail")
		val r = ContextBudget.build(
			ContextBudget.Input(history = history, system = ""),
			ContextBudget.Config(maxTokens = 20_000, minTokensBeforeCompaction = 100, maxCharsPerTurn = 4000, tail = 4),
		)
		assertEquals(ContextBudget.Tier.MICRO, r.manifest.tier)
		assertEquals(5000, r.messages.first().content.length, "用户消息不能被 micro 压缩（压指令比压文件转储糟得多）")
		val firstTool = r.messages.first { it.role == "tool" }
		assertTrue(firstTool.content.contains("工具结果已压缩"), "工具结果要被压：${firstTool.content.take(40)}")
	}

	@Test
	fun `short history is left alone`() = runBlocking {
		val history = listOf(msg("user", "短"), msg("assistant", "也短"))
		val r = ContextBudget.build(
			ContextBudget.Input(history = history, system = "s"),
			ContextBudget.Config(maxTokens = 128_000, minTokensBeforeCompaction = 8000),
		)
		assertEquals(ContextBudget.Tier.NONE, r.manifest.tier, "短对话不折腾")
		assertEquals(2, r.messages.size)
	}

	// ---- 4. manifest 自洽 ----

	@Test
	fun `manifest rows sum equals total and history marked compacted`() = runBlocking {
		val history = mutableListOf(msg("user", "原始诉求"))
		history += msg("assistant", "", calls = "[\"c1\"]")
		history += List(8) { msg("tool", "x".repeat(20_000)) }
		history += msg("user", "最近一句")
		val r = ContextBudget.build(
			ContextBudget.Input(history = history, system = "sys", toolTokens = 9000),
			ContextBudget.Config(maxTokens = 20_000, minTokensBeforeCompaction = 100),
		)
		assertEquals(r.manifest.total, r.manifest.sum, "rows 之和必须等于 total（否则面板在撒谎）")
		assertTrue(r.manifest.rows.any { it.key == ContextBudget.PartKey.TOOLS && it.tokens == 9000 }, "toolTokens 必须计入（当年被默认值遮蔽过）")
		assertTrue(r.manifest.rows.first { it.key == ContextBudget.PartKey.HISTORY }.compacted, "历史被压缩要标出来")
		assertTrue(r.manifest.rows.zipWithNext().all { (a, b) -> a.tokens >= b.tokens }, "按 token 降序")
	}

	@Test
	fun `toolTokens from caller is not shadowed by default`() = runBlocking {
		val r = ContextBudget.build(
			ContextBudget.Input(history = listOf(msg("user", "hi")), system = "s", toolTokens = 9000),
			ContextBudget.Config(), // 不传 toolTokens
		)
		val toolsRow = r.manifest.rows.first { it.key == ContextBudget.PartKey.TOOLS }
		assertEquals(9000, toolsRow.tokens, "调用方的 toolTokens 必须胜出（默认 0 曾经把它遮蔽）")
	}

	// ---- 5. toggles ----

	@Test
	fun `toggles remove sections and rebuild system from parts`() = runBlocking {
		val persona = "你是◆"
		val memory = "用户喜欢早上写代码"
		val todo = "别忘了交作业"
		val system = "基础提示\n\n$persona\n\n$memory\n\n$todo"
		val r = ContextBudget.build(
			ContextBudget.Input(
				history = listOf(msg("user", "hi")),
				system = system,
				systemParts = mapOf(
					ContextBudget.PartKey.PERSONA to persona,
					ContextBudget.PartKey.MEMORY to memory,
					ContextBudget.PartKey.TODO to todo,
				),
				toggles = mapOf(ContextBudget.PartKey.MEMORY to false),
			),
			ContextBudget.Config(),
		)
		assertTrue(!r.system.contains(memory), "被关掉的记忆段必须从 system 里删掉：${r.system}")
		assertTrue(r.system.contains(persona), "没关的段要留着")
		assertTrue(r.system.contains(todo))
	}

	@Test
	fun `missing system parts reports honestly instead of faking removal`() = runBlocking {
		val r = ContextBudget.build(
			ContextBudget.Input(
				history = listOf(msg("user", "hi")),
				system = "整段提示",
				systemParts = emptyMap(), // 没给分段
				toggles = mapOf(ContextBudget.PartKey.MEMORY to false),
			),
			ContextBudget.Config(),
		)
		assertEquals("整段提示", r.system, "没给分段就不许假装删掉（保持原样）")
	}

	@Test
	fun `history toggle off sends no history`() = runBlocking {
		val r = ContextBudget.build(
			ContextBudget.Input(
				history = listOf(msg("user", "x".repeat(100_000))),
				system = "s",
				toggles = mapOf(ContextBudget.PartKey.HISTORY to false),
			),
			ContextBudget.Config(maxTokens = 1000),
		)
		assertTrue(r.messages.isEmpty(), "关掉历史就不发历史")
	}

	@Test
	fun `summary line wording matches tiers`() {
		val base = ContextBudget.Manifest(
			emptyList(), 100, 100, 1000, 0.1, ContextBudget.Tier.NONE, false, false, 0,
		)
		assertEquals("10%", ContextBudget.summary(base))
		assertTrue(ContextBudget.summary(base.copy(tier = ContextBudget.Tier.SUMMARY, savedTokens = 500)).contains("已摘要中段（省 500 tokens）"))
		assertTrue(ContextBudget.summary(base.copy(tier = ContextBudget.Tier.FOLD, savedTokens = 300)).contains("已折叠中段"))
		assertTrue(ContextBudget.summary(base.copy(tier = ContextBudget.Tier.MICRO, savedTokens = 200)).contains("已压缩工具结果"))
		assertTrue(ContextBudget.summary(base.copy(degraded = true)).contains("摘要失败，已降级为折叠"))
	}
}
