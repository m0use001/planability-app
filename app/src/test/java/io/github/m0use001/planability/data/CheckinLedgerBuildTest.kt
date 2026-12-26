package io.github.m0use001.planability.data

import io.github.m0use001.planability.core.AppTime
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CheckinLedger.build]「没过完的日子不判欠」（2026-12-14 加）。
 *
 * 用户实测：常驻待办开始日设在明天（12-15），今天卡片立刻显示「欠1天·未完成1」——
 * ledgerRange 的 maxOf 把终点抬回未来那天，而 build 的 PENDING 豁免只覆盖「今天」，
 * 未来天直接判成 MISSED。双修：
 * ① ledgerRange 不再 maxOf（未来开始+无打卡史 → start>end → 空账本）；
 * ② build 把今天**及未来**一律 PENDING（兜底其他调用方传进未来天）。
 */
class CheckinLedgerBuildTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun `未来天不判欠，与今天一样单列 PENDING`() {
        val today = LocalDate.of(2026, 12, 14)
        val days = CheckinLedger.build(
            today.minusDays(1), today.plusDays(2), emptyMap(), zone = zone, today = today
        )
        val states = days.associate { it.date to it.state }
        assertEquals("昨天没打才算欠", CheckinDay.MISSED, states[AppTime.dayKey(today.minusDays(1))])
        assertEquals(CheckinDay.PENDING, states[AppTime.dayKey(today)])
        assertEquals("明天（未来）不能算欠", CheckinDay.PENDING, states[AppTime.dayKey(today.plusDays(1))])
        assertEquals(CheckinDay.PENDING, states[AppTime.dayKey(today.plusDays(2))])
        assertEquals(1, CheckinLedger.missedCount(days))
    }

    @Test
    fun `开始日晚于结束日返回空账本（未来开始日=还没有欠账）`() {
        val today = LocalDate.of(2026, 12, 14)
        // 这就是修复前 ledgerRange 造出来的区间（start=明天 > end=今天 被 maxOf 夹成单天）
        assertTrue(
            CheckinLedger.build(today.plusDays(1), today, emptyMap(), zone = zone, today = today).isEmpty()
        )
    }

    @Test
    fun `未来开始日且无打卡史 = 空区间（不得 maxOf 抬回未来造欠账）`() {
        val today = LocalDate.of(2026, 12, 14)
        val todo = Todo(
            id = 1, title = "制定下一天的计划",
            date = AppTime.dayKey(today.plusDays(1)),
            permanent = true, createdAt = AppTime.dayKey(today)
        )
        val (start, end) = CheckinLedger.range(todo, firstCheck = null, today = today)
        assertTrue("start(明天) 必须 > end(今天) → build 空账本", start.isAfter(end))
        // 有打卡史时锚点滚到未来也不该丢历史：起点=首打卡
        val (s2, e2) = CheckinLedger.range(todo, firstCheck = AppTime.dayKey(today.minusDays(3)), today = today)
        assertEquals(today.minusDays(3), s2)
        assertEquals(today, e2)
    }

    @Test
    fun `PENDING 不进完成率分母`() {
        val today = LocalDate.of(2026, 12, 14)
        val checkedToday = AppTime.dayKey(today)
        // 昨天欠 + 今天/明天未打：分母只有昨天 → 0 分；PENDING 不得稀释也不得充数
        val days = CheckinLedger.build(
            today.minusDays(1), today.plusDays(1),
            mapOf(checkedToday to checkedToday), zone = zone, today = today
        )
        assertEquals(1, CheckinLedger.missedCount(days))
        assertEquals("今天打了不该算补交", 0, CheckinLedger.lateCount(days))
        // 分母=昨天(MISSED,0)+今天(DONE,100) → 50；若 PENDING(credit=0) 混进分母会变 33
        assertEquals(50, CheckinLedger.rate(days))
    }
}
