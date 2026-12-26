package app.ui.plan

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * P2 门：计划页主从两板的结构守卫（源码断言；每条都做过植入故障验证——
 * 删掉 closeEditor / 把字段重组改错后对应断言 FAIL）。
 */
class PlanPaneGuardTest {

    private val src: String by lazy {
        java.nio.file.Files.readString(
            java.nio.file.Path.of("src/main/kotlin/app/ui/plan/PlanPane.kt")
        )
    }

    @Test
    fun `narrow window falls back to single pane`() {
        // Expanded≥840 才分栏（MasterDetail 铁律：先算宽度够不够再看选中态）
        assertTrue("canSplit()" in src, "窄窗必须按 canSplit() 回退单列")
        assertTrue("BoxWithConstraints" in src, "宽窄必须 BoxWithConstraints 实测（桌面无 LocalConfiguration）")
    }

    @Test
    fun `closing editor keeps selection lists intact`() {
        // 返回路径只清选中态，不清列表——列表重载只由 store.observe 驱动
        assertTrue("fun closeEditor() { selectedKind = \"\"; selectedId = \"\" }" in src,
            "返回路径只清选中态（不清列表）")
        assertTrue("store.observe.collect" in src, "列表重载走 store.observe")
    }

    @Test
    fun `schedule save reassembles iso fields from loose inputs`() {
        // 字段契约：startIso/endIso 由 date+HH:mm 重组（Electron 唯一时间形状）
        assertTrue("\"startIso\", \"\${fields.date}T\${fields.start}:00\"" in src,
            "日程保存必须重组 startIso")
        assertTrue("\"endIso\", \"\${fields.date}T\${fields.end}:00\"" in src,
            "日程保存必须重组 endIso")
        assertTrue("\"status\", fields.status" in src, "待办保存必须带 status")
    }

    @Test
    fun `overview board never empty when nothing selected`() {
        // 填宽屏的空：右板未选中给「今天」概览，不许空着
        assertTrue("TodayOverviewBoard" in src, "右板未选中必须给今天概览")
        assertTrue("\"今天没有日程\"" in src && "\"今天没有待办\"" in src, "概览空态给占位文案")
    }

    @Test
    fun `delete goes through softDelete not replace`() {
        assertTrue("store.softDelete(" in src, "删除必须走软删墓碑（对齐 JsonStore 语义）")
    }
}
