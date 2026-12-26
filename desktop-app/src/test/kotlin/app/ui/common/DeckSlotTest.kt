package app.ui.common

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** P1 门：deckSlot 几何（三级钻入纸条的纯函数；每条都做过植入故障验证）。 */
class DeckSlotTest {

    private val winW = 1200f
    private val secW = 380f
    private val gap = 12f
    private val mainW = winW - secW - gap // 808

    @Test
    fun `at own index tile sits in main frame`() {
        val s = deckSlot(1, 1f, winW, secW, gap)
        assertEquals(0f, s.x)
        assertEquals(mainW, s.w)
    }

    @Test
    fun `one level shallower tile sits in side frame`() {
        // progress=1 时 index=0 的板在副框：x = mainW+gap，宽 = secW
        val s = deckSlot(0, 1f, winW, secW, gap)
        assertEquals(mainW + gap, s.x)
        assertEquals(secW, s.w)
    }

    @Test
    fun `mid transition interpolates width continuously`() {
        // progress=0.5 时 index=0 的板在主→副半路：宽 = mainW 与 secW 的中点
        val s = deckSlot(0, 0.5f, winW, secW, gap)
        assertEquals((mainW + gap) * 0.5f, s.x)
        assertEquals((mainW + secW) / 2f, s.w)
    }

    @Test
    fun `deeper tile waits off-screen left and shallower exits right`() {
        // progress=0 时 index=1 的板停在左缘外整板宽
        val deeper = deckSlot(1, 0f, winW, secW, gap)
        assertEquals(-mainW, deeper.x)
        // progress=2 时 index=0 的板完全滑出右缘（delta=2：x ≥ windowW）
        val gone = deckSlot(0, 2f, winW, secW, gap)
        assertTrue(gone.x >= winW - 0.5f, "delta=2 应完全出屏：x=${gone.x}")
    }

    @Test
    fun `deeper next tile waits off-screen left at rest`() {
        // 静止在 level=1：index=2 的板应停左缘外（delta = 1-2 = -1 → x = -mainW）
        val s2 = deckSlot(2, 1f, winW, secW, gap)
        assertEquals(-mainW, s2.x)
        assertEquals(mainW, s2.w)
    }
}
