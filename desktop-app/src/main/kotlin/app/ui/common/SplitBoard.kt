package app.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 桌面版「主从两栏」材质与分栏决策（P1，从手机端 `ui/common/SplitBoard.kt` 移植，
 * 2026-11-20 手机端从计划页提取收敛）。
 *
 * 与手机版的三处差异（桌面特有，别照抄回去）：
 *  1. **无系统栏 inset**：手机版的 `statusBarsPadding`/`navAvoidPadding`（NavShell 底栏避让）
 *     在桌面不存在 → 删掉 `applyTopInset/applyBottomInset` 参数，壳层双倍 inset 的坑在
 *     桌面天然不存在；
 *  2. **无触感返回**：`HapticBackButton` → 普通 IconButton；
 *  3. 分栏判定仍然**先算宽度够不够再看选中态**（[MasterDetail.paneOf]）——600~839dp
 *     硬上两栏把左板压成 220dp 的老缺陷与平台无关，桌面窄窗同样会踩。
 *
 * 三条硬约定（与手机版一致）：
 *  1. **两板同网格**：同圆角、同底色，栏间 12dp **白缝**（不是 VerticalDivider）；
 *  2. **板头长在板面上**（[BoardHeader]），不嵌浮起标题栏；
 *  3. 常量口径与手机端一致（380 侧栏 / 960 主列），两端对齐好验收。
 */
object BoardLayout {
    /** 两块板的圆角。 */
    val Shape: Dp = 24.dp

    /** 栏间白缝：分隔靠留白与底色，不靠线。 */
    val Gap: Dp = 12.dp

    /** 板内统一内缩（板头、分节内容）。 */
    val Padding: Dp = 16.dp

    /** 表单/列表型详情板宽度（手机端 WideSecondaryWidth 同口径）。 */
    val DetailWidth: Dp = 380.dp

    /** 内容型详情板（文件预览、笔记编辑器）的最大宽度——留给正文的读长。 */
    val ContentDetailWidth: Dp = 480.dp

    /** 左板最小可用宽度：比一部手机的内容宽度略宽，分组列表才读得开。 */
    val MinListWidth: Dp = 380.dp

    /** 宽屏「扁平行」之间的 1dp 细线两端内缩量。 */
    val RowDividerInset: Dp = 14.dp

    /**
     * 相框底部内缩（2026-12-19 对齐真机平板形态）：手机是导航条避让 + 16dp 余量，
     * 桌面无导航条，取 16dp。真机实测板底距屏底 16dp；此前桌面没有这一段，板贴窗口底。
     */
    val FrameBottom: Dp = 16.dp
}

/** 一页在宽屏下的三态：单列 / 两栏且右栏是概览 / 两栏且右栏是选中项详情。 */
enum class DetailPane {
    /** 单列（窄窗）：行为与手机窄屏一致。 */
    Single,

    /** 两栏，右栏是「这一页的概览」（未选中时不许空着）。 */
    Overview,

    /** 两栏，右栏是选中条目的内联详情/编辑器。 */
    Detail,
}

object MasterDetail {
    /**
     * 详情板宽度：
     *  · 表单/列表型详情 → 固定 [BoardLayout.DetailWidth]（380dp）；
     *  · 内容型详情（文件预览、笔记编辑器）→ 取内容宽的 40%，夹在 380~480dp。
     */
    fun detailWidthFor(contentWidth: Dp, content: Boolean): Dp =
        if (!content) BoardLayout.DetailWidth
        else (contentWidth * 0.40f).coerceIn(BoardLayout.DetailWidth, BoardLayout.ContentDetailWidth)

    /**
     * 分栏判定：**先算宽度够不够，再看选中态**。
     * 宽度不够时选中态没有任何分栏含义——直接 [DetailPane.Single]。
     */
    fun paneOf(contentWidth: Dp, detailWidth: Dp, hasSelection: Boolean): DetailPane = when {
        contentWidth - detailWidth < BoardLayout.MinListWidth -> DetailPane.Single
        hasSelection -> DetailPane.Detail
        else -> DetailPane.Overview
    }
}

/**
 * 两栏骨架。`twoPane = false` 时**只渲染 [primary]**——窄窗路径由页面自己保持原样。
 * 详情板宽度走 [detailWidth]（内容型页面传 `detailWidthFor(..., true)`）。
 *
 * 手机版 v69 的 transparent 模式（壳层 pager「框不动」）桌面暂无宿主，保留几何语义
 * 供后续壳层使用：无外距/无底色，两列精确填满父盒，`clip(shape)` 保留。
 */
