package app.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.ResourceFont
import androidx.compose.ui.unit.sp

/**
 * 字体与字号层级——手机端 `ui/theme/Type.kt` 的 Google Sans Flex 两族 + `typography()` 字号表移植
 * （phone-c，2026-12-19）。桌面壳此前用 M3 默认字号（headlineSmall 24 / titleLarge 22…），
 * 与手机（22 / 20…）不是一套，板头和正文看着就「不是同一个 App」。
 *
 * 字体文件不在仓库存第二份：gradle `phoneFont` 任务从 `app/src/main/res/font/googlesansflex.ttf`
 * 原样带进桌面壳 resources（单一真源 = 手机那份子集，OFL）。
 *
 * 可变轴设在 Font 条目上（TextStyle 没有 variationSettings 参数）：
 *  - 标题族 [AppFonts.googleSansFlexHeading]：ROND=100（终端全圆）+ opsz=28（大字收紧字怀）
 *  - 正文族 [AppFonts.googleSansFlexText]：ROND=0 + opsz=16
 * 每族按 300..800 六档显式声明 wght（可变字体官方写法，字重按百档吸附）。
 *
 * **与手机的已知差异**：手机当前字体 = `yuan_975`（拉丁/数字走 Google Sans Flex、中文走 975 圆体，
 * 自带回退链 Typeface.CustomFallbackBuilder）。桌面 Compose 没有自定义回退链的公开 API，
 * 中文落到系统 CJK 字体（Windows = 微软雅黑）。拉丁/数字/符号与手机逐字同形，中文不是圆体。
 */
object AppFonts {
    private const val GS_FLEX_RES = "font/googlesansflex.ttf"

    /**
     * [InternalComposeUiApi]：CMP 1.13 的桌面文本库把类路径字体 [ResourceFont] 标成了 compose-ui
     * 模块间内部 API（「同版本内可用，补丁版也可能变」）。壳钉在 CMP 1.13.0，升级 CMP 时若这里
     * 编译红或字体回落系统字（tabletshot 出图能看出来），同步改这一处。
     *
     * 字体文件 = 离线合成的 [planability-sans-{400,700}.ttf]（`tools/fonts/merge_desktop_font.py`）：
     * 中文来自 975 圆体、拉丁/数字/符号来自 Google Sans Flex（实例化到 400/opsz16/ROND0 与
     * 700/opsz28/ROND100 两档）。桌面 Compose 没有「自定义中文回退链」的公开 API，只能离线合成，
     * 这样中文不再是系统雅黑——与手机同字形族（静态 400/700 两档，600+ 走 700，与手机 yuan_975 同规则）。
     */
    @OptIn(InternalComposeUiApi::class)
    private fun planabilitySans(): FontFamily = FontFamily(
        listOf(
            ResourceFont(name = "font/planability-sans-400.ttf", weight = FontWeight(400)),
            ResourceFont(name = "font/planability-sans-700.ttf", weight = FontWeight(700)),
        )
    )

    val googleSansFlexHeading: FontFamily = planabilitySans()
    val googleSansFlexText: FontFamily = planabilitySans()
}

/** 全壳共用的那份 Typography（字号/行高/字距与手机同表）。 */
val AppTypography: Typography get() = typography()

/** 字号缩放 + 字重偏移（与手机同签名同表）。 */
fun typography(fontScale: Float = 1f, weightOffset: Int = 0): Typography {
    val bodyFamily = AppFonts.googleSansFlexText
    val headingFamily = AppFonts.googleSansFlexHeading
    fun style(
        size: Int,
        weight: FontWeight = FontWeight.Normal,
        line: Int = size + 6,
        spacing: Double = 0.0,
        heading: Boolean = false,
    ) = TextStyle(
        fontFamily = if (heading) headingFamily else bodyFamily,
        fontWeight = shiftWeight(weight, weightOffset),
        fontSize = (size * fontScale).sp,
        lineHeight = (line * fontScale).sp,
        letterSpacing = (spacing * fontScale).sp,
    )
    return Typography(
        displayLarge = style(52, FontWeight.Bold, heading = true),
        displayMedium = style(42, FontWeight.Bold, heading = true),
        displaySmall = style(34, FontWeight.Bold, heading = true),
        headlineLarge = style(30, FontWeight.Bold, heading = true),
        headlineMedium = style(26, FontWeight.Bold, heading = true),
        headlineSmall = style(22, FontWeight.Bold, heading = true),
        titleLarge = style(20, FontWeight.SemiBold, heading = true),
        titleMedium = style(16, FontWeight.SemiBold, 22, 0.1, heading = true),
        titleSmall = style(14, FontWeight.SemiBold, 20, 0.1, heading = true),
        bodyLarge = style(16, FontWeight.Normal, 24, 0.3),
        bodyMedium = style(14, FontWeight.Normal, 20, 0.25),
        bodySmall = style(12, FontWeight.Normal, 16, 0.2),
        labelLarge = style(14, FontWeight.Medium, 20, 0.1),
        labelMedium = style(12, FontWeight.Medium, 16, 0.4),
        labelSmall = style(11, FontWeight.Medium, 16, 0.4),
    )
}

/** 在基础字重上叠加偏移，钳到合法区间。 */
fun shiftWeight(base: FontWeight, offset: Int): FontWeight {
    if (offset == 0) return base
    return FontWeight((base.weight + offset).coerceIn(100, 900))
}
