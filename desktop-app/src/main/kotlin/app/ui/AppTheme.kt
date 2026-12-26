package app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import app.ui.theme.AppTypography
import app.ui.theme.ThemePrefs
import app.ui.theme.colorSchemeFromFixedStyle

/**
 * 全壳主题 = 手机平板形态同一套（phone-c，2026-12-19 重做）。
 *
 * 此前这里是 Material 基线蓝的暗色色板（照 Electron 的 m3-tokens.css 抄的），与手机「拼色」
 * 完全两套——同一个 NavigationRail、同一块板，颜色不同就不是同一个 App。
 * 现在：色板走 `colorSchemeFromFixedStyle`（手机 `ui/theme/Theme.kt` 逐行移植），
 * 字号走手机同表（[AppTypography]），动效 expressive 弹簧与手机 `PlanabilityTheme` 同源。
 *
 * 明暗与拼色方案缺省读 [ThemePrefs]（「我的 → 外观」可改，改完即生效）；离屏出图传显式值覆盖。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AppTheme(
    dark: Boolean? = null,
    style: Int? = null,
    content: @Composable () -> Unit,
) {
    val resolvedDark = dark ?: when (ThemePrefs.mode.intValue) {
        1 -> false
        2 -> true
        else -> isSystemInDarkTheme()
    }
    CompositionLocalProvider(LocalThemeDark provides resolvedDark) {
        MaterialTheme(
            colorScheme = colorSchemeFromFixedStyle(style ?: ThemePrefs.variant.intValue, resolvedDark),
            typography = AppTypography,
            motionScheme = MotionScheme.expressive(),
            content = content,
        )
    }
}

/**
 * 当前主题明暗（第七批）：SeedColors.priorityHigh/Mid/Low 这类「按明暗取色」的组件需要它——
 * `isSystemInDarkTheme()` 只反映系统开关，不反映 ThemePrefs 的强制明暗与离屏出图的显式传参，
 * 直接用会让优先级色阶跟色板脱节。
 */
val LocalThemeDark = staticCompositionLocalOf { true }
