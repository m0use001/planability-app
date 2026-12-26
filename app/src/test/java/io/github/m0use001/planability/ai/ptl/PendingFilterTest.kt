package io.github.m0use001.planability.ai.ptl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v55 中枢批量能力：草稿筛选谓词。
 *
 * 背景（真机数据）：1360 条待处理的 createdAt 全在 11 月（信息提取批量产生），
 * 所以「某月」只能按 timeText 里的事件日期判；无时间描述的 540 条一律不算命中某月。
 */
class PendingFilterTest {

    @Test
    fun `月份归一_三种写法都认`() {
        assertEquals("10", PendingFilter.normMonth("10"))
        assertEquals("10", PendingFilter.normMonth("10月"))
        assertEquals("10", PendingFilter.normMonth("2026-10"))
        assertEquals("09", PendingFilter.normMonth("9"))
        assertEquals("09", PendingFilter.normMonth(" 9月 "))
        assertNull("空串不认", PendingFilter.normMonth(""))
        assertNull("非月份不认", PendingFilter.normMonth("十月"))
        assertNull("越界月份不认", PendingFilter.normMonth("13月x"))
    }

    @Test
    fun `时间描述按月命中_覆盖真机写法`() {
        val oct = "10"
        assertTrue(PendingFilter.timeTextInMonth("10月24日（周六）", oct))
        assertTrue(PendingFilter.timeTextInMonth("2026年10月10日 17:00前", oct))
        assertTrue(PendingFilter.timeTextInMonth("10月21日 21:00", oct))
        assertTrue(PendingFilter.timeTextInMonth("10/24", oct))
        assertTrue(PendingFilter.timeTextInMonth("2026-10-11", oct))
        assertTrue("2026年10月 里的 10月", PendingFilter.timeTextInMonth("2026年10月5日", oct))
    }

    @Test
    fun `时间描述按月_不误伤`() {
        val oct = "10"
        assertFalse("9 月不算 10 月", PendingFilter.timeTextInMonth("9月28日", oct))
        assertFalse("11 月不算 10 月", PendingFilter.timeTextInMonth("11月10日", oct))
        assertFalse("无时间不算命中某月", PendingFilter.timeTextInMonth("", oct))
        assertFalse("单号 1/10 不误判为 10 月", PendingFilter.timeTextInMonth("第1/10组", oct))
        assertFalse("110月不误判", PendingFilter.timeTextInMonth("110月", oct))
    }

    @Test
    fun `九月在真机数据里就是零命中`() {
        // 真机 2026-11-11 实测：pending 里 timeText 含 9 月的 = 0 条（全 10/11 月 + 540 无时间）
        assertTrue(PendingFilter.timeTextInMonth("9月28日", PendingFilter.normMonth("9")!!))
        assertFalse(PendingFilter.timeTextInMonth("10月28日", PendingFilter.normMonth("9")!!))
    }

    @Test
    fun `has_time三态`() {
        assertEquals(true, PendingFilter.normTriState("true"))
        assertEquals(false, PendingFilter.normTriState("FALSE"))
        assertNull(PendingFilter.normTriState(""))
        assertNull(PendingFilter.normTriState("随便"))
    }

    @Test
    fun `首个日期解析_覆盖真机写法`() {
        val y = 2026
        assertEquals(java.time.LocalDate.of(2026, 10, 10), PendingFilter.firstDateInText("2026年10月10日 17:00", y))
        assertEquals(java.time.LocalDate.of(2026, 10, 24), PendingFilter.firstDateInText("10月24日（周六）", y))
        assertEquals(java.time.LocalDate.of(2026, 11, 8), PendingFilter.firstDateInText("11/8", y))
        assertEquals(java.time.LocalDate.of(2026, 11, 9), PendingFilter.firstDateInText("11月9日 9:00-17:00", y))
        assertEquals(java.time.LocalDate.of(2026, 10, 16), PendingFilter.firstDateInText("10月16日截止", y))
        // 上/中/下旬 → 5/15/25
        assertEquals(java.time.LocalDate.of(2026, 11, 5), PendingFilter.firstDateInText("11月上旬", y))
        assertEquals(java.time.LocalDate.of(2026, 11, 25), PendingFilter.firstDateInText("11月下旬", y))
        // 仅月份 → 该月 1 号
        assertEquals(java.time.LocalDate.of(2026, 11, 1), PendingFilter.firstDateInText("11月起", y))
        // 解析不到 → null
        assertNull(PendingFilter.firstDateInText("尽快", y))
        assertNull(PendingFilter.firstDateInText("测评后", y))
        assertNull(PendingFilter.firstDateInText("", y))
    }

