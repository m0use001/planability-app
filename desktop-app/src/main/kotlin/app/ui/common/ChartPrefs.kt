package app.ui.common

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.material3.ColorScheme
import androidx.compose.ui.unit.dp
import io.github.m0use001.planability.desktop.core.store.JsonStore
import io.github.m0use001.planability.desktop.core.store.StoreChange

/**
 * 图表默认设置（第二十二批，手机 `ChartOptions` + `SettingsRepo chart.*` 同契约的桌面消费面）。
 *
 * 手机 7 项里桌面接 6 项：数值标注 / 趋势线 / 网格 / 类目名 / 配色 / 高度——全部由共用
 * 柱状图 [BarChart7] 真消费（订阅 store 的 `chart.*` kv 变更热更新，改设置不用回页面手动刷新）。
 * **「显示图例」不摆**：它对应饼图/圆环/雷达（手机语义），桌面没有这类图——不造假消费方。
 */
data class ChartDefaults(
    /** chart.values，缺省关（手机 `== "1"` 同口径） */
    val showValues: Boolean = false,
    /** chart.trend，缺省关 */
    val showTrend: Boolean = false,
    /** chart.grid，缺省开（手机 `!= "0"` 同口径） */
    val showGrid: Boolean = true,
    /** chart.labels，缺省开 */
    val showLabels: Boolean = true,
    /** chart.palette 0-4（配1-配5） */
    val palette: Int = 0,
    /** chart.height：0=各图默认高；200/280=手机同档绝对高 */
    val heightDp: Int = 0,
) {
    companion object {
        /** 写回键清单（与手机 SettingsRepo 逐键同名；热更新过滤也用它） */
        val KEYS = listOf(
            "chart.values", "chart.trend", "chart.grid",
            "chart.labels", "chart.palette", "chart.height",
        )

        fun fromKv(get: (String) -> String?): ChartDefaults = ChartDefaults(
            showValues = get("chart.values") == "1",
            showTrend = get("chart.trend") == "1",
            showGrid = get("chart.grid") != "0",
            showLabels = get("chart.labels") != "0",
            palette = get("chart.palette")?.toIntOrNull() ?: 0,
            heightDp = get("chart.height")?.toIntOrNull() ?: 0,
        )
    }

    /** 与旧值比对只写变化的键（手机 SettingsRepo `old.x != new.x` 同式）。返回写键数。 */
    fun saveTo(put: (String, String) -> Unit, old: ChartDefaults): Int {
        var n = 0
        fun w(key: String, changed: Boolean, v: String) {
            if (changed) { put(key, v); n++ }
        }
        w("chart.values", showValues != old.showValues, if (showValues) "1" else "0")
        w("chart.trend", showTrend != old.showTrend, if (showTrend) "1" else "0")
        w("chart.grid", showGrid != old.showGrid, if (showGrid) "1" else "0")
        w("chart.labels", showLabels != old.showLabels, if (showLabels) "1" else "0")
        w("chart.palette", palette != old.palette, palette.toString())
        w("chart.height", heightDp != old.heightDp, heightDp.toString())
        return n
    }

    /** 柱区总高（含类目行）：0=沿用各图默认，>0=手机同档绝对高。 */
    fun areaHeight(base: Int): Int = if (heightDp > 0) heightDp else base
}

/**
 * 5 套配色（手机 ChartFrame「配N」同档位语义）：M3 三色的两系列排列——
 * 每档给 (主系列, 次系列) 一对色，同图两系列恒不同色（近7天专注 vs 屏幕时间可区分）。
 */
fun barSeriesColors(scheme: ColorScheme, paletteIdx: Int): Pair<Color, Color> =
    when (((paletteIdx % 5) + 5) % 5) {
        0 -> scheme.primary to scheme.tertiary
        1 -> scheme.secondary to scheme.primary
        2 -> scheme.tertiary to scheme.secondary
        3 -> scheme.secondary to scheme.tertiary
        else -> scheme.primary to scheme.secondary
    }

/**
 * 柱高（dp）：按图表区高度动态分配——数值行 16dp（[withValue]）、底部留 8dp 呼吸，
 * 其余给柱（0 值仍留 4dp 轨迹，与手机/旧桌面同）。图表区再矮也保证最小柱 8dp。
 */
fun barHeightDp(v: Int, max: Int, chartDp: Float, withValue: Boolean): Float {
    val valueRow = if (withValue) 16f else 0f
    val barMax = (chartDp - valueRow - 8f).coerceAtLeast(8f)
    return 4f + barMax * (v.toFloat() / maxOf(1, max).toFloat())
}

