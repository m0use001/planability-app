package io.github.m0use001.planability.ui.info

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 输入栏竖直滚动条滑块几何（2026-12-23 真机闪退回归网）。
 *
 * 病灶：`coerceIn(保底 24dp, 视口)` 在视口窄于 24dp 时是**空区间**，
 * Kotlin 的 coerceIn 直接抛 IllegalArgumentException。真机日志：
 * `Cannot coerce value to an empty range: maximum 7.0 is less than minimum 84.0`
 * （3.5x 密度、保底 24dp = 84px、菜单弹起把输入栏压到 7px），
 * 栈在 `InputBarScrollbar`，由悬浮菜单改变布局约束触发 → 一开菜单就闪退。
 *
 * 与 HScrollHint.thumbWidthPx 是同款病灶（11-18 横向滚动条那次），
 * 同款修法：保底先钳进视口，保证 min <= max 恒成立。
 *
 * 本测试穷举窄视口边界：任何 viewport >= 0 都不得抛异常，
 * 且结果必须落在 [0, viewport] 内。
 */
class InputBarScrollbarGeometryTest {

    private val min24dpAt35x = 24f * 3.5f   // 84px，真机值

    @Test
    fun `真机崩溃现场 不再抛空区间异常`() {
        // 闪退原样复现：viewport=7px、保底 84px → coerceIn(84, 7) 抛
        val thumb = inputBarThumbPx(viewportPx = 7f, contentPx = 7f + 900f, minThumbPx = min24dpAt35x)
        assertTrue("滑块不许为负", thumb >= 0f)
        assertTrue("滑块不许超过视口", thumb <= 7f + 0.01f)
    }

    @Test
    fun `任意视口与内容组合都不抛且不越界`() {
        val viewports = listOf(0f, 0.5f, 1f, 7f, 24f, 83f, 84f, 85f, 200f, 1080f, 3000f)
        val contents = listOf(0f, 1f, 7f, 100f, 1000f, 100_000f)
        for (v in viewports) for (c in contents) {
            val thumb = inputBarThumbPx(v, c, min24dpAt35x)
            assertTrue("v=$v c=$c thumb=$thumb 为负", thumb >= 0f)
            assertTrue("v=$v c=$c thumb=$thumb 超过视口", thumb <= v + 0.01f)
        }
    }

    @Test
    fun `正常视口口径不变 保底24dp封顶视口`() {
        // 内容远超视口：比例高会小到 0 附近，被保底顶到 84px
        assertEquals(84f, inputBarThumbPx(1080f, 1080f + 100_000f, min24dpAt35x), 0.01f)
        // 内容与视口等宽：比例 = 视口，封顶正好等于视口
        assertEquals(1080f, inputBarThumbPx(1080f, 1080f, min24dpAt35x), 0.01f)
    }

    @Test
    fun `零视口退化到零不作画`() {
        assertEquals(0f, inputBarThumbPx(0f, 100f, min24dpAt35x), 0f)
        assertEquals(0f, inputBarThumbPx(-5f, 100f, min24dpAt35x), 0f)
    }

    @Test
    fun `内容不小于视口时不会除零或倒挂`() {
        // contentPx <= viewportPx 的病态输入（除法会让比例 >= 视口 → 越界）
        val thumb = inputBarThumbPx(viewportPx = 100f, contentPx = 50f, minThumbPx = min24dpAt35x)
        assertTrue("结果必须落在 [保底, 视口]", thumb in 84f..100.01f)
    }
}
