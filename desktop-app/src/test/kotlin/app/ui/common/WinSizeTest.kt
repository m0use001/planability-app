package app.ui.common

import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

/** P1 宽屏件门：三档边界（会红——阈值挪一格就 FAIL）。 */
class WinSizeTest {

    @Test
    fun `three tiers at exact boundaries`() {
        assertEquals(WinSize.Compact, winSizeOf(599.dp))
        assertEquals(WinSize.Medium, winSizeOf(600.dp))
        assertEquals(WinSize.Medium, winSizeOf(839.dp))
        assertEquals(WinSize.Expanded, winSizeOf(840.dp))
    }

    @Test
    fun `only expanded can split`() {
        assertEquals(false, WinSize.Compact.canSplit())
        assertEquals(false, WinSize.Medium.canSplit())
        assertEquals(true, WinSize.Expanded.canSplit())
    }
}
