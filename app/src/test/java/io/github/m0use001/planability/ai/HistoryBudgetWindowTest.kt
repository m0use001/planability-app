package io.github.m0use001.planability.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **历史预算 / 滚动摘要阈值跟模型窗口走**（2026-12-18）。
 *
 * 用户：「我用的 1M 的 deepseek flash 为啥假定我必须自动压缩啊」。
 *
 * 取证：`ContextEngine.MAX_HISTORY_TOKENS` 写死 12000、`SUMMARY_THRESHOLD_TOKENS` 写死 2800，
 * 还有一条「未摘要 ≥12 条消息就跑摘要」的**绝对**触发条件 —— 三者都与模型窗口无关。
 * 于是 1M 窗口的 deepseek-flash 也只给 12K 历史、十几条消息就被滚动摘要替换掉
 * （真机◆ 的 4.4/4.5 之争就是这么来的）。
 *
 * 修：窗口 / 4 给历史（夹 12K..200K），阈值为历史预算的 3/4（地板 2800），
 * 去掉「≥12 条消息」的绝对触发；单次摘要输入再封顶 30K（积压分几轮消化）。
 */
class HistoryBudgetWindowTest {

    // ---------- 1) 历史预算按窗口推导 ----------

    @Test
    fun `1M 窗口给 333K 历史预算`() {
        assertEquals(
            "1M 窗口（deepseek-flash）给 1/3=333K 历史预算（2026-12-21 从 200K 放宽；用户'19 万 token 就预算截断 669 条，不需要紧控'）",
            1_000_000 / 3, ContextEngine.defaultHistoryBudget(1_000_000)
        )
        // 用户实测 189863 token 的历史在 333K 预算下不该被裁
        assertTrue(
            "19 万 token 的历史必须能整段进 1M 窗口（旧 200K 顶会裁 669 条）",
            189_863 < ContextEngine.defaultHistoryBudget(1_000_000)
        )
    }

    @Test
    fun `128K 窗口给 42K，32K 窗口落回 12K 地板`() {
        assertEquals(128_000 / 3, ContextEngine.defaultHistoryBudget(128_000))
        assertEquals(
            "小窗口不该被放大（32K/4=8K < 12K 地板）",
            ContextEngine.MAX_HISTORY_TOKENS, ContextEngine.defaultHistoryBudget(32_000)
        )
        assertEquals(
            "未知窗口（0）不许给出负预算",
            ContextEngine.MAX_HISTORY_TOKENS, ContextEngine.defaultHistoryBudget(0)
        )
    }

    // ---------- 2) 摘要阈值按预算推导 ----------

    @Test
    fun `1M 窗口要 250K token 才触发摘要`() {
        val budget = ContextEngine.defaultHistoryBudget(1_000_000)
        assertEquals(
            "1M 窗口的摘要阈值必须是历史预算的 3/4（333K→250K）—— 2800 那种绝对阈值会让普通会话每轮都被压",
            budget * 3 / 4, ContextEngine.summaryThreshold(budget)
        )
    }

    @Test
    fun `小预算也保住 2800 地板`() {
        assertEquals(
            "预算 2000 时阈值不能低于 2800 地板（不然刚开场就压）",
            2800, ContextEngine.summaryThreshold(2000)
        )
    }

    @Test
    fun `普通会话规模远在阈值之下`() {
        // 真机会话 288：134 条 / 143K 字符 ≈ 50K token 上下 → 1M 窗口下不该被自动摘要
        val budget = ContextEngine.defaultHistoryBudget(1_000_000)
        val threshold = ContextEngine.summaryThreshold(budget)
        assertTrue("常见会话（50K token）不该触发自动摘要", 50_000 < threshold)
    }

    // ---------- 3) 单次摘要输入封顶（大积压分轮消化） ----------

    @Test
    fun `摘要输入只取最旧的前缀且不超过预算`() {
        // 10 条 × 10K token = 100K；预算 30K → 只取前 3 条
        val items = (1..10).toList()
        val slice = summarySlice(items, 30_000) { 10_000 }
        assertEquals("应取最旧的前缀 3 条", listOf(1, 2, 3), slice)
    }

    @Test
    fun `单条就超预算也要至少取一条`() {
        val slice = summarySlice(listOf(1, 2, 3), 1_000) { 5_000 }
        assertEquals("一条都取不出会死循环（锚点不动），必须至少取 1 条", listOf(1), slice)
    }

    @Test
    fun `空列表返回空`() {
        assertTrue(summarySlice(emptyList<Int>(), 30_000) { 1 }.isEmpty())
    }

    // ---------- 4) 源码级：不许再写死阈值 ----------

    @Test
    fun `滚动摘要不再用写死的 2800 或 12 条绝对触发`() {
        val src = java.io.File("app/src/main/java/io/github/m0use001/planability/ai/ChatEngine.kt")
            .takeIf { it.exists() }?.readText() ?: ""
        if (src.isEmpty()) return
        assertFalse(
            "又出现「≥12 条消息就跑摘要」的绝对触发 —— 1M 窗口模型也被迫压缩",
            src.contains("older.size < SUMMARY_MIN_MESSAGES")
        )
        assertTrue(
            "摘要阈值没走按窗口推导的 summaryThreshold",
            src.contains("ContextEngine.summaryThreshold(")
        )
        assertTrue(
            "摘要输入没做 30K 封顶（大积压一次全喂会超压缩模型上下文）",
            src.contains("summarySlice(olderAll, SUMMARY_INPUT_TOKENS)")
        )
    }
}
