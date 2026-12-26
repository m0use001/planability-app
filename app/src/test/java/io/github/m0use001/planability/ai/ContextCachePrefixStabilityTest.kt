package io.github.m0use001.planability.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 前缀缓存稳定性守卫（2026-12-23，◆/283 台账实锤后的根治）。
 *
 * 病根：旧 `capHistory` 每轮从头上砍到恰好 ≤ 预算——超预算会话每轮新增几条消息
 * 就再砍几条，**每一轮请求的历史头部都不同**，provider 前缀缓存在 system 之后
 * 立刻断掉：真机 31 万 token 历史每轮全价重算，cachedTokens 永远卡在
 * 4,736 / 4,992 ≈ system 大小（命中率 1.3%）。修 toolsHash / 时间戳都治不了——
 * 截断策略与缓存机制的结构性冲突。
 *
 * 新策略：头部锚定（`capHistoryStableHead`），预算内整段保留（前缀与上一轮
 * 逐字节相同），超预算才一次砍回 75%。两次砍头之间缓存吃满。
 *
 * 本测试**不发任何 API 请求**：纯 JVM 模拟 60 轮增长会话，断言
 * ①每轮 ≤ 预算 ②未砍头轮前缀逐字节稳定 ③砍头轮占比小 ④前缀命中代理指标达标
 * ⑤旧算法在同一模拟里**必违反**②（证明这套测试真能抓住旧病，不是假绿）。
 */
class ContextCachePrefixStabilityTest {

    /** 造一条估算 ≥ targetTokens 的消息（estTokens 口径随内容变，循环垫到达标；测试只依赖相对大小）。 */
    private fun msg(role: String, targetTokens: Int): ChatApiMessage {
        var m = ChatApiMessage(role, "x".repeat(targetTokens * 3))
        while (estApiMessageTokens(m) < targetTokens) {
            m = m.copy(content = m.content + "x".repeat(targetTokens))
        }
        return m
    }

    private fun tokensOf(list: List<ChatApiMessage>): Int = list.sumOf { estApiMessageTokens(it) }

    /** 两条序列的最长公共前缀 token 数（缓存命中的代理度量）。 */
    private fun commonPrefixTokens(prev: List<ChatApiMessage>, cur: List<ChatApiMessage>): Int {
        var n = 0
        for (i in prev.indices) {
            if (i >= cur.size || prev[i] != cur[i]) break
            n += estApiMessageTokens(prev[i])
        }
        return n
    }

    /**
     * 模拟 N 轮增长：每轮追加 user+assistant 两条消息，按真实调用方式走
     * `capHistoryStableHead`（锚 id ↔ 下标换算与 assemble 一致）。
     * 返回 (每轮结果, 每轮是否砍头)。
     */
    private fun simulateStable(turns: Int, budget: Int, perTurnTokens: Int): Pair<List<List<ChatApiMessage>>, List<Boolean>> {
        val full = ArrayList<ChatApiMessage>()
        val ids = ArrayList<Long>()
        var nextId = 1L
        var anchorId = -1L
        val results = ArrayList<List<ChatApiMessage>>()
        val cuts = ArrayList<Boolean>()
        for (t in 1..turns) {
            full += msg("user", perTurnTokens / 2)
            ids += nextId++
            full += msg("assistant", perTurnTokens - perTurnTokens / 2)
            ids += nextId++
            val keepFromIdx = if (anchorId > 0) ids.indexOfFirst { it == anchorId }.takeIf { it >= 0 } ?: -1 else -1
            var recutIdx = -1
            val kept = ContextEngine.capHistoryStableHead(full, budget, keepFromIdx) { recutIdx = it }
            if (recutIdx >= 0) {
                anchorId = ids[recutIdx]
                cuts += true
            } else cuts += false
            results += kept.toList()   // 快照：预算内返回的是 all 本引用，不复制会被后续轮污染
        }
        return results to cuts
    }

    @Test
    fun `多轮增长 每轮不超预算 未砍头轮前缀逐字节稳定`() {
        val budget = 60_000
        val (results, cuts) = simulateStable(turns = 60, budget = budget, perTurnTokens = 2_000)
        for ((i, kept) in results.withIndex()) {
            assertTrue("第 ${i + 1} 轮超预算：${tokensOf(kept)} > $budget", tokensOf(kept) <= budget)
        }
        for (i in 1 until results.size) {
            if (!cuts[i]) {
                val prev = results[i - 1]
                val cur = results[i]
                assertTrue(
                    "第 ${i + 1} 轮未砍头但前缀变了（头部锚定失效）",
                    cur.size >= prev.size && cur.take(prev.size) == prev,
                )
            }
        }
        val cutCount = cuts.count { it }
        assertTrue("60 轮砍头 $cutCount 次太频繁（余量 25% 应支撑十几轮）", cutCount <= 12)
    }

    @Test
    fun `多轮增长 前缀命中代理指标 达标`() {
        val budget = 60_000
        val (results, _) = simulateStable(turns = 60, budget = budget, perTurnTokens = 2_000)
        var hit = 0L
        var total = 0L
        for (i in 1 until results.size) {
            hit += commonPrefixTokens(results[i - 1], results[i])
            total += tokensOf(results[i])
        }
        val ratio = hit.toFloat() / total
        assertTrue("前缀命中代理 $ratio 低于 0.70", ratio >= 0.70f)
    }

    @Test
    fun `旧算法同一模拟必违反前缀稳定性 这门真能抓旧病`() {
        val budget = 60_000
        val full = ArrayList<ChatApiMessage>()
        val results = ArrayList<List<ChatApiMessage>>()
        repeat(60) {
            full += msg("user", 1_000)
            full += msg("assistant", 1_000)
            results += ContextEngine.capHistory(full, budget)
        }
        var violations = 0
        for (i in 1 until results.size) {
            val prev = results[i - 1]
            val cur = results[i]
            if (!(cur.size >= prev.size && cur.take(prev.size) == prev)) violations++
        }
        assertTrue("旧 capHistory 在超预算模拟里必然破坏前缀稳定性（违反 $violations 轮）", violations > 0)
    }

    @Test
    fun `锚无效且预算内 全保留`() {
        val all = listOf(msg("user", 100), msg("assistant", 100))
        var recut = -1
        val kept = ContextEngine.capHistoryStableHead(all, 60_000, -1) { recut = it }
        assertEquals(all, kept)
        assertEquals(-1, recut)
    }

    @Test
    fun `锚有效且预算内 从锚开始保留`() {
        val all = listOf(msg("user", 100), msg("assistant", 100), msg("user", 100))
        var recut = -1
        val kept = ContextEngine.capHistoryStableHead(all, 60_000, 1) { recut = it }
        assertEquals(all.drop(1), kept)
        assertEquals(-1, recut)
    }

    @Test
    fun `单组超过砍回预算 兜底不返回空且不超预算`() {
        val giant = msg("assistant", 50_000)
        val all = listOf(msg("user", 1_000), giant, msg("user", 100))
        var recut = -1
        val kept = ContextEngine.capHistoryStableHead(all, 20_000, -1) { recut = it }
        assertTrue("兜底路径不得返回空", kept.isNotEmpty())
        assertTrue("兜底路径不得超预算", tokensOf(kept) <= 20_000)
    }
}
