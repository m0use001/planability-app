package io.github.m0use001.planability

import java.nio.file.Files
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-12-22 两报障根修守卫（真机实拍：专注横幅空 + 悬浮倒计时环不动）：
 *
 * A. 空横幅 = startForegroundCompat 的兜底通知不带 title/text，而 heads-up 横幅取
 *    同 ID 首条快照、后续覆盖不刷新已上屏横幅 → 兜底必须带「专注进行中」+ notifText()。
 * B. 环不动 = ACTION_RESUME 只改状态不起 tick loop（暂停态服务被杀重建时 else 分支
 *    stopSelf，恢复后 loop 永远没跑 → remainSec 冻结）→ resume 必须 startLoop，
 *    else 分支 Running/Paused 都保活。
 * 附：notify 失败清 lastNotifKey（否则失败语义键永久占住、永不重发）。
 */
class FocusTimerServiceGuardTest {

    private val src: String by lazy {
        // 双候选防 cwd 假绿（单测 cwd=app 模块目录）
        listOf(
            "src/main/java/io/github/m0use001/planability/focus/FocusTimerService.kt",
            "app/src/main/java/io/github/m0use001/planability/focus/FocusTimerService.kt",
        ).mapNotNull { p ->
            runCatching { Files.readString(java.nio.file.Path.of(p)) }.getOrNull()
        }.firstOrNull { "startForegroundCompat" in it }
            ?: error("FocusTimerService.kt 找不到")
    }

    /** 取 [start] 到 [end] 之间的源码段（String.takeWhile 是 Char 序列——用索引切）。 */
    private fun section(start: String, end: String): String {
        val i = src.indexOf(start)
        if (i < 0) return ""
        val rest = src.substring(i)
        val j = rest.indexOf(end, start.length)
        return if (j < 0) rest else rest.substring(0, j)
    }

    @Test
    fun foregroundFallbackNotificationCarriesTitleAndText() {
        // 兜底 builder 必须 setContentTitle——空 title 时系统横幅显示应用名（实拍「Planability/刚刚」）
        val fb = section("private fun startForegroundCompat", "private fun addOverlayIfNeeded")
        assertTrue("兜底通知缺 title——横幅会空", "setContentTitle(\"专注进行中\")" in fb)
        assertTrue("兜底通知缺 text——横幅会空", "setContentText(notifText())" in fb)
    }

    @Test
    fun resumeRestartsTickLoop() {
        // ACTION_RESUME 分支必须 startLoop（断链路径：Paused 被杀重建→stopSelf→恢复→loop 没人起）
        val resumeBranch = section("ACTION_RESUME ->", "ACTION_OVERLAY ->")
        assertTrue("ACTION_RESUME 不起 loop——环/时间会冻死", "startLoop()" in resumeBranch)
        // else 分支（服务重建）Paused 也要保活
        val elseBranch = section("else -> {", "startForegroundCompat()")
        assertTrue(
            "服务重建时 Paused 必须保活（stopSelf 会让下次 resume 走断链路径）",
            "FocusTimerState.Phase.Paused" in elseBranch && "startLoop()" in elseBranch,
        )
    }

    @Test
    fun failedNotifyReleasesSemanticKey() {
        val upd = section("private fun updateNotification", "private fun chronoBase")
        assertTrue(
            "notify 失败必须清 lastNotifKey——否则该语义键永久占住、权限恢复后也永不重发",
            "lastNotifKey = null" in upd,
        )
    }

    @Test
    fun longBreakEndsIntoFinishedStateWithRoundsVisible() {
        // 2026-12-22 用户「根本没人知道长休完就结束，而且长休完立即结束那休个什么」：
        // ① finishCycle 必须进 Finished 完成态（不是 reset 回 Idle 让完成态 UI 永远看不到）
        val fc = section("private fun finishCycle()", "private fun startForegroundCompat")
        assertTrue("finishCycle 必须进 Finished 完成态", "FocusTimerState.finishCycle()" in fc)
        assertTrue("finishCycle 不得再 reset 回 Idle（完成态会消失）", "FocusTimerState.reset()" !in fc)
        // ② 最后一轮进长休时通知必须明确告知「最后一次」，不能和短休同文案
        val h = section("private fun handleStageFinished", "private fun finishCycle")
        assertTrue("最后一轮长休必须有明确告知文案", "最后一次长休" in h)
        assertTrue("完成通知必须带轮数", "轮番茄" in fc)
        // ③ 完成态通知文案带「开始新一轮」引导
        val n = section("private fun notifText", "private fun handleStageFinished")
        assertTrue("完成态通知必须引导再来一轮", "开始新一轮" in n)
        // ④ FocusTimerState.finishCycle 保留轮数（UI 显示「已完成 N 轮」）
        val state = runCatching {
            Files.readString(java.nio.file.Path.of("app/src/main/java/io/github/m0use001/planability/focus/FocusTimerState.kt"))
        }.getOrNull() ?: Files.readString(java.nio.file.Path.of("src/main/java/io/github/m0use001/planability/focus/FocusTimerState.kt"))
        val fs = state.substringAfter("fun finishCycle()").substringBefore("fun reset()")
        assertTrue("finishCycle 不得清零 round（完成态要显示轮数）", "_round.value = 1" !in fs)
        assertTrue("finishCycle 必须设 Phase.Finished", "Phase.Finished" in fs)
    }
}
