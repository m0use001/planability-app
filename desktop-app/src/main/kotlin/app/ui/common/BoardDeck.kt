package app.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.core.Animatable
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import kotlin.math.roundToInt

/**
 * 横向纸条 deck 的**唯一布局核心**（从手机端 `ui/common/DeckStrip.kt` v77 直译，P1）。
 *
 * 几何完全由 [deckSlot] 决定（浅→深排列，第 `progress` 块在主框、`progress-1` 在副框、
 * 更浅出右缘、更深停左缘）。瓦片透明（框由宿主固定绘制），`clip(圆角)` 保留；最后一块
 * 永远是缝带盖片（用页面底色把两框之间的缝盖回最上层，纸条从相框**后面**穿过）。
 *
 * @param panes 板序列（浅 → 深），每块透明单板，宽度随 progress 在 mainW↔secW 间连续插值。
 * @param progress 当前主框里那块板的序号（动画中为小数）。
 */
@Composable
fun DeckStrip(
    panes: List<@Composable () -> Unit>,
    progress: Float,
    gapPx: Float,
    secWpx: Float,
    modifier: Modifier = Modifier,
) {
    val seamColor = MaterialTheme.colorScheme.background
    val boardModifier = Modifier
        .fillMaxSize()
        .clip(RoundedCornerShape(BoardLayout.Shape))
    Box(modifier.fillMaxSize()) {
        Layout(
            content = {
                panes.forEach { pane ->
                    Box(boardModifier, contentAlignment = Alignment.TopCenter) { pane() }
                }
                // 缝带盖片（最后一块 child）
                Box(Modifier.background(seamColor))
            },
            measurePolicy = { measurables, constraints ->
                val windowW = constraints.maxWidth.toFloat()
                val h = constraints.maxHeight
                val p = progress
                val tileCount = (measurables.size - 1).coerceAtLeast(0) // 最后一块是缝带盖片
                val placed = measurables.take(tileCount).mapIndexed { i, m ->
                    val slot = deckSlot(i, p, windowW, secWpx, gapPx)
                    Triple(m.measure(Constraints.fixed(slot.w.roundToInt(), h)), slot.x.roundToInt(), i)
                }
                val seamX = (windowW - secWpx - gapPx).roundToInt().coerceAtLeast(0)
                val seamTile = measurables.lastOrNull()
                    ?.measure(Constraints.fixed(gapPx.roundToInt().coerceAtLeast(1), h))
                layout(constraints.maxWidth, constraints.maxHeight) {
                    placed.forEach { (pl, x, _) -> pl.place(x, 0) }
                    seamTile?.place(seamX, 0)
                }
            }
        )
    }
}

/**
 * 「水平纸条」板组里第 [index] 块板的矩形（手机端 2026-11-21 拍板「笔记三级全做成滑动」）。
 *
 * 一条横向胶片上排着任意多块板，相框（视口）压着**两块**：主框（弹性宽 mainW）+
 * 副框（定宽 secW）。`progress` 是「现在哪块板在主框」（可为小数，动画中）：
 *
 *  · progress == index：这块板在**主框**（x=0，宽 mainW = windowW − secW − gap）。
 *  · progress == index − 1：这块板滑进了**副框**（宽从 mainW 连续收窄到 secW = 自动改排版）。
 *  · progress == index + 1：这块板从左缘**滑入主框**。
 *  · progress == index − 2：这块板完全滑出**右缘**。
 *
 * 纯函数（无 Compose 依赖）。
 */
data class DeckSlot(val x: Float, val w: Float)

fun deckSlot(index: Int, progress: Float, windowW: Float, secW: Float, gap: Float): DeckSlot {
    val mainW = (windowW - secW - gap).coerceAtLeast(0f)
    val delta = progress - index
    return when {
        delta <= 0f -> DeckSlot(x = delta * mainW, w = mainW)
        delta <= 1f -> DeckSlot(
            x = delta * (mainW + gap),
            w = mainW + (secW - mainW) * delta
        )
        else -> DeckSlot(
            x = (mainW + gap) + (delta - 1f) * secW,
            w = secW
        )
    }
}

/**
 * 「纸条钻入」多级导航（手机端 BoardDeck 直译；BoardDrill 两级特例暂不移植，桌面首用是三级）。
 *
 * 笔记页宽屏层级导航：`[笔记本网格|最近笔记]` → 点笔记本 `[笔记列表|笔记本网格]` →
 * 点笔记 `[编辑器|笔记列表]` —— 相框不动、一条横向纸条整体右抽；返回集体左移。
 *
 * **桌面差异**：手机版用 `PredictiveBackHandler` 跟手系统预测返回——桌面无该通道，
 * 返回由壳层/页面程序化调（ESC 键/返回按钮把 level 状态退一级，
 * 这里的 LaunchedEffect(level) 会自动 animateTo 过渡）。
 *
 * 滑出内容不蒸发的约定：**板内容自己保留最后一次非空数据**（调用侧 lastBook/lastNote）。
 */
@Composable
fun BoardDeck(
    level: Int,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    detailWidth: Dp = BoardLayout.DetailWidth,
    panes: List<@Composable () -> Unit>,
) {
    // 初值直接落在当前层级：窗口跨过两板阈值瞬间接到深层时不再从 0 播全程。
    val progress = remember { Animatable(level.toFloat()) }
    LaunchedEffect(level) { progress.animateTo(level.toFloat(), Motion.pageSlide()) }
    // onBack 供桌面返回入口（ESC/按钮）显式调用：外部退一级状态，上面的 animateTo 走过渡。
    // （手机版的 PredictiveBackHandler 跟手拖拽在桌面无对应通道，暂不实现。）
    val density = androidx.compose.ui.platform.LocalDensity.current
    val gapPx = with(density) { BoardLayout.Gap.toPx() }
    val secWpx = with(density) { detailWidth.toPx() }
    DeckStrip(panes = panes, progress = progress.value, gapPx = gapPx, secWpx = secWpx, modifier = modifier)
}
