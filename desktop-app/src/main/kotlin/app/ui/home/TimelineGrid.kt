package app.ui.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.ui.common.pressScale
import app.ui.common.wobbleOn
import io.github.m0use001.planability.desktop.core.store.JsonStore
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * 桌面版单日时间轴 —— 从手机端 `ui/home/TimelineGrid.kt` 直译（P2 首页）。
 *
 * ## 口径（全部沿用手机端拍板，一处都不另起炉灶）
 * - **24 小时恒 64dp**（[TimelineLayout.HOUR_HEIGHT_DP]），不压缩不分档（手机 v59 复盘铁律）；
 * - 网格线合成一张 Canvas 一次画 24 条（2026-10-27 滚动卡顿优化，逐像素同位）；
 * - 线/块的 y 必须走 `minuteToDp(...).dp.toPx()`——dp 当 px 用就是「整点横线全挤顶部」
 *   的既有事故（2026-11-19 手机端根修）；
 * - 块完成度渐进压暗（done/percent 插值，不二值跳变，2026-11-15 口径）；
 * - 整块限宽 680dp 居中（`widthIn` 在 `fillMaxWidth` **之前**，adaptiveColumn 铁律）。
 *
 * ## 桌面差异（真源差异，不是偷工）
 * - 数据源 = [JsonStore]（直读 Electron `%APPDATA%\planability-desktop\data\`）：
 *   schedules 是 `startIso`/`endIso` 字符串、todos 是 `date`+`time` 字符串——
 *   没有手机端 Room 的 epochMilli `due`/`endAt`，也没有 labels/place/percentDone 字段；
 *   块色统一 primary（Electron 数据无标签），副标题只有 note。
 * - 无自动化块（automations 集合的 dailyHour 语义属后续批次对齐）。
 */

// ---------------------------------------------------------------------------
// 桌面版 SeedColors.tone —— 手机版用 android.graphics.Color.HSVToColor，桌面 JVM
// 没有；HSBtoRGB 是同一套 HSV 数学（java.awt 纯计算，headless 可用）。AppTheme 当前
// 固定暗色（见 app/ui/AppTheme.kt），dark 钉 true；明暗切换上线时这里一起换。
// ---------------------------------------------------------------------------

const val DESKTOP_DARK = true

fun seedTone(hue: Float, dark: Boolean = DESKTOP_DARK): Color {
    val rgb = java.awt.Color.HSBtoRGB(((hue % 360f + 360f) % 360f) / 360f,
        if (dark) 0.58f else 0.60f, if (dark) 0.68f else 0.52f)
    return Color((rgb shr 16) and 0xFF, (rgb shr 8) and 0xFF, rgb and 0xFF)
}

// ---------------------------------------------------------------------------
// TodoProgress 三态判定 —— 从手机端 data/TodoProgress.kt 直译（桌面 todo 数据
// 当前无 percentDone 字段，但渲染端保留参数形状：Electron 数据补字段时渲染已就位）。
// ---------------------------------------------------------------------------

object TodoProgress {
    private fun isEnabled(percentDone: Int): Boolean = percentDone >= 0

    fun showsCheck(done: Boolean, percentDone: Int): Boolean =
        if (isEnabled(percentDone)) percentDone >= 100 else done

    fun showsProgressFill(percentDone: Int): Boolean = isEnabled(percentDone) && percentDone >= 1

    fun showsSolidChecked(done: Boolean, percentDone: Int): Boolean =
        showsCheck(done, percentDone) && !showsProgressFill(percentDone)

    /** 满格 ⇔ 100%（<100 一律乘 0.96 缩尺，对齐手机端 SHORT_OF_FULL_SCALE）。 */
    fun fillFraction(percentDone: Int): Float {
        val p = percentDone.coerceIn(0, 100)
        if (p >= 100) return 1f
        return (p / 100f) * 0.96f
    }
}

// ---------------------------------------------------------------------------
// 待办状态胶囊（手机 ui/common/TodoStatusPill.kt 直译）：三态电池语言——
// 空轮廓 / 进度填充 / 实心挖孔勾。挖孔勾必须画在 Offscreen 层 + BlendMode.Clear。
// ---------------------------------------------------------------------------

@Composable
fun TodoStatusPill(done: Boolean, percentDone: Int, tint: Color, modifier: Modifier = Modifier) {
    val showCheck = TodoProgress.showsCheck(done, percentDone)
    val showSolidChecked = TodoProgress.showsSolidChecked(done, percentDone)
    val showProgressFill = TodoProgress.showsProgressFill(percentDone)
    Box(
        modifier
            // 三态翻转（空→进度→完成、完成→撤销）胶囊抖一下——手机 TodoStatusPill 同款；
            // 首组不抖由 wobbleOn 的 seen 门闩兜住（一次性触发，页级不给）。
            .wobbleOn(trigger = if (showCheck) 2 else if (percentDone > 0) 1 else 0, scaleTo = 1.12f)
            .size(width = 20.dp, height = 13.dp)
            // 描边只在没有勾时画（有勾时 border 会盖住挖孔——手机端实测教训）
            .then(if (showCheck) Modifier else Modifier.border(1.5.dp, tint, RoundedCornerShape(50))),
        contentAlignment = Alignment.Center
    ) {
        if (showSolidChecked) {
            val enterAlpha = remember { androidx.compose.animation.core.Animatable(0f) }
            LaunchedEffect(Unit) { enterAlpha.animateTo(1f, app.ui.common.Motion.quick()) }
            Box(
                Modifier
                    .matchParentSize()
                    .graphicsLayer {
                        alpha = enterAlpha.value
                        compositingStrategy = CompositingStrategy.Offscreen
                    }
            ) {
                Box(Modifier.matchParentSize().clip(RoundedCornerShape(50)).background(tint))
                Canvas(Modifier.matchParentSize()) { punchCheckHole() }
            }
        } else if (showProgressFill) {
            Box(
                Modifier
                    .matchParentSize()
                    .clip(RoundedCornerShape(50))
                    .graphicsLayer { if (showCheck) compositingStrategy = CompositingStrategy.Offscreen }
            ) {
                Box(Modifier.matchParentSize().background(tint.copy(alpha = 0.15f)))
                val frac by androidx.compose.animation.core.animateFloatAsState(
                    targetValue = TodoProgress.fillFraction(percentDone),
                    animationSpec = app.ui.common.Motion.quick(), label = "pillFill"
                )
                Box(Modifier.fillMaxWidth(frac).fillMaxHeight().background(tint))
                if (showCheck) Canvas(Modifier.matchParentSize()) { punchCheckHole() }
            }
        }
    }
}

/** 从当前合成层「挖」出勾（Check 轮廓 path 原样照搬，按字形包围盒放大）。 */
private fun DrawScope.punchCheckHole() {
    val glyphW = 17.59f
    val glyphH = 13.41f
    val k = size.width * 0.68f / glyphW
    val ox = (size.width - glyphW * k) / 2f - 3.41f * k
    val oy = (size.height - glyphH * k) / 2f - 5.59f * k
    val path = androidx.compose.ui.graphics.Path().apply {
        moveTo(ox + 9f * k, oy + 16.17f * k)
        lineTo(ox + 4.83f * k, oy + 12f * k)
        lineTo(ox + 3.41f * k, oy + 13.41f * k)
        lineTo(ox + 9f * k, oy + 19f * k)
        lineTo(ox + 21f * k, oy + 7f * k)
        lineTo(ox + 19.59f * k, oy + 5.59f * k)
        close()
    }
    drawPath(path, color = Color.Black, blendMode = androidx.compose.ui.graphics.BlendMode.Clear)
}

// ---------------------------------------------------------------------------
// 数据组装：JsonStore → TimelineBlock
// ---------------------------------------------------------------------------

/** yyyy-M-d / yyyy-MM-dd 通用解析（Electron 数据两种都有，LocalDate.parse 只认后者）。 */
internal fun parseLooseDate(s: String): LocalDate? {
    val p = s.trim().split("-")
    if (p.size != 3) return null
    return runCatching { LocalDate.of(p[0].toInt(), p[1].toInt(), p[2].toInt()) }.getOrNull()
}

/** "HH:mm"（兼容 "H:mm"）→ 当日分钟；非法回 null。 */
internal fun parseHm(s: String): Int? {
    val p = s.trim().split(":")
    if (p.size < 2) return null
    val h = p[0].trim().toIntOrNull() ?: return null
    val m = p[1].trim().toIntOrNull() ?: return null
    if (h !in 0..23 || m !in 0..59) return null
    return h * 60 + m
}

/**
 * 当天块集（schedules：startIso 同日；todos：date 字段同日，done 照画、渲染压暗）。
 * 无结束时间时回退 +30 分钟（对齐手机端 em<=sm 的 30 分钟保底）。
 */
fun buildDayBlocks(store: JsonStore, date: LocalDate): List<TimelineBlock> {
    val out = mutableListOf<TimelineBlock>()
    val primary = Color.Unspecified  // 组合期由渲染处替换（见 TimelineGrid 内色值）

    store.live("schedules").forEach { e ->
        val startIso = e.optString("startIso")
        if (startIso.length < 10) return@forEach
        if (parseLooseDate(startIso.take(10)) != date) return@forEach
        val t = startIso.drop(11)
        val sm = parseHm(if (t.length >= 5) t.take(5) else t) ?: return@forEach
        val endIso = e.optString("endIso")
        var em = if (endIso.length >= 16) parseHm(endIso.drop(11).take(5)) ?: (sm + 30) else sm + 30
        if (em <= sm) em = sm + 30
        out.add(
            TimelineBlock(
                kind = "schedule", refId = e.optString("id"), title = e.optString("title"),
                startMin = sm.coerceIn(0, 1439), endMin = em.coerceAtMost(1440),
                color = primary, note = e.optString("note")
            )
        )
    }
    store.live("todos").forEach { e ->
        val d = parseLooseDate(e.optString("date")) ?: return@forEach
        if (d != date) return@forEach
        val sm = parseHm(e.optString("time")) ?: return@forEach
        out.add(
            TimelineBlock(
                kind = "todo", refId = e.optString("id"), title = e.optString("title"),
                startMin = sm.coerceIn(0, 1410), endMin = (sm + 30).coerceAtMost(1440),
                color = primary,
                done = e.optString("status") == "done"
            )
        )
    }
    return out
}

// ---------------------------------------------------------------------------
// 时间轴主体
// ---------------------------------------------------------------------------

/** 单日时间轴：块按起止分钟绝对定位、重叠分列、现在线（只读展示）。 */
@Composable
fun TimelineGrid(
    store: JsonStore,
    date: LocalDate,
    onBlockClick: (TimelineBlock) -> Unit = {},
    /** 手机端 v59：布局回传宿主（滚动定位共用同一份映射），桌面宿主同口径。 */
    onLayout: (TimelineLayout) -> Unit = {},
    /** 时间轴比视口矮时撑满不留死白（0=不撑）。 */
    viewportHeightDp: Dp = 0.dp,
) {
    val today = remember { LocalDate.now() }
    val isToday = date == today
    var nowMin by mutableIntStateOf(LocalDateTime.now().let { it.hour * 60 + it.minute })
    // 现在线每 30 秒自动刷新（组合期只算一次会停在进入页面时刻）
    LaunchedEffect(isToday) {
        if (!isToday) return@LaunchedEffect
        while (true) {
            delay(30_000)
            nowMin = LocalDateTime.now().let { it.hour * 60 + it.minute }
        }
    }

    // 数据版本：store 变更 → 重读（对齐手机端 Graph.dataVersion 的刷新语义）
    var dataVersion by mutableIntStateOf(0)
    LaunchedEffect(store) {
        store.observe.collect { dataVersion++ }
    }

    // 无标签字段（Electron 数据）→ 无标签块 = primary（与手机端无标签日程同口径）
    val primary = MaterialTheme.colorScheme.primary
    val blocks = remember(dataVersion, date, primary) {
        buildDayBlocks(store, date).map { b ->
            if (b.color == Color.Unspecified) b.copy(color = primary) else b
        }
    }
    val laid = remember(blocks) { layoutBlocks(blocks) }

    // 宽屏不自制时间轴：24 小时恒 64dp，与手机完全一致（2026-11-19 手机端拍板）
    val timelineLayout = remember(viewportHeightDp) {
        TimelineLayout.build(
            contentHours = (0..23).toSet(),
            fillHeightDp = viewportHeightDp.value
        )
    }
    val layoutCallback by rememberUpdatedState(onLayout)
    LaunchedEffect(timelineLayout) { layoutCallback(timelineLayout) }

    // 整块限宽居中——widthIn 必须在 fillMaxWidth 之前（v58 教训：反过来 minWidth 被钉死）
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        BoxWithConstraints(
            Modifier
                .widthIn(max = WideTimelineMaxWidth)
                .fillMaxWidth()
                .height((timelineLayout.totalHeightDp + 8).dp)
        ) {
            val colW = maxWidth - TimelineLayout.GUTTER_DP.dp - TimelineLayout.GRID_END_INSET_DP.dp
            // 小时数字垂直居中骑在分割线上（0 点不上移，避免越出网格顶部）
            val hourLabelH = with(LocalDensity.current) { MaterialTheme.typography.titleMedium.lineHeight.toDp() }
            val gridColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f)

            // 刻度与网格线
            Row(Modifier.fillMaxSize()) {
                Column(Modifier.width(TimelineLayout.GUTTER_DP.dp)) {
                    repeat(24) { h ->
                        Box(Modifier.height(timelineLayout.hourHeightsDp[h].dp)) {
                            Text(
                                "%02d".format(h),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isToday && h == nowMin / 60) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .offset(y = if (h == 0) 0.dp else -(hourLabelH / 2))
                                    .padding(start = 6.dp)
                            )
                        }
                    }
                }
                Column(Modifier.weight(1f).padding(end = TimelineLayout.GRID_END_INSET_DP.dp)) {
                    // 合成一张画布一次 drawLine×24（2026-10-27 滚动卡顿优化）；
                    // y 必须 .dp.toPx()——dp 当 px 用就是「整点横线全挤顶部」的既有事故
                    Canvas(Modifier.fillMaxWidth().height(timelineLayout.totalHeightDp.dp)) {
                        repeat(24) { i ->
                            val y = timelineLayout.hourTopDp(i).dp.toPx()
                            drawLine(
                                color = gridColor,
                                start = Offset(0f, y), end = Offset(size.width, y),
                                strokeWidth = 5f, cap = StrokeCap.Round
                            )
                        }
                    }
                }
            }

            // 现在线：error 纯色 2dp 线 + 纯色圆点，无描边（2026-11-25 用户四连定稿）
            if (isToday) {
                val nowY = timelineLayout.minuteToDp(nowMin).dp
                val nowTone = MaterialTheme.colorScheme.error
                Box(
                    Modifier
                        .offset(y = nowY - 2.dp)
                        .padding(start = TimelineLayout.GUTTER_DP.dp, end = TimelineLayout.GRID_END_INSET_DP.dp)
                        .fillMaxWidth()
                        .zIndex(6f)
                ) {
                    Box(Modifier.fillMaxWidth().height(2.dp).background(nowTone, RoundedCornerShape(1.dp)))
                    Box(
                        Modifier
                            .offset(x = (-4).dp, y = (-4).dp)
                            .size(10.dp)
                            .background(nowTone, CircleShape)
                    )
                }
            }

            // 事件块
            laid.forEach { laidBlock ->
                val b = laidBlock.block
                val rawTop = timelineLayout.minuteToDp(b.startMin).dp
                val hDp = (timelineLayout.minuteToDp(b.endMin) - timelineLayout.minuteToDp(b.startMin))
                    .coerceAtLeast(TimelineLayout.MIN_BLOCK_DP.toFloat()).dp
                val laneW = colW / laidBlock.lanes
                val xDp = TimelineLayout.GUTTER_DP.dp + laneW * laidBlock.lane
                // 完成度渐进压暗（done=1.0；percent 插值；Electron 数据无 percent → done 两态）
                val progress = when {
                    b.done -> 1f
                    b.percentDone in 0..100 -> b.percentDone / 100f
                    else -> 0f
                }
                // 入场淡入+短上滑，只按日期播一次（数据刷新不重播）
                var entered by remember(date) { mutableStateOf(false) }
                val appear by androidx.compose.animation.core.animateFloatAsState(
                    targetValue = if (entered) 1f else 0f,
                    animationSpec = app.ui.common.Motion.quick(), label = "blockAppear"
                )
                LaunchedEffect(date) {
                    delay(120)
                    entered = true
                }
                Box(
                    Modifier
                        .offset(x = xDp + 2.dp, y = rawTop + 1.dp)
                        .graphicsLayer {
                            alpha = appear
                            translationY = (1f - appear) * 8.dp.toPx()
                        }
                        .width(laneW - 5.dp)
                        .height(hDp - 2.dp)
                        // pressScale 必须在 clip/background 之前（graphicsLayer 只包住链上更里侧）
                        .pressScale()
                        .clip(RoundedCornerShape(9.dp))
                        .background(b.color.copy(alpha = 0.9f - (0.9f - 0.28f) * progress))
                        .combinedClickable(onClick = { onBlockClick(b) })
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                        .zIndex(3f)
                ) {
                    TimelineBlockBody(b = b, hDp = hDp, progress = progress)
                }
            }
        }
    }
}

// 限宽 680dp（手机端 ui/common/AdaptivePane.kt 同名常量直译）
private val WideTimelineMaxWidth: Dp = 680.dp

/**
 * 块内容的唯一一份渲染（手机端 v78「日程块信息详细度同步首页时间轴」口径直译）：
 * 标题恒显示；副文字 ≥64dp、时间区间 ≥46dp、备注 ≥88dp（≥128dp 三行）。
 * 完成度同时压暗标题与副文字（0.85→0.35）。
 */
@Composable
internal fun TimelineBlockBody(
    b: TimelineBlock,
    hDp: Dp,
    progress: Float,
) {
    // 块底色可能是白色，标题写死白色=白底白字；按亮度翻转（手机端 v28 口径）
    val onBlock = if (b.color.luminance() > 0.6f) Color(0xFF1A1C22) else Color.White
    val dimTitle = MaterialTheme.colorScheme.onSurfaceVariant
    val titleColor = androidx.compose.ui.graphics.lerp(
        onBlock, dimTitle, (progress * 0.85f).coerceIn(0f, 1f)
    )
    val subAlpha = 0.85f - (0.85f - 0.35f) * progress

    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (b.kind == "todo") {
                TodoStatusPill(done = b.done, percentDone = b.percentDone, tint = titleColor)
                Spacer(Modifier.width(7.dp))
            }
            Text(
                b.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                lineHeight = MaterialTheme.typography.titleSmall.lineHeight,
                modifier = Modifier.weight(1f)
            )
        }
        if (hDp.value >= 64 && b.subtitle.isNotBlank()) {
            Text(
                b.subtitle,
                style = MaterialTheme.typography.labelMedium,
                color = onBlock.copy(alpha = subAlpha.coerceAtMost(0.85f)),
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        if (hDp.value >= 46) {
            Text(
                "%02d:%02d".format(b.startMin / 60, b.startMin % 60) +
                    "-%02d:%02d".format(b.endMin / 60, b.endMin % 60),
                style = MaterialTheme.typography.labelMedium,
                color = onBlock.copy(alpha = (subAlpha * 0.88f).coerceAtMost(0.75f)),
                maxLines = 1
            )
        }
        // 备注压在时间之后（2026-10-21「备注跟时间挤在一起」），高度不够先截备注
        if (b.note.isNotBlank() && hDp.value >= 88) {
            Spacer(Modifier.height(2.dp))
            Text(
                b.note.replace('\n', ' ').trim(),
                style = MaterialTheme.typography.labelSmall,
                color = onBlock.copy(alpha = (subAlpha * 0.73f).coerceAtMost(0.62f)),
                maxLines = if (hDp.value >= 128) 3 else 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