/**
 * 桌面共用 7 列柱状图（近 7 天口径，UsageStatsPane 与 DataCenterPane 同一份材质）：
 * [ChartDefaults] 六项全部真消费——
 * 数值标注（柱顶数字）、趋势线（柱顶中心点最小二乘，与手机 showTrendLine 同数学）、
 * 网格（图表区水平辅助线）、类目名（底部标签行显隐）、配色（[barSeriesColors]）、
 * 高度（[ChartDefaults.areaHeight]）。
 * 订阅 store 的 `chart.*` kv 变更热更新：设置页改完，已打开的统计页即刻生效。
 */
@Composable
fun BarChart7(
    store: JsonStore,
    values: List<Int>,
    labels: List<String>,
    series: Int = 0,
    modifier: Modifier = Modifier,
    /** 默认柱区总高（含类目行），dp——沿用各调用点原高 */
    baseHeight: Int = 80,
) {
    var d by remember { mutableStateOf(ChartDefaults.fromKv(store::kvGet)) }
    LaunchedEffect(store) {
        store.observe.collect { ch ->
            if (ch.kind == StoreChange.Kind.KV && (ch.id ?: "").startsWith("chart.")) {
                d = ChartDefaults.fromKv(store::kvGet)
            }
        }
    }
    val scheme = MaterialTheme.colorScheme
    val color = remember(scheme, d.palette, series) {
        val pair = barSeriesColors(scheme, d.palette)
        if (series == 1) pair.second else pair.first
    }
    val max = maxOf(1, values.maxOrNull() ?: 1)
    val areaH = d.areaHeight(baseHeight)
    val labelRow = if (d.showLabels && labels.isNotEmpty()) 16 else 0
    val chartDp = (areaH - labelRow).toFloat()
    // 外层 Column（不是 Box）：图表区在上、类目行钉底——Box 里两个子体会叠在一起
    Column(modifier.fillMaxWidth().height(areaH.dp)) {
        // 图表区（类目行之上）：Canvas 画网格/趋势线，柱 Row 叠在上面
        Box(Modifier.fillMaxWidth().weight(1f)) {
            val density = androidx.compose.ui.platform.LocalDensity.current
            Canvas(Modifier.fillMaxSize()) {
                if (d.showGrid) {
                    val grid = scheme.onSurfaceVariant.copy(alpha = 0.25f)
                    val w = 1.dp.toPx()
                    listOf(0.25f, 0.5f, 0.75f, 1f).forEach { f ->
                        val y = size.height * (1f - f)
                        drawLine(grid, Offset(0f, y), Offset(size.width, y), strokeWidth = w)
                    }
                }
                if (d.showTrend && values.size >= 2) {
                    // 最小二乘趋势线（手机 showTrendLine 同数学）：点 = 柱顶中心
                    val n = values.size
                    val dpx = density.density
                    val xs = DoubleArray(n) { (it + 0.5) * size.width / n }
                    val ys = DoubleArray(n) {
                        (size.height - barHeightDp(values[it], max, chartDp, d.showValues) * dpx).toDouble()
                    }
                    val mx = xs.average(); val my = ys.average()
                    var sxx = 0.0; var sxy = 0.0
                    for (i in 0 until n) { sxx += (xs[i] - mx) * (xs[i] - mx); sxy += (xs[i] - mx) * (ys[i] - my) }
                    if (sxx > 0.0) {
                        val slope = sxy / sxx
                        val icept = my - slope * mx
                        val trend = scheme.primary.copy(alpha = 0.65f)
                        drawLine(
                            trend,
                            Offset(xs.first().toFloat(), (slope * xs.first() + icept).toFloat()),
                            Offset(xs.last().toFloat(), (slope * xs.last() + icept).toFloat()),
                            strokeWidth = 2.dp.toPx(),
                        )
                    }
                }
            }
            Row(
                Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                values.forEach { v ->
                    Column(
                        Modifier.weight(1f).fillMaxHeight(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Bottom,
                    ) {
                        if (d.showValues) {
                            Text("$v", style = MaterialTheme.typography.labelSmall)
                        }
                        Box(
                            Modifier.fillMaxWidth(0.5f).height(barHeightDp(v, max, chartDp, d.showValues).dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(if (v == 0) scheme.surfaceVariant else color),
                        )
                    }
                }
            }
        }
        if (labelRow > 0) {
            Row(Modifier.fillMaxWidth().height(16.dp)) {
                labels.forEach { lb ->
                    Text(
                        lb, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}
