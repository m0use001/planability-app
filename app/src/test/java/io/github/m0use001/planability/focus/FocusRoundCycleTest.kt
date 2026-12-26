package io.github.m0use001.planability.focus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 2026-12-22 用户报「专注模式根本没设计专注轮数，似乎根本不会停」的取证测试。
 *
 * 用 FocusTimerState 纯状态机跑完整的 3 轮流程（Work→ShortBreak→Work→ShortBreak→
 * Work→LongBreak），验证第 3 轮长休确实终止（nextAfterBreak 返回 null → 服务 finishCycle）。
 * 不碰服务/通知/真机——先确认状态机本身对不对，锅在状态机还是服务流转。
 */
class FocusRoundCycleTest {

    private fun finishStage(stage: FocusTimerState.Stage): FocusTimerState.Stage? = when (stage) {
        FocusTimerState.Stage.Work -> {
            val next = FocusTimerState.nextAfterWork()
            FocusTimerState.enterStage(
                next,
                if (next == FocusTimerState.Stage.LongBreak) 15 else 5,
            )
            next
        }
        FocusTimerState.Stage.ShortBreak -> {
            val next = FocusTimerState.nextAfterBreak()
            if (next != null) FocusTimerState.enterStage(next, 25)
            next // null = 整轮完成，服务应 reset+stopSelf
        }
        FocusTimerState.Stage.LongBreak -> FocusTimerState.nextAfterBreak() // null = 整轮完成
    }

    @Test
    fun `三轮倒计时流程：第三轮长休后终止，不会无限循环`() {
        FocusTimerState.startFocus(25, false, 3)
        assertEquals(1, FocusTimerState.round.value)

        // 第 1 轮
        assertEquals(FocusTimerState.Stage.ShortBreak, finishStage(FocusTimerState.Stage.Work))
        assertEquals(FocusTimerState.Stage.Work, finishStage(FocusTimerState.Stage.ShortBreak))
        assertEquals(2, FocusTimerState.round.value)
        // 第 2 轮
        assertEquals(FocusTimerState.Stage.ShortBreak, finishStage(FocusTimerState.Stage.Work))
        assertEquals(FocusTimerState.Stage.Work, finishStage(FocusTimerState.Stage.ShortBreak))
        assertEquals(3, FocusTimerState.round.value)
        // 第 3 轮 → 长休
        assertEquals(FocusTimerState.Stage.LongBreak, finishStage(FocusTimerState.Stage.Work))
        assertNull("第 3 轮长休结束必须终止整轮（服务收到 null → finishCycle 停）",
            finishStage(FocusTimerState.Stage.LongBreak))
        // 服务 finishCycle 现在进 Finished 完成态（不是 reset 回 Idle），保留轮数给用户看
        FocusTimerState.finishCycle()
        assertEquals(FocusTimerState.Phase.Finished, FocusTimerState.phase.value)
        assertEquals("完成态必须保留已完成轮数供 UI 显示", 3, FocusTimerState.round.value)
        FocusTimerState.reset()
    }

    @Test
    fun `roundsTotal=1 时第一轮 Work 后直接长休并终止`() {
        FocusTimerState.startFocus(25, false, 1)
        assertEquals(FocusTimerState.Stage.LongBreak, FocusTimerState.nextAfterWork())
        FocusTimerState.enterStage(FocusTimerState.Stage.LongBreak, 15)
        assertNull(finishStage(FocusTimerState.Stage.LongBreak))
        FocusTimerState.reset()
    }
}
