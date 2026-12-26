package app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import kotlin.math.pow

/**
 * 拼色色板——手机端 `app/.../ui/theme/Theme.kt` 的「内置四套方案 + colorSchemeFromSeed +
 * colorSchemeFromFixedStyle」逐行移植（phone-c，2026-12-19）。手机默认 = 方案 0「经典绿」。
 *
 * 为什么整段照搬而不是另调一套：桌面壳的视觉真源是手机平板形态（重写计划 §2 硬约束 2），
 * 色值差一点，板底/节块/选中态的层次就与手机不同。移植后真机像素逐值可对
 * （经典绿·深色：壳底 `#1C1D1C` / 板底 `#252625` / 节块 `#353735`，门：ThemeParityGuardTest）。
 *
 * 没搬的：8 套「其他颜色」预设（手机外观页用，桌面暂不暴露自选种子）。
 */

/** 每套 = [primary, secondary, tertiary]，浅/深各一组（数值照抄系统原生取色器的四个圆）。 */
private data class FixedStyle(val light: List<Int>, val dark: List<Int>)

private val FIXED_STYLES: List<FixedStyle> = listOf(
    // 0 经典绿（原生选中圆）：顶绿 / 左下粉 / 右下薰衣草
    FixedStyle(
        light = listOf(0xFF2D6A3B.toInt(), 0xFFFEC5D4.toInt(), 0xFFA7A6DD.toInt()),
        dark = listOf(0xFF95D69B.toInt(), 0xFF704653.toInt(), 0xFFA7A6DD.toInt())
    ),
    // 1 黑白：顶黑(深:白) / 左下浅灰(深:深灰) / 右下中灰
    FixedStyle(
        light = listOf(0xFF000000.toInt(), 0xFFD5D4D4.toInt(), 0xFFABABAB.toInt()),
        dark = listOf(0xFFFCFCFC.toInt(), 0xFF525252.toInt(), 0xFFABABAB.toInt())
    ),
    // 2 中性灰：顶冷灰 / 左下浅灰紫(深:深灰蓝) / 右下灰紫
    FixedStyle(
        light = listOf(0xFF5A5E6C.toInt(), 0xFFD3D4DE.toInt(), 0xFFA5AAC1.toInt()),
        dark = listOf(0xFFC3C6D6.toInt(), 0xFF50525B.toInt(), 0xFFA5AAC1.toInt())
    ),
    // 3 亮蓝：顶亮蓝(深:淡蓝) / 左下浅蓝(深:深蓝紫) / 右下薰衣草
    FixedStyle(
        light = listOf(0xFF0055D5.toInt(), 0xFFD2D1F9.toInt(), 0xFFB4A2D9.toInt()),
        dark = listOf(0xFFB2C5FF.toInt(), 0xFF4F4F71.toInt(), 0xFFB4A2D9.toInt())
    )
)

/** 内置方案的数量（与手机同序同数，别写死 4）。 */
const val FIXED_STYLE_COUNT = 4

/** 方案名（顺序即 variant 序号，与手机外观页同序）。 */
val FIXED_STYLE_LABELS = listOf("经典绿", "黑白", "中性", "亮蓝")

/** 某套内置方案在某明暗下的三色。 */
fun fixedStyleTriad(style: Int, dark: Boolean): List<Color> {
    val s = FIXED_STYLES[style.coerceIn(0, FIXED_STYLES.lastIndex)]
    return (if (dark) s.dark else s.light).map { Color(it) }
}

// ─────────────── WCAG 对比度工具（与手机端同口径） ───────────────

/** WCAG 相对亮度。**V 是「通道最大值」不是亮度**，拿 V 当亮度判断会选错前景色。 */
internal fun wcagLuminance(c: Color): Float {
    fun lin(v: Float): Float =
        if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
    return 0.2126f * lin(c.red) + 0.7152f * lin(c.green) + 0.0722f * lin(c.blue)
}

/** WCAG 对比度，(L亮+0.05)/(L暗+0.05)。 */
internal fun wcagContrast(a: Color, b: Color): Float {
    val la = wcagLuminance(a)
    val lb = wcagLuminance(b)
    return (maxOf(la, lb) + 0.05f) / (minOf(la, lb) + 0.05f)
}

/** 近黑前景（M3 on* 的暗档）。 */
internal val DarkInk = Color(0xFF141218)

/** 在 [c] 底上选黑白前景：算两个候选的对比度、取高的。 */
internal fun readableOnColor(c: Color): Color =
    if (wcagContrast(c, Color.White) >= wcagContrast(c, DarkInk)) Color.White else DarkInk

/**
 * 把颜色搬到目标明度档，同时按「色度守恒」调饱和——拼色不退化成单色的关键
 * （官方做法：每个 key color 是一条 13 阶调色板，前景取 40/80 档、容器取 90/30 档；
 * 换档时向下压明度要提饱和、向上提明度要降饱和）。
 */
