package io.github.m0use001.planability.ai

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * **2026-12-24 重进会话缓存命中率丢失门**（用户实报：「重进会话把缓存命中率覆盖了，
 * 又显示不出来了」）。
 *
 * 病根：`ChatUiState.cacheHitPct` 是进程内内存态，重进会话/App 重启即归 -1 → 上下文面板
 * 的「最近一轮缓存命中」显示「暂无数据」。台账 usage.jsonl 有逐请求 tokensIn/cachedTokens，
 * `load()` 从那里读回最近一轮 main 请求的真实命中率。
 */
class UsageLedgerLastHitPctTest {

    private fun line(
        session: Long, slot: String, tin: Int?, cached: Int?, ts: Long = 1000
    ): String = buildString {
        append("{\"ts\":").append(ts)
        append(",\"session\":").append(session)
        append(",\"slot\":\"").append(slot).append('"')
        append(",\"model\":\"m\"")
        if (tin != null) append(",\"tokensIn\":").append(tin)
        if (cached != null) append(",\"cachedTokens\":").append(cached)
        append('}')
    }

    @Test
    fun `取该会话最后一条带缓存台账的main请求`() {
        val lines = listOf(
            line(1289, "main", 100_000, 90_000, ts = 1),
            line(1289, "main", 200_000, 40_000, ts = 2),   // 最近一条：20%
            line(283, "main", 50_000, 45_000, ts = 3),      // 别的会话不影响
        ).asSequence()
        assertEquals(20, UsageLedger.lastHitPct(lines, 1289))
        assertEquals(90, UsageLedger.lastHitPct(lines, 283))
    }

    @Test
    fun `摘要_起名等非main槽不计入`() {
        val lines = listOf(
            line(1, "main", 1000, 800, ts = 1),
            line(1, "summary", 500, 100, ts = 2),
        ).asSequence()
        assertEquals(80, UsageLedger.lastHitPct(lines, 1))
    }

    @Test
    fun `没上报cachedTokens的行跳过_不显示假0`() {
        val lines = listOf(
            line(1, "main", 1000, 800, ts = 1),
            line(1, "main", 500, null, ts = 2),   // 没上报 → 不是 0%
        ).asSequence()
        assertEquals(80, UsageLedger.lastHitPct(lines, 1))
        assertEquals(-1, UsageLedger.lastHitPct(sequenceOf(line(1, "main", 500, null)), 1))
    }

    @Test
    fun `空台账或坏行返回-1`() {
        assertEquals(-1, UsageLedger.lastHitPct(emptySequence(), 1))
        assertEquals(-1, UsageLedger.lastHitPct(sequenceOf("not json", ""), 1))
    }
}