@Composable
fun SplitBoards(
    twoPane: Boolean,
    modifier: Modifier = Modifier,
    detailWidth: Dp = BoardLayout.DetailWidth,
    /** 定宽那一板放**左边**（默认在右）。笔记页是反过来的形态。 */
    fixedFirst: Boolean = false,
    /** 板底由壳层固定框绘制（无外距/无底色；桌面暂无该宿主，预留）。 */
    transparent: Boolean = false,
    primary: @Composable BoxScope.() -> Unit,
    secondary: @Composable BoxScope.() -> Unit = {},
) {
    val boardColor = MaterialTheme.colorScheme.surfaceContainerLow
    val shape = RoundedCornerShape(BoardLayout.Shape)
    if (twoPane && transparent) {
        Row(modifier.fillMaxSize()) {
            if (fixedFirst) {
                Box(Modifier.width(detailWidth).fillMaxHeight().clip(shape), contentAlignment = Alignment.TopCenter) { secondary() }
                Spacer(Modifier.width(BoardLayout.Gap))
                Box(Modifier.weight(1f).fillMaxHeight().clip(shape), contentAlignment = Alignment.TopCenter) { primary() }
            } else {
                Box(Modifier.weight(1f).fillMaxHeight().clip(shape), contentAlignment = Alignment.TopCenter) { primary() }
                Spacer(Modifier.width(BoardLayout.Gap))
                Box(Modifier.width(detailWidth).fillMaxHeight().clip(shape), contentAlignment = Alignment.TopCenter) { secondary() }
            }
        }
        return
    }
    Row(
        modifier
            .fillMaxSize()
            .then(
                if (twoPane) Modifier.padding(
                    start = BoardLayout.Gap,
                    end = BoardLayout.Gap,
                    top = BoardLayout.Gap - 4.dp,
                    bottom = BoardLayout.FrameBottom,
                ) else Modifier
            )
    ) {
        val fixedModifier = Modifier.width(detailWidth).clip(shape).background(boardColor)
        val flexibleModifier = Modifier
            .weight(1f)
            .then(if (twoPane) Modifier.clip(shape).background(boardColor) else Modifier)
        if (twoPane && fixedFirst) {
            Box(fixedModifier.fillMaxHeight(), contentAlignment = Alignment.TopCenter) { secondary() }
            Spacer(Modifier.width(BoardLayout.Gap))
            Box(flexibleModifier.fillMaxHeight(), contentAlignment = Alignment.TopCenter) { primary() }
        } else {
            Box(flexibleModifier.fillMaxHeight(), contentAlignment = Alignment.TopCenter) { primary() }
            if (twoPane) {
                Spacer(Modifier.width(BoardLayout.Gap))
                Box(fixedModifier.fillMaxHeight(), contentAlignment = Alignment.TopCenter) { secondary() }
            }
        }
    }
}

/**
 * 壳层框区的内容裁剪盒。外距公式与 [SplitBoards] 的框外距**逐字同源**（同一文件，改一处必须
 * 同步另一处，否则页面内容与框错位）。
 *
 * 相框内缩 = 真机平板形态实测（2026-12-19，1600×1000dp 虚拟屏）：
 * 上 8 / 下 16 / 左右 12，板间缝 12，右板定宽 380。手机的下 16 是 `navAvoidPadding()`
 * 的「导航条 + 16dp 余量」，桌面没有导航条，直接取这 16dp——少了它板底会贴到窗口边。
 */
fun Modifier.boardFrameViewport(): Modifier =
    this
        .padding(
            start = BoardLayout.Gap,
            end = BoardLayout.Gap,
            top = BoardLayout.Gap - 4.dp,
            bottom = BoardLayout.FrameBottom,
        )
        .clipToBounds()

/**
 * 板头：标题 +（可选）副标题 + 前后插槽，直接长在板面上。
 * 不要在板内再嵌浮起标题栏（浮起圆角+投影 = 第二种材质）。
 *
 * 手机版 v69 铁律保留：标题列恒定 ≥48dp——带不带 actions 板头同线
 * （专注页左右板板头不齐的实锤根修）。
 */
@Composable
fun BoardHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    /** 副标题的富内容插槽（与 [subtitle] 互斥）。 */
    subtitleContent: (@Composable () -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    actions: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(
                start = if (leading != null) 4.dp else BoardLayout.Padding,
                end = 8.dp,
                top = 8.dp,
                bottom = 8.dp,
            )
    ) {
        leading?.invoke()
        Column(
            Modifier.weight(1f).heightIn(min = 48.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitleContent != null) {
                Spacer(Modifier.height(4.dp))
                subtitleContent()
            } else if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        actions?.invoke()
    }
}

/** 板内子页顶栏（返回 + 标题 + actions；桌面无触感，普通 IconButton）。 */
@Composable
fun BoardSubHeader(
    title: String,
    backIcon: ImageVector,
    onBack: () -> Unit,
    actions: (@Composable () -> Unit)? = null,
) {
    BoardHeader(title = title, leading = { IconButton(onClick = onBack) { Icon(backIcon, "返回") } }, actions = actions)
}

/**
 * 板内分组标题（板内不再嵌同材质 Card——两种材质叠加正是「内容块割裂」的来源；
 * 板内层次靠 标题 + 扁平行 + 细线）。
 */
@Composable
fun BoardSectionTitle(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier.padding(start = BoardLayout.Padding, top = 12.dp, bottom = 4.dp),
    )
}

/** 板内分节线（板头 / 控制区 与列表之间）。 */
@Composable
fun BoardDivider() {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
}

/** 分组列表的行间细线（两端缩进 [BoardLayout.RowDividerInset]）。 */
@Composable
fun BoardRowDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = BoardLayout.RowDividerInset),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
    )
}

/**
 * 主新建按钮（手机 ui/common/Ui.kt MediumFab 直译，第七批）：**圆形** 56dp 标准 FAB
 * + M3 默认 primaryContainer 配色 + pressScale。
 * 手机 v60/v62 定案：宽屏贴主板右下角、单列底边居中——摆位由调用点 modifier 决定，
 * 这里只锁形状与配色（桌面旧版用默认圆角方块 + primary 实色，两种材质都不对）。
 */
@Composable
fun MediumFab(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    androidx.compose.material3.FloatingActionButton(
        onClick = onClick,
        shape = androidx.compose.foundation.shape.CircleShape,
        modifier = modifier.pressScale(),
        content = content,
    )
}
