package io.github.m0use001.planability.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **2026-12-24「换短窗口模型后永久截断上下文」自愈门**（用户实报：
 * 「上下文莫名其妙给我截断，就算不小心换了一个上下文太短的模型也不应该永久截断」）。
 *
 * 病根两处：
 * ① 新 API 模型名没登记 → contextWindowOf 掉 32K 兜底 → 历史预算压到 12K 下限；
 * ② capHistoryStableHead 把那次狠砍的首条消息 id 写进 KV `ctx.headKeep:<sid>`，
 *    换回大窗口模型后锚点仍在 → 上千条历史永远回不来。
 *
 * 本测试钉住自愈判据：窗口变大 / 存量坏锚都清锚，预算不变时不动锚（缓存稳定性不破坏）。
 */
class ContextAnchorRecoveryTest {

    @Test
    fun `预算变大_清旧锚`() {
        assertTrue(ContextEngine.shouldClearHeadAnchor(12_000, 333_000, 35_000))
    }

    @Test
    fun `存量坏锚_锚后段远小于当前预算75pct_清锚`() {
        // ◆：12K 预算下砍到 ~9K，修复窗口后预算 333K，9K << 250K
        assertTrue(ContextEngine.shouldClearHeadAnchor(null, 333_000, 9_000))
    }

    @Test
    fun `预算不变_锚后段落在75到100pct_保留锚护缓存稳定`() {
        assertFalse(ContextEngine.shouldClearHeadAnchor(333_000, 333_000, 250_000))
        assertFalse(ContextEngine.shouldClearHeadAnchor(333_000, 333_000, 330_000))
        assertFalse(ContextEngine.shouldClearHeadAnchor(null, 333_000, 260_000))
    }

    @Test
    fun `预算变小_也保留现有锚不主动砍历史`() {
        assertFalse(ContextEngine.shouldClearHeadAnchor(333_000, 12_000, 9_000))
    }
}