private fun readableTone(c: Color, light: Boolean, v: Float): Color {
    val h = SeedColors.hueOf(c)
    val s = SeedColors.satOf(c)
    val v0 = SeedColors.lightnessOf(c)
    // 黑白方案（s≈0）没有色度可保，直接给灰阶，别凭空长出红/蓝色相
    if (v0 < 0.02f || s < 0.02f) return SeedColors.hsl(h, 0f, v)
    val s2 = (s * (v0 / v) * (if (light) 0.80f else 1.20f)).coerceIn(0f, 0.60f)
    return SeedColors.hsl(h, s2, v)
}

/** 容器色：色相不变，浅色留源色约一半色度、深色放大到源色之上。 */
private fun containerTone(c: Color, light: Boolean): Color {
    val s = SeedColors.satOf(c)
    val v0 = SeedColors.lightnessOf(c)
    val v = if (light) 0.95f else 0.40f
    val s2 = if (light) (s * 0.55f).coerceIn(0.06f, 0.30f)
    else (s * (v0 / v)).coerceIn(0.12f, 0.55f)
    return SeedColors.hsl(SeedColors.hueOf(c), s2, v)
}

/** 容器上的前景：同色相、留更多色度；浅色压暗到可读，深色提到 0.90。 */
private fun onContainerTone(c: Color, light: Boolean): Color {
    val s = SeedColors.satOf(c)
    val v0 = SeedColors.lightnessOf(c)
    val v = if (light) 0.24f else 0.90f
    val s2 = if (light) (s * 0.90f).coerceIn(0.05f, 0.60f)
    else (s * (v0 / v)).coerceIn(0.05f, 0.45f)
    return SeedColors.hsl(SeedColors.hueOf(c), s2, v)
}

/**
 * 由内置方案生成整套 M3 色板：主色直接用采样值，第二/三色按官方 tone 档取可读前景，
 * 容器各自按自身色相派生；表面/错误色仍由 primary 走 [colorSchemeFromSeed]。
 */
fun colorSchemeFromFixedStyle(style: Int, dark: Boolean): ColorScheme {
    val triad = fixedStyleTriad(style, dark)
    val primary = triad[0]
    val light = !dark
    val secondary = readableTone(triad[1], light, if (light) 0.49f else 0.94f)
    val tertiary = readableTone(triad[2], light, if (light) 0.55f else 0.97f)
    val base = colorSchemeFromSeed(primary, dark)
    return base.copy(
        primary = primary,
        onPrimary = readableOnColor(primary),
        primaryContainer = containerTone(primary, light),
        onPrimaryContainer = onContainerTone(primary, light),
        secondary = secondary,
        onSecondary = readableOnColor(secondary),
        secondaryContainer = containerTone(secondary, light),
        onSecondaryContainer = onContainerTone(secondary, light),
        tertiary = tertiary,
        onTertiary = readableOnColor(tertiary),
        tertiaryContainer = containerTone(tertiary, light),
        onTertiaryContainer = onContainerTone(tertiary, light)
    )
}

/**
 * 由种子色推导整套 M3 色板（表面阶梯、错误色都在这里定）。
 * [variant] 0 壁纸色 / 1 黑白 / 2 中性 / 3 亮蓝——与手机端 `colorSchemeFromSeed` 同签名。
 */
