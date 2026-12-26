package app.ui.theme

import androidx.compose.ui.graphics.Color
import kotlin.math.abs

/**
 * 种子色 → M3 色板的底层换算。手机端 `app/.../ui/theme/Color.kt` 的 `SeedColors` 逐行移植
 * （phone-c，2026-12-19；桌面壳此前用的是 Material 基线蓝，与手机「拼色」完全两套）。
 *
 * 唯一改写：手机上 `hsl()` / `toHsv()` 走 `android.graphics.Color`，桌面没有它 → 这里是
 * 等价的纯 Kotlin 换算。**取整语义与 Android 对齐**（各通道四舍五入到 8 位），
 * 否则色板与手机差 1 级——真机实测：宽屏壳底 `#1C1D1C`、板底 `#252625`、节块 `#353735`
 * （经典绿·深色），门：ThemeParityGuardTest 钉这三个值。
 */
object SeedColors {

    /**
     * HSV → RGB。**第三参是 HSV 的 V（明度），不是 HSL 的 L**——函数名沿用手机端，
     * 调用点里的 0.115 / 0.985 等档位都是按 V 调的，别「修」成 HSL。
     */
    fun hsl(h: Float, s: Float, l: Float, alpha: Float = 1f): Color {
        val hue = ((h % 360f) + 360f) % 360f
        val sat = s.coerceIn(0f, 1f)
        val v = l.coerceIn(0f, 1f)
        val c = v * sat
        val hp = hue / 60f
        val x = c * (1f - abs(hp % 2f - 1f))
        val (r1, g1, b1) = when {
            hp < 1f -> Triple(c, x, 0f)
            hp < 2f -> Triple(x, c, 0f)
            hp < 3f -> Triple(0f, c, x)
            hp < 4f -> Triple(0f, x, c)
            hp < 5f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        val m = v - c
        fun channel(f: Float): Float = ((f + m) * 255f + 0.5f).toInt() / 255f
        return Color(
            red = channel(r1),
            green = channel(g1),
            blue = channel(b1),
            alpha = alpha.coerceIn(0f, 1f),
        )
    }

    /** RGB → [色相(度), 饱和度, V]；与 Android `Color.colorToHSV` 同算法（按 8 位通道算）。 */
    private fun toHsv(color: Color): FloatArray {
        val r = (color.red * 255f + 0.5f).toInt() / 255f
        val g = (color.green * 255f + 0.5f).toInt() / 255f
        val b = (color.blue * 255f + 0.5f).toInt() / 255f
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        val delta = max - min
        if (delta == 0f) return floatArrayOf(0f, 0f, max)
        var h = when (max) {
            r -> (g - b) / delta
            g -> 2f + (b - r) / delta
            else -> 4f + (r - g) / delta
        } * 60f
        if (h < 0f) h += 360f
        return floatArrayOf(h, delta / max, max)
    }

    fun hueOf(color: Color): Float = toHsv(color)[0]
    fun satOf(color: Color): Float = toHsv(color)[1]
    fun lightnessOf(color: Color): Float = toHsv(color)[2]

    /** 标识色：色相旋转派生（分类、图表序列），随主题调明度 */
    fun tone(hue: Float, dark: Boolean): Color =
        hsl(hue, if (dark) 0.58f else 0.60f, if (dark) 0.68f else 0.52f)

    fun toneContainer(hue: Float, dark: Boolean): Color =
        hsl(hue, if (dark) 0.30f else 0.85f, if (dark) 0.24f else 0.91f)

    // ---------- 语义色：保留标准色相 ----------

    fun priorityHigh(dark: Boolean) = hsl(4f, if (dark) 0.72f else 0.78f, if (dark) 0.64f else 0.52f)
    fun priorityMid(dark: Boolean) = hsl(38f, if (dark) 0.80f else 0.90f, if (dark) 0.62f else 0.48f)
    fun priorityLow(dark: Boolean) = hsl(215f, if (dark) 0.66f else 0.72f, if (dark) 0.66f else 0.50f)

    fun success(dark: Boolean) = hsl(145f, 0.62f, if (dark) 0.60f else 0.42f)

    // ---------- 美术内容色：固定不随主题 ----------

    val artPalette = listOf(
        hsl(212f, 0.55f, 0.60f), hsl(152f, 0.48f, 0.55f), hsl(28f, 0.72f, 0.58f),
        hsl(348f, 0.62f, 0.62f), hsl(262f, 0.48f, 0.62f), hsl(188f, 0.52f, 0.55f)
    )

    val inkPalette = listOf(
        Color(0xFF1B1B1F), Color(0xFF3E5AA8), Color(0xFFB03A3A),
        Color(0xFF1F7A4D), Color(0xFFB07A1F), Color(0xFF6B4FA1)
    )

    /**
     * 图表专用色板，**不能直接用 [inkPalette]**（第一格是近黑墨水，暗色下与底糊成一片）。
     * 与手机端同两张表。
     */
    fun chartPalette(dark: Boolean): List<Color> =
        if (dark) listOf(
            hsl(212f, 0.62f, 0.70f), hsl(348f, 0.68f, 0.68f), hsl(152f, 0.54f, 0.60f),
            hsl(28f, 0.78f, 0.64f), hsl(262f, 0.58f, 0.74f), hsl(188f, 0.60f, 0.60f)
        ) else listOf(
            Color(0xFF3E5AA8), Color(0xFFB03A3A), Color(0xFF1F7A4D),
            Color(0xFFB07A1F), Color(0xFF6B4FA1), Color(0xFF2E7D8F)
        )
}
