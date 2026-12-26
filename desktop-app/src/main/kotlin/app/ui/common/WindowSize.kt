package app.ui.common

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 桌面版窗口三档（P1 宽屏件）。与手机版 `core/WindowSize.kt` 同阈值，
 * 但**读取方式不同**：桌面没有 LocalConfiguration.screenWidthDp，必须用
 * BoxWithConstraints 实测可用宽——这正是手机端踩过的铁律（用屏宽算档会把
 * Rail 80dp 的差多算一档，见 project-focus-wide-layout 记忆）。
 *
 * 阈值沿用手机版 M3 窗口宽度分级：
 *   Compact  < 600dp（手机竖屏）
 *   Medium   600–839dp（小平板 / 桌面窄窗）
 *   Expanded ≥ 840dp（平板横屏 / 桌面常规宽）
 */
enum class WinSize { Compact, Medium, Expanded }

/** 纯函数分档（可测，无 Compose 依赖）。 */
fun winSizeOf(width: Dp): WinSize = when {
    width < 600.dp -> WinSize.Compact
    width < 840.dp -> WinSize.Medium
    else -> WinSize.Expanded
}

/**
 * 在内容 lambda 里提供实测宽与档位。
 * 用法：`WideScope { size, width -> if (size == WinSize.Expanded) 两栏 else 单栏 }`
 */
@Composable
fun WideScope(content: @Composable (WinSize, Dp) -> Unit) {
    BoxWithConstraints {
        content(winSizeOf(maxWidth), maxWidth)
    }
}

/** 该档是否允许主从两栏（手机版既有口径：Expanded≥840 才分栏）。 */
fun WinSize.canSplit(): Boolean = this == WinSize.Expanded
