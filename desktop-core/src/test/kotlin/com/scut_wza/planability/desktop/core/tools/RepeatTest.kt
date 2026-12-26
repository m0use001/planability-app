package io.github.m0use001.planability.desktop.core.tools

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * repeat 跨端契约门（会红）。判据来自 `desktop/src/main/ai/recurrence.ts` 的既有行为
 * （Electron 侧 test/plan-life-tools.test.cjs 已钉过的语义），Kotlin 版必须逐条同结果。
 */
class RepeatTest {

	@Test
	fun `parse covers every documented head`() {
		assertEquals(Repeat.Kind.DAILY, Repeat.parse("daily")!!.kind)
		val weekly = Repeat.parse("weekly:1,3")!!
		assertEquals(Repeat.Kind.WEEKLY, weekly.kind)
		assertEquals(listOf(1, 3), weekly.weekdays)
		assertTrue(Repeat.parse("biweekly:5")!!.biweekly)
		assertEquals(Repeat.Kind.MONTHLY, Repeat.parse("monthly")!!.kind)
		val mw = Repeat.parse("monthlyW:2:3")!!
		assertTrue(mw.byWeekday)
		assertEquals(2, mw.nth)
		assertEquals(3, mw.monthWeekday)
		assertEquals(Repeat.Kind.YEARLY, Repeat.parse("yearly")!!.kind)
		assertEquals(14, Repeat.parse("interval:14")!!.intervalDays)
		assertNull(Repeat.parse("fortnightly"), "看不懂的必须返回 null 而不是猜")
		assertNull(Repeat.parse(""), "空串不是规则")
	}

	@Test
	fun `parse reads until segment`() {
		// 2026-12-31 的 epochDay
		val until = java.time.LocalDate.parse("2026-12-31").toEpochDay()
		val r = Repeat.parse("daily;until:$until")!!
		assertEquals("2026-12-31", r.until)
	}

	@Test
	fun `occurrences - daily and interval respect anchor phase`() {
		val daily = Repeat.parse("daily")!!
		assertEquals(
			listOf("2026-12-09", "2026-12-10", "2026-12-11"),
			Repeat.occurrences(daily, "2026-12-01", "2026-12-09", "2026-12-11"),
		)
		// interval:3 锚点 12-01 → 12-01/04/07/10；窗口 12-08..12-11 只出 12-10
		val every3 = Repeat.parse("interval:3")!!
		assertEquals(listOf("2026-12-10"), Repeat.occurrences(every3, "2026-12-01", "2026-12-08", "2026-12-11"))
	}

	@Test
	fun `occurrences - weekly skips days not selected`() {
		// 2026-12-09 是周三(3)；weekly:1,3 在 12-07..12-14 内 → 周一 12-07? 早于锚点→ 周三 12-09、周一 12-14
		val rule = Repeat.parse("weekly:1,3")!!
		assertEquals(
			listOf("2026-12-09", "2026-12-14"),
			Repeat.occurrences(rule, "2026-12-09", "2026-12-07", "2026-12-14"),
		)
	}

	@Test
	fun `occurrences - biweekly uses anchor week parity`() {
		val rule = Repeat.parse("biweekly:3")!!
		// 锚点 2026-12-09(周三)；两周后再一次 = 12-23；12-16 应缺席
		val got = Repeat.occurrences(rule, "2026-12-09", "2026-12-09", "2026-12-30")
		assertEquals(listOf("2026-12-09", "2026-12-23"), got)
	}

	@Test
	fun `occurrences - monthly clamps to month end`() {
		// 锚点 1-31 → 2 月应钳到 2-28（2026 非闰年）
		val rule = Repeat.parse("monthly")!!
		val got = Repeat.occurrences(rule, "2026-01-31", "2026-01-01", "2026-03-31")
		assertEquals(listOf("2026-01-31", "2026-02-28", "2026-03-31"), got)
	}

	@Test
	fun `occurrences - yearly clamps feb 29`() {
		val rule = Repeat.parse("yearly")!!
		// 锚点 2024-02-29（闰）→ 2025 应钳到 2-28
		val got = Repeat.occurrences(rule, "2024-02-29", "2025-01-01", "2025-12-31")
		assertEquals(listOf("2025-02-28"), got)
	}

	@Test
	fun `occurrences stop at until`() {
		val until = java.time.LocalDate.parse("2026-12-10").toEpochDay()
		val rule = Repeat.parse("daily;until:$until")!!
		assertEquals(
			listOf("2026-12-09", "2026-12-10"),
			Repeat.occurrences(rule, "2026-12-09", "2026-12-09", "2026-12-20"),
		)
	}

	@Test
	fun `paramOf three exits`() {
		assertEquals(Repeat.RepeatParam(), Repeat.paramOf(null, null), "没提 repeat → 不改")
		assertTrue(Repeat.paramOf("none", null).clear, "none → 明确取消")
		assertTrue(Repeat.paramOf("不重复", null).clear)
		val err = Repeat.paramOf("fortnightly", null).error
		assertNotNull(err); assertTrue(err!!.contains(Repeat.SYNTAX), "报错要带可用语法")
		val ok = Repeat.paramOf("daily", "2026-12-31")!!
		assertTrue(ok.rule!!.startsWith("daily;until:"), "repeat_until 要换算成 until:<epochDay>")
	}

	@Test
	fun `describeCompact wording matches electron`() {
		assertEquals("每天", Repeat.describeCompact(Repeat.parse("daily")!!, "2026-12-09"))
		assertEquals("每周一、三", Repeat.describeCompact(Repeat.parse("weekly:1,3")!!, "2026-12-09"))
		assertEquals("每两周 周三", Repeat.describeCompact(Repeat.parse("biweekly")!!, "2026-12-09"))
		assertEquals("每月 9 日", Repeat.describeCompact(Repeat.parse("monthly")!!, "2026-12-09"))
		assertEquals("每月第2个周三", Repeat.describeCompact(Repeat.parse("monthlyW:2:3")!!, "2026-12-09"))
		assertEquals("每 14 天", Repeat.describeCompact(Repeat.parse("interval:14")!!, "2026-12-09"))
	}

	@Test
	fun `text returns empty for non repeating`() {
		assertEquals("", Repeat.text(null, "2026-12-09"))
		assertEquals("", Repeat.text("", "2026-12-09"))
		assertEquals("", Repeat.text("garbage", "2026-12-09"))
		assertTrue(Repeat.text("daily", "2026-12-09").contains("[重复:每天]"))
	}
}
