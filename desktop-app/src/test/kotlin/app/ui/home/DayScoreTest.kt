package app.ui.home

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 日评分公式门（与手机 `HomeCards.kt scoreBreakdown` 逐字同式，phone-c 2026-12-19）。
 * 植入故障验证：把「整数段扣分」改成按分钟线性 → 下面期望值会红。
 */
class DayScoreTest {

    @Test
    fun `no todos scores zero`() {
        val s = scoreOf(total = 0, done = 0, screenMinutes = null)
        assertEquals(0f, s.rate)
        assertEquals(0, s.score)
    }

    @Test
    fun `completion rate is score when no penalty`() {
        val s = scoreOf(total = 4, done = 3, screenMinutes = 100)
        assertEquals(0.75f, s.rate)
        assertEquals(75, s.score)
        assertEquals(0, s.screenPenalty)
    }

    @Test
    fun `screen over limit penalises per full 30 minutes only`() {
        // 上限 480：540 → 超 60 → 扣 2 段 × 2 分 = 4；570 → 超 90 → 仍 3 段 × 2 = 6
        assertEquals(4, scoreOf(total = 1, done = 1, screenMinutes = 540).screenPenalty)
        assertEquals(6, scoreOf(total = 1, done = 1, screenMinutes = 570).screenPenalty)
        // 收分夹 0..100：完成率 50 − 扣 10 → 40
        assertEquals(40, scoreOf(total = 2, done = 1, screenMinutes = 630).score)
    }

    @Test
    fun `missing sleep is not a penalty`() {
        // 桌面没有睡眠来源：null = 不扣分（绝不能当 0 分钟去扣）
        assertEquals(0, scoreOf(total = 1, done = 1, screenMinutes = null, sleepMinutes = null).sleepPenalty)
        // 有睡眠且不足：420 目标 - 330 = 90 短 → 3 段 × 2 = 6
        assertEquals(6, scoreOf(total = 1, done = 1, screenMinutes = null, sleepMinutes = 330).sleepPenalty)
    }

    @Test
    fun `score never goes negative`() {
        // 超 1800 分钟 = 60 段 × 2 = 扣 120 > 完成率 100 → 夹到 0
        assertEquals(0, scoreOf(total = 1, done = 1, screenMinutes = 480 + 1800).score)
    }
}
