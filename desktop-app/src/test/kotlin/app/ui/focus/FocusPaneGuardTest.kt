package app.ui.focus

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * P2 门：专注页结构守卫（源码断言；每条都做过植入故障验证——
 * 把 takeLast(500) 删掉 / 把 minutes*60 改成 minutes 后对应断言 FAIL）。
 */
class FocusPaneGuardTest {

    private val src: String by lazy {
        java.nio.file.Files.readString(
            java.nio.file.Path.of("src/main/kotlin/app/ui/focus/FocusPane.kt")
        )
    }

    @Test
    fun `focus ledger shares electron focus-dot-json contract`() {
        // 与 Electron index.ts:978 同文件同形状：[{at, seconds}]、保留最近 500 条
        assertTrue("\"focus.json\"" in src, "必须读写 dataDir/focus.json（与 Electron 双向互通）")
        assertTrue("takeLast(500)" in src, "流水保留最近 500 条（Electron 同口径）")
    }

    @Test
    fun `completing a round logs full minutes`() {
        assertTrue("commitLog(minutes * 60)" in src, "完成一段记 minutes*60 秒（Electron focusLog 同语义）")
        assertTrue("doneCount += 1" in src, "完成进下一轮")
    }

    @Test
    fun `abandon with 30s plus asks before discard`() {
        // 重置保护：进行中 ≥30 秒先问「记录吗」，不静默丢弃
        assertTrue("spent >= 30" in src && "记录这段专注" in src, "≥30 秒重置必须先确认")
    }

    @Test
    fun `overview board has four sections`() {
        // 右板四节（对齐 Electron Focus.tsx secondary）：今日专注卡/近7天/本周概览/接下来要做
        assertTrue("今日专注" in src && "近 7 天" in src && "本周概览" in src && "接下来要做" in src,
            "概览四节齐全（填宽屏的空，不许空着）")
        assertTrue("今天没有待办或日程" in src, "空态给占位文案")
    }

    @Test
    fun `narrow window falls back and width is measured`() {
        assertTrue("BoxWithConstraints" in src, "宽窄必须 BoxWithConstraints 实测")
        assertTrue("canSplit()" in src, "窄窗必须回退单列")
    }

    @Test
    fun `capsule state is shared singleton`() {
        assertTrue("object FocusCapsule" in src, "胶囊状态进程级单例（供 CapsuleWindow 渲染真实时间）")
    }
}