    /**
     * 2026-12-07 用户反馈「#1852-#1857 没法确认哪条对应周三」——真机草稿的 timeText 实际形状
     * 是「日期 + 时段 + 重复尾缀」三段拼接（`12/13 16:00 [重复:每周日]`），
     * 不是干净的「11月9日 9:00-17:00」。pending_query 的日期标注靠 firstDateInText，
     * 必须在这种形状上只取首段日期、不被时段 `16:00` 与重复尾缀干扰。
     *
     * 数据取自真机 pending_items 1852–1857（2026-12-08 只读快照）。
     */
    @Test
    fun `重复尾缀的真机形状也能解析出正确日期`() {
        val y = 2026
        // 日期→星期与重复尾缀一致（12-08=周二 … 12-13=周日）
        assertEquals(java.time.LocalDate.of(2026, 12, 8), PendingFilter.firstDateInText("12/8 16:10 [重复:每周二]", y))
        assertEquals(java.time.LocalDate.of(2026, 12, 9), PendingFilter.firstDateInText("12/9 18:00 [重复:每周三]", y))
        assertEquals(java.time.LocalDate.of(2026, 12, 10), PendingFilter.firstDateInText("12/10 16:10 [重复:每周四]", y))
        assertEquals(java.time.LocalDate.of(2026, 12, 11), PendingFilter.firstDateInText("12/11 16:10 [重复:每周五]", y))
        assertEquals(java.time.LocalDate.of(2026, 12, 12), PendingFilter.firstDateInText("12/12 16:00 [重复:每周六]", y))
        assertEquals(java.time.LocalDate.of(2026, 12, 13), PendingFilter.firstDateInText("12/13 16:00 [重复:每周日]", y))
        // 时段 16:00 不能被当成日期（首段日期在它前面）
        assertEquals(java.time.LocalDate.of(2026, 12, 13), PendingFilter.firstDateInText("12/13 16:00 [重复:每周日]", y))
    }

    @Test
    fun `边界日解析`() {
        val today = java.time.LocalDate.of(2026, 11, 22)
        assertEquals(java.time.LocalDate.of(2026, 11, 15), PendingFilter.parseDay("2026-11-15", today))
        assertEquals(java.time.LocalDate.of(2026, 11, 15), PendingFilter.parseDay("11-15", today))
        assertEquals(java.time.LocalDate.of(2026, 11, 15), PendingFilter.parseDay("11月15日", today))
        assertEquals(today, PendingFilter.parseDay("今天", today))
        assertEquals(java.time.LocalDate.of(2026, 11, 21), PendingFilter.parseDay("昨天", today))
        assertNull(PendingFilter.parseDay("", today))
        assertNull(PendingFilter.parseDay("胡说", today))
    }

    @Test
    fun `日期区间过滤语义_早于某日只清过期`() {
        // 模拟真机 11 月：3 日已过期、20 日还有效；before=11-15 应只命中 3 日那条
        val y = 2026
        val cut = java.time.LocalDate.of(2026, 11, 15)
        val early = PendingFilter.firstDateInText("11月3日", y)!!
        val late = PendingFilter.firstDateInText("11月20日", y)!!
        assertTrue(early.isBefore(cut))
        assertFalse(late.isBefore(cut))
    }
}
