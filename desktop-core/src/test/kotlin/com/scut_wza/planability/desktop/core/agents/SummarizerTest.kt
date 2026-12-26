package io.github.m0use001.planability.desktop.core.agents

import io.github.m0use001.planability.desktop.core.context.ContextBudget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * P3 worker 槽摘要门（全部会红）—— Electron `summarize.ts` 直译对账：
 * - 逐条截断 + 总量封顶 + 截断要说明（27k token 的中段自己装不进预算）；
 * - 工具结果带短标记（分得清「读过文件」和「写过文件」）；
 * - **摘要永不抛**：失败/空串都回 ''，budget 回落折叠层（失败绝不能丢对话）；
 * - 摘要截到 2000 字上限。
 */
class SummarizerTest {

	private val msg = { role: String, content: String -> ContextBudget.Message(role = role, content = content) }

	@Test
	fun `render clips per turn and caps total`() {
		val (text, clipped) = Summarizer.renderForSummary(
			listOf(msg("user", "a".repeat(2000)), msg("tool", "b".repeat(2000)))
		)
		assertTrue(clipped, "逐条超 1500 必须标记截断")
		assertTrue(text.contains("…（本条已截断）"))
		assertTrue(text.contains("【工具结果】"), "工具结果要有短标记")
		assertFalse(text.contains("【助手】"), "没有助手消息不该出现该标签")
	}

	@Test
	fun `render caps total input with marker`() {
		val many = (1..30).map { msg("user", "x".repeat(2000)) } // 30×2000 > 24k
		val (text, clipped) = Summarizer.renderForSummary(many)
		assertTrue(clipped)
		assertTrue(text.contains("…（更早的内容因长度限制未纳入摘要）"), "总量封顶要说明")
		// 后面的消息还在（封顶从更早处截，剩余条目保留——Electron 同款：按序累计，超了就停）
		assertTrue(text.length <= 26_000, "总长不应失控")
	}

	@Test
	fun `summary prompt notes clipping`() {
		val a = Summarizer.summaryPrompt("T", clipped = false)
		val b = Summarizer.summaryPrompt("T", clipped = true)
		assertTrue(a.contains("以下是本次对话的较早部分：") && !a.contains("被截断"))
		assertTrue(b.contains("部分内容因长度限制被截断"), "被截的输入要在 prompt 里说明")
	}

	@Test
	fun `make never throws and trims to cap`() = runBlocking {
		// call 抛异常 → ''（budget 回落折叠层）
		val boom = Summarizer.make { _, _ -> throw RuntimeException("net down") }
		assertEquals("", boom(listOf(msg("user", "hi"))))

		// 空返回 → ''
		val empty = Summarizer.make { _, _ -> "  " }
		assertEquals("", empty(listOf(msg("user", "hi"))))

		// 正常：截到 2000 上限
		val long = "s".repeat(3000)
		val ok = Summarizer.make { _, _ -> long }
		assertEquals(Summarizer.MAX_SUMMARY_CHARS, ok(listOf(msg("user", "hi"))).length)
	}

	@Test
	fun `make feeds prompt through the call`() = runBlocking {
		var seenSystem = ""
		var seenUser = ""
		Summarizer.make { system, user -> seenSystem = system; seenUser = user; "摘要" }(
			listOf(msg("user", "第一句"), msg("assistant", "答"))
		)
		assertTrue(seenSystem.contains("看不到原始记录"), "系统提示要说明摘要目的")
		assertTrue(seenUser.contains("【用户】第一句") && seenUser.contains("【助手】答"), seenUser)
	}
}
