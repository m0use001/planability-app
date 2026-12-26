package io.github.m0use001.planability.ai

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-12-22 用户第三次点名「缓存命中率」的守卫（真机会话 283 实证：22 连发全部
 * 只命中 ~4,992 token ≈ 静态 system，tools 块每轮变字节 → 24.6 万 token 历史
 * 每轮全价重 prefill，一小时烧 534 万 input）。
 *
 * 钉两条根修：
 * ① ◆ 的 ◆ 活体门控**只参与首轮判定**，绝不进每轮链路；
 * ② 冻结集**落盘**，进程重启沿用（冷启动重路由 = tools 变 = 整段历史 miss）。
 */
class StickyToolsFreezeGuardTest {

    private fun src(rel: String): String =
        listOf(rel, "app/$rel").mapNotNull { p ->
            runCatching { Files.readString(java.nio.file.Path.of(p)) }.getOrNull()
        }.firstOrNull() ?: error("找不到 $rel")

    // ---------- 纯决策函数 ----------

    @Test
    fun firstTurnGatesShellExecOnce() {
        val allowed = setOf("web_search", "◆", "note_read") + ToolRouterFloorStub
        val withShell = StickyToolSet.freezeDecision(
            persisted = null, routed = setOf("web_search", "◆"),
            allowed = allowed, floor = ToolRouterFloorStub, shellReady = true,
        )
        assertTrue("首轮 ◆ 就绪必须带上 ◆", "◆" in withShell)
        val noShell = StickyToolSet.freezeDecision(
            persisted = null, routed = setOf("web_search", "◆"),
            allowed = allowed, floor = ToolRouterFloorStub, shellReady = false,
        )
        assertFalse("首轮 binder 不通必须摘掉 ◆（模型看不见才不会反复重试）", "◆" in noShell)
    }

    @Test
    fun frozenSetSurvivesShellFlappingAndReboot() {
        // 首轮：shell 就绪 → 冻结集含 ◆
        val allowed = setOf("web_search", "◆", "note_read") + ToolRouterFloorStub
        val turn1 = StickyToolSet.freezeDecision(
            persisted = null, routed = setOf("web_search", "◆"),
            allowed = allowed, floor = ToolRouterFloorStub, shellReady = true,
        )
        // 第二轮：binder 抖死（shellReady=false）——冻结集**不得**变化，
        // 否则 tools 字节变 → 整段历史失去前缀缓存（本次事故的确切机制之一）
        val turn2 = StickyToolSet.freezeDecision(
            persisted = turn1, routed = null,
            allowed = allowed, floor = ToolRouterFloorStub, shellReady = false,
        )
        assertEquals("冻结后 shell 活体状态不得再改 tools 集（缓存命门的根）", turn1, turn2)
        // 第三轮：进程重启后从盘上恢复同一集合——仍不得变
        val turn3 = StickyToolSet.freezeDecision(
            persisted = turn1, routed = setOf("note_read"), // 就算路由给出别的也一样
            allowed = allowed, floor = ToolRouterFloorStub, shellReady = true,
        )
        assertEquals("冷启动必须沿用持久化冻结集（重路由=每轮 miss）", turn1, turn3)
    }

    @Test
    fun allowedShrinkStillApplies() {
        // 域/插件真实关闭（allowed 变小）→ 冻结集取交后必须生效（合法的缓存失效）
        val turn = StickyToolSet.freezeDecision(
            persisted = setOf("web_search", "◆"), routed = null,
            allowed = setOf("web_search"), floor = emptySet(), shellReady = false,
        )
        assertEquals(setOf("web_search"), turn)
    }

    @Test
    fun overflowClampsToDeterministicFloor() {
        // 真机 1371 实证：首轮弱信号冻结全量（>MAX）后，旧代码的溢出分支按**当轮提问**
        // 重路由 → 每个强信号轮 tools 都变。溢出必须钳到与提问无关的确定集。
        val allowed = (1..72).map { "t$it" }.toSet() + "◆"
        val floor = setOf("t1", "t2", "t3")
        // 首轮弱信号（routed=null → 全量 73 > MAX）
        val turn1 = StickyToolSet.freezeDecision(
            persisted = null, routed = null, allowed = allowed, floor = floor,
            shellReady = true, max = 64,
        )
        assertEquals("溢出首轮就钳到地板确定集", floor, turn1)
        // 之后任意提问（路由结果不同）都不许再动
        val turn2 = StickyToolSet.freezeDecision(
            persisted = turn1, routed = setOf("t9"), allowed = allowed, floor = floor,
            shellReady = true, max = 64,
        )
        assertEquals(turn1, turn2)
        // 遗留的超 MAX 持久集（老版本落盘）读进来也要钳住，且钳后稳定
        val legacy = (1..70).map { "t$it" }.toSet()
        val a = StickyToolSet.freezeDecision(legacy, null, allowed, floor, true, 64)
        val b = StickyToolSet.freezeDecision(a, setOf("t60"), allowed, floor, true, 64)
        assertEquals("遗留超 MAX 冻结集必须一次性钳稳", floor, a)
        assertEquals(a, b)
    }

    // ---------- 源码钉（防止「修了 sticky 又从别处漏」） ----------

    @Test
    fun chatEngineHasNoPerTurnShellRemoval() {
        val chat = src("src/main/java/io/github/m0use001/planability/ai/ChatEngine.kt")
        // 每轮按 binder 状态摘 ◆ 的循环必须已删（钉循环体特征串）
        assertFalse(
            "ChatEngine 仍在每轮按 shellBridgeReady 摘除 ◆——tools 逐轮变字节",
            Regex("""shellBridgeReady\(\)\s*!=\s*true""").containsMatchIn(chat),
        )
        // 2026-12-22 B3 删了手机操控（含 ◆）：shellReady 恒 false，不再有活体探测门控
        assertTrue(
            "StickyToolSet 调用仍须显式传 shellReady（B3 后恒 false）",
            Regex("""shellReady\s*=\s*false""").containsMatchIn(chat),
        )
    }

    @Test
    fun usageLedgerRecordsToolsHash() {
        val engine = src("src/main/java/io/github/m0use001/planability/ai/ContextEngine.kt")
        assertTrue("usage.jsonl 必须记 toolsHash（命中率崩盘的可归因台账）", "\"toolsHash\"" in engine)
        val chat = src("src/main/java/io/github/m0use001/planability/ai/ChatEngine.kt")
        assertTrue(
            "主请求 appendUsage 必须传 toolsHash",
            Regex("""appendUsage\(sessionId, "main", cfg\.modelName, tokensIn, tokensOut, cachedIn, toolsHash""").containsMatchIn(chat),
        )
    }
}

/** FLOOR 的桩：只关心 ◆ 是否被门控，地板内容用固定小集即可 */
private val ToolRouterFloorStub = setOf("web_search", "note_read")