fun colorSchemeFromSeed(seed: Color, dark: Boolean, variant: Int = 0): ColorScheme {
    val baseH = SeedColors.hueOf(seed)
    val baseS = SeedColors.satOf(seed)
    val defaultBlueH = SeedColors.hueOf(Color(0xFF576FF5))
    val h = if (variant == 3) defaultBlueH else baseH
    val s = when (variant) {
        1 -> 0f
        2 -> 0.06f
        3 -> 0.62f
        else -> baseS.coerceIn(0.32f, 0.62f)
    }
    // 壁纸色风格把第二/三色拉开成互补与邻近色；其余风格沿用克制的 +28°/+62°
    val secondaryOffset = if (variant == 0) 180f else 28f
    val tertiaryOffset = if (variant == 0) 120f else 62f
    // 饱和度上限 0.62：1.0 会是荧光级，整屏刺眼；下限 0.32 防低饱和种子被压成灰
    val sClamped = s.coerceIn(0f, 0.62f)
    val secSatFactor = if (variant == 0) 0.95f else 0.55f
    val terSatFactor = if (variant == 0) 0.88f else 0.50f
    val lightPrimaryL = if (variant == 1) 0.12f else 0.44f
    val lightSecondaryL = when (variant) { 1 -> 0.97f; 0 -> 0.62f; else -> 0.42f }
    val lightTertiaryL = when (variant) { 1 -> 0.85f; 0 -> 0.74f; else -> 0.40f }
    val darkSecondaryL = when (variant) { 1 -> 0.28f; 0 -> 0.60f; else -> 0.74f }
    val darkTertiaryL = when (variant) { 1 -> 0.55f; 0 -> 0.66f; else -> 0.76f }
    val C = SeedColors
    val secRaw = C.hsl(h + secondaryOffset, sClamped * secSatFactor, if (dark) darkSecondaryL else lightSecondaryL)
    val terRaw = C.hsl(h + tertiaryOffset, sClamped * terSatFactor, if (dark) darkTertiaryL else lightTertiaryL)
    val sec = readableTone(secRaw, !dark, if (dark) 0.94f else 0.49f)
    val ter = readableTone(terRaw, !dark, if (dark) 0.97f else 0.55f)
    val secContainer = containerTone(secRaw, !dark)
    val terContainer = containerTone(terRaw, !dark)
    return if (dark) {
        darkColorScheme(
            primary = C.hsl(h, sClamped * 0.9f, 0.78f),
            onPrimary = C.hsl(h, sClamped * 0.9f, 0.14f),
            primaryContainer = containerTone(C.hsl(h, sClamped, 0.78f), false),
            onPrimaryContainer = onContainerTone(C.hsl(h, sClamped, 0.78f), false),
            secondary = sec,
            onSecondary = C.hsl(h + secondaryOffset, sClamped * 0.55f, 0.14f),
            secondaryContainer = secContainer,
            onSecondaryContainer = onContainerTone(secRaw, false),
            tertiary = ter,
            onTertiary = C.hsl(h + tertiaryOffset, sClamped * 0.5f, 0.14f),
            tertiaryContainer = terContainer,
            onTertiaryContainer = onContainerTone(terRaw, false),
            // 暗色 error 四件套 = M3 官方基线（tone80/20/30/90）
            error = Color(0xFFFFB4AB),
            onError = Color(0xFF601410),
            errorContainer = Color(0xFF93000A),
            onErrorContainer = Color(0xFFFFDAD6),
            // background 与 surface 同值：背景跟左侧 Rail 同一个颜色（两栏之间不出色阶接缝）
            background = C.hsl(h, sClamped * 0.10f, 0.115f),
            onBackground = C.hsl(h, sClamped * 0.10f, 0.91f),
            surface = C.hsl(h, sClamped * 0.10f, 0.115f),
            onSurface = C.hsl(h, sClamped * 0.10f, 0.91f),
            surfaceVariant = C.hsl(h, sClamped * 0.14f, 0.19f),
            onSurfaceVariant = C.hsl(h, sClamped * 0.10f, 0.74f),
            outline = C.hsl(h, sClamped * 0.10f, 0.56f),
            outlineVariant = C.hsl(h, sClamped * 0.10f, 0.30f),
            // 暗色容器阶梯拉开：Low 0.125 与 surface 0.115 几乎同色，折叠标题栏会融进正文
            surfaceContainer = C.hsl(h, sClamped * 0.12f, 0.175f),
            surfaceContainerHigh = C.hsl(h, sClamped * 0.12f, 0.215f),
            surfaceContainerHighest = C.hsl(h, sClamped * 0.12f, 0.255f),
            surfaceContainerLow = C.hsl(h, sClamped * 0.11f, 0.150f),
            surfaceContainerLowest = C.hsl(h, sClamped * 0.10f, 0.07f)
        )
    } else {
        lightColorScheme(
            primary = C.hsl(h, sClamped, lightPrimaryL),
            onPrimary = Color.White,
            primaryContainer = containerTone(C.hsl(h, sClamped, lightPrimaryL), true),
            onPrimaryContainer = onContainerTone(C.hsl(h, sClamped, lightPrimaryL), true),
            secondary = sec,
            onSecondary = Color.White,
            secondaryContainer = secContainer,
            onSecondaryContainer = onContainerTone(secRaw, true),
            tertiary = ter,
            onTertiary = Color.White,
            tertiaryContainer = terContainer,
            onTertiaryContainer = onContainerTone(terRaw, true),
            error = C.hsl(4f, 0.78f, 0.48f),
            onError = Color.White,
            errorContainer = C.hsl(4f, 0.85f, 0.90f),
            onErrorContainer = C.hsl(4f, 0.9f, 0.14f),
            // 浅色背景饱和度压到很低（接近纯白），层次只靠明度差表达
            background = C.hsl(h, sClamped * 0.05f, 0.985f),
            onBackground = C.hsl(h, sClamped * 0.15f, 0.12f),
            // 容器阶梯每档拉开 ≥2.5% 明度，标题栏/卡片/块面与背景能读出层次
            surface = C.hsl(h, sClamped * 0.05f, 0.985f),
            onSurface = C.hsl(h, sClamped * 0.15f, 0.12f),
            surfaceVariant = C.hsl(h, sClamped * 0.10f, 0.92f),
            onSurfaceVariant = C.hsl(h, sClamped * 0.12f, 0.34f),
            outline = C.hsl(h, sClamped * 0.10f, 0.52f),
            outlineVariant = C.hsl(h, sClamped * 0.10f, 0.86f),
            surfaceContainer = C.hsl(h, sClamped * 0.07f, 0.940f),
            surfaceContainerHigh = C.hsl(h, sClamped * 0.07f, 0.922f),
            surfaceContainerHighest = C.hsl(h, sClamped * 0.08f, 0.900f),
            surfaceContainerLow = C.hsl(h, sClamped * 0.05f, 0.955f),
            surfaceContainerLowest = Color.White
        )
    }
}
