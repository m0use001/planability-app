package app.ui.common

import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * P1 门：MasterDetail 分栏判定（手机端 05064fa3 那批的三条语义，桌面同源）。
 * 每条都做过植入故障验证（把「先算宽度」改成「先看选中态」→ 600~839 用例 FAIL）。
 */
class MasterDetailTest {

    @Test
    fun `content minus detail below min width forces single`() {
        // 700dp 窗口 − 380dp 详情 = 320dp 左板 < 380dp 最小宽 → 不许分栏（哪怕已选中）
        assertEquals(DetailPane.Single, MasterDetail.paneOf(700.dp, 380.dp, hasSelection = true))
        // 620dp 窗口 − 380dp = 240dp < 380 → 同样 Single
        assertEquals(DetailPane.Single, MasterDetail.paneOf(620.dp, 380.dp, hasSelection = true))
        // 注意：「Medium 档（600~839）整体不分栏」是页面层按 WinSize.canSplit() 先挡的职责，
        // paneOf 本身只做纯几何判定（839−380=459 ≥ 380 → 会分栏，这是正确行为）。
    }

    @Test
    fun `enough width yields overview or detail by selection`() {
        assertEquals(DetailPane.Overview, MasterDetail.paneOf(1200.dp, 380.dp, hasSelection = false))
        assertEquals(DetailPane.Detail, MasterDetail.paneOf(1200.dp, 380.dp, hasSelection = true))
        // 恰好压线：1200 − 380 = 820 ≥ 380 → 分栏
        assertEquals(DetailPane.Overview, MasterDetail.paneOf(760.dp, 380.dp, hasSelection = false))
    }

    @Test
    fun `detail width for content type is forty percent clamped`() {
        // 表单型：固定 380
        assertEquals(380.dp, MasterDetail.detailWidthFor(1200.dp, content = false))
        // 内容型：1200×40% = 480（夹到上限）
        assertEquals(480.dp, MasterDetail.detailWidthFor(1200.dp, content = true))
        // 内容型窄窗：1000×40% = 400（在 380~480 之间）
        assertEquals(400.dp, MasterDetail.detailWidthFor(1000.dp, content = true))
        // 内容型下限：900×40% = 360 → 夹到 380
        assertEquals(380.dp, MasterDetail.detailWidthFor(900.dp, content = true))
    }
}
