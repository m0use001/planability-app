package app.ui.common

import androidx.compose.material3.lightColorScheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 第二十二批门：图表默认设置纯函数 + 消费面接线（源码断言）。
 * 每条都做过植入故障验证——见 ◆/phone-c.md 本轮记录。
 */
class ChartPrefsTest {

    // ---------- fromKv：缺省与手机 SettingsRepo 同口径 ----------

    @Test
    fun `fromKv - missing keys give phone defaults`() {
        val d = ChartDefaults.fromKv { null }
        assertFalse(d.showValues, "chart.values 缺省关（手机 == \"1\" 同口径）")
        assertFalse(d.showTrend, "chart.trend 缺省关")
        assertTrue(d.showGrid, "chart.grid 缺省开（手机 != \"0\" 同口径）")
        assertTrue(d.showLabels, "chart.labels 缺省开")
        assertEquals(0, d.palette)
        assertEquals(0, d.heightDp)
    }

    @Test
    fun `fromKv - reads stored values`() {
        val kv = mapOf(
            "chart.values" to "1",
            "chart.trend" to "1",
            "chart.grid" to "0",
            "chart.labels" to "0",
            "chart.palette" to "3",
            "chart.height" to "280",
        )
        val d = ChartDefaults.fromKv { kv[it] }
        assertTrue(d.showValues && d.showTrend)
        assertFalse(d.showGrid)
        assertFalse(d.showLabels)
        assertEquals(3, d.palette)
        assertEquals(280, d.heightDp)
    }

    // ---------- saveTo：只写变化的键（手机 SettingsRepo 同式） ----------

    @Test
    fun `saveTo - only changed keys are written`() {
        val old = ChartDefaults()
        val written = mutableListOf<Pair<String, String>>()
        // 只改 showValues
        val n = old.copy(showValues = true).saveTo({ k, v -> written.add(k to v) }, old)
        assertEquals(1, n)
        assertEquals(listOf("chart.values" to "1"), written)
    }

    @Test
    fun `saveTo - no change writes nothing`() {
        val old = ChartDefaults(showGrid = false, palette = 2, heightDp = 200)
        val written = mutableListOf<Pair<String, String>>()
        val n = old.saveTo({ k, v -> written.add(k to v) }, old)
        assertEquals(0, n)
        assertTrue(written.isEmpty())
    }

    @Test
    fun `saveTo - false toggles write explicit 0`() {
        val old = ChartDefaults(showGrid = true, showLabels = true)
        val written = mutableMapOf<String, String>()
        val n = old.copy(showGrid = false, showLabels = false).saveTo({ k, v -> written[k] = v }, old)
        assertEquals(2, n)
        assertEquals("0", written["chart.grid"])
        assertEquals("0", written["chart.labels"])
    }

    // ---------- areaHeight：0=各图默认，>0=手机同档绝对高 ----------

    @Test
    fun `areaHeight - zero keeps base else absolute`() {
        assertEquals(80, ChartDefaults().areaHeight(80))
        assertEquals(72, ChartDefaults().areaHeight(72))
        assertEquals(200, ChartDefaults(heightDp = 200).areaHeight(80))
        assertEquals(280, ChartDefaults(heightDp = 280).areaHeight(80))
    }

    // ---------- 5 套配色：主/次系列恒不同色 ----------

    @Test
    fun `barSeriesColors - five palettes distinct pairs`() {
        val s = lightColorScheme()
        for (i in 0 until 5) {
            val (a, b) = barSeriesColors(s, i)
            assertTrue(a != b, "配${i + 1} 两系列必须不同色")
        }
        // 档位归一：负数/越界按 %5 回绕，不越界
        assertEquals(barSeriesColors(s, 0), barSeriesColors(s, 5))
        assertEquals(barSeriesColors(s, 0), barSeriesColors(s, -5))
    }

    // ---------- 柱高：按图表区分配，0 值留 4dp 轨迹 ----------

    @Test
    fun `barHeightDp - scales with value and reserves rows`() {
        // 图表区 64dp 带数值行：柱最大 = 64-16-8+4 = 44
        assertEquals(4f, barHeightDp(0, 10, 64f, withValue = true))
        assertEquals(44f, barHeightDp(10, 10, 64f, withValue = true), 0.01f)
        // 不带数值行：柱最大 = 64-0-8+4 = 60
        assertEquals(60f, barHeightDp(10, 10, 64f, withValue = false), 0.01f)
        // 半值一半高
        assertEquals(24f, barHeightDp(5, 10, 64f, withValue = true), 0.01f)
        // 极矮图表区不塌成 0：最小柱 8+4=12
        assertEquals(12f, barHeightDp(10, 10, 20f, withValue = true), 0.01f)
    }

    // ---------- 消费面接线（构造性源码判据） ----------

    private fun src(path: String): String =
        java.nio.file.Files.readString(java.nio.file.Path.of(path))

    @Test
    fun `BarChart7 consumes all six defaults`() {
        val s = src("src/main/kotlin/app/ui/common/ChartPrefs.kt")
        // 判据钉消费点确切形状——不能只钉 "d.showGrid" 这种子串：
        // saveTo 的 `old.showGrid` 也含 "d.showGrid"，会把「消费点被删」的植入假绿放过去（本轮实测）。
        assertTrue("if (d.showValues)" in s, "数值标注未接")
        assertTrue("if (d.showTrend &&" in s, "趋势线未接")
        assertTrue("if (d.showGrid) {" in s, "网格未接")
        assertTrue("if (d.showLabels &&" in s, "类目名未接")
        assertTrue("barSeriesColors(scheme, d.palette)" in s, "配色未接")
        assertTrue("d.areaHeight(baseHeight)" in s, "高度未接")
        // 图例是手机饼图语义，桌面不造假消费方
        assertTrue("showLegend" !in s, "图例无消费方，不许摆")
        assertTrue("chart.legend" !in s, "图例无消费方，不许写 kv")
    }

    @Test
    fun `both stat pages use the shared bar chart`() {
        val usage = src("src/main/kotlin/app/ui/hub/TreePages.kt")
        assertTrue("BarChart7(" in usage, "使用统计近7天柱没走共用组件")
        val center = src("src/main/kotlin/app/ui/profile/DataCenterPane.kt")
        assertTrue("BarChart7(" in center, "数据中心柱没走共用组件")
        // 旧私有柱状实现应已退场（避免两份材质漂移）
        assertTrue("private fun DailyBars" !in center, "DailyBars 重复实现未退场")
    }
}
