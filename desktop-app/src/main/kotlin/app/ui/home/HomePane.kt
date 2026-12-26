package app.ui.home

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ui.common.BoardHeader
import app.ui.common.BoardLayout
import app.ui.common.BoardSubHeader
import app.ui.common.CompletionRing
import app.ui.common.PaneActionRow
import app.ui.common.PaneChip
import app.ui.common.PaneSectionBlock
import app.ui.common.PaneStatRing
import app.ui.common.PaneTitleRow
import app.ui.common.SplitBoards
import app.ui.common.Motion
import app.ui.common.boardFrameViewport
import app.ui.common.canSplit
import app.ui.common.pressScale
import app.ui.common.subPageTransitionSpec
import app.ui.common.winSizeOf
import io.github.m0use001.planability.desktop.core.store.JsonStore
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * P2 首页 —— 手机平板形态的两板构成（phone-c，2026-12-19 重排）。
 *
 * 之前这里是「整页裸时间轴」：没有板、没有板头、右板整个不存在——与手机
 * `ui/home/HomeScreen.kt` 宽屏构成（主框=板头+时间轴、副框=今日概览四节块）差一整层。
 *
 * 主框（左板）：BoardHeader「今天」+ 单日时间轴（数据直读 JsonStore，与聊天/笔记同源）。
 *   手机板头还有搜索钮与「评分/完成」胶囊：桌面版没有全局搜索页、也没有每日评分数据源，
 *   **不画假入口**（差异记 `◆/planability-tablet-mode-truth.md`）。
 * 副框（右板）：今日概览 = 完成率环 + 待办节块 + 快捷（专注/日历）；手机还有「今日评分」
 *   节块（完成率/屏幕/睡眠），桌面版屏幕与睡眠数据未接 → 整节不画（同上）。
 *
 * 「红线滚到视口中央」沿用手机端 v59 口径：滚动定位按 TimelineGrid 回传的**同一份**
 * TimelineLayout 映射算，宿主不自己算第二套（各算一套=错位的病根）。
 */
@Composable
fun HomePane(
    store: JsonStore,
    modifier: Modifier = Modifier,
    onOpenFocus: () -> Unit = {},
    onOpenPlan: () -> Unit = {},
    onOpenCalendar: () -> Unit = {},
    onOpenSearch: () -> Unit = {},
) {
    var todos by remember { mutableStateOf(listOf<JSONObject>()) }
    LaunchedEffect(Unit) {
        fun reload() { todos = store.live("todos") }
        reload()
        store.observe.collect { reload() }
    }
    val todayKey = LocalDate.now().toString()
    val todayTodos = todos.filter { looseDate(it.optString("date"))?.toString() == todayKey }
    val score = scoreOf(
        total = todayTodos.size,
        done = todayTodos.count { it.optString("status") == "done" },
        // 屏幕时间 = ScreenTimeTracker 真采；睡眠桌面无来源 → null（不扣分、界面写「未接入」）
        screenMinutes = app.shell.ScreenTimeTracker.todayMinutes(),
        sleepMinutes = null,
    )
    var sub by remember { mutableStateOf<String?>(null) }
    BoxWithConstraints(modifier.fillMaxSize()) {
        if (winSizeOf(maxWidth).canSplit()) {
            SplitBoards(
                twoPane = true,
                modifier = Modifier.fillMaxSize().boardFrameViewport(),
                primary = {
                    // 子页钻入动画（手机 BoardDrill / PredictiveBackOverlay 的桌面等价）：
                    // 评分详情从右推入、时间轴让位（唯一过渡口径 subPageTransitionSpec）
                    AnimatedContent(
                        targetState = sub,
                        transitionSpec = { subPageTransitionSpec(targetState != null) },
                        label = "home-sub-push",
                        modifier = Modifier.fillMaxSize(),
                    ) { s ->
                        if (s == "score") {
                            ScoreDetailBoard(score = score, onBack = { sub = null })
                        } else {
                            HomeTimelineBoard(store, score, onOpenScore = { sub = "score" }, onOpenSearch = onOpenSearch)
                        }
                    }
                },
                secondary = { HomeTodayPane(store, score, onOpenFocus, onOpenPlan, onOpenCalendar) },
            )
        } else {
            Surface(
                modifier = Modifier.fillMaxSize().padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 12.dp),
                shape = RoundedCornerShape(BoardLayout.Shape),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                AnimatedContent(
                    targetState = sub,
                    transitionSpec = { subPageTransitionSpec(targetState != null) },
                    label = "home-sub-push-narrow",
                    modifier = Modifier.fillMaxSize(),
                ) { s ->
                    if (s == "score") ScoreDetailBoard(score = score, onBack = { sub = null })
                    else HomeTimelineBoard(store, score, onOpenScore = { sub = "score" }, onOpenSearch = onOpenSearch)
                }
            }
        }
    }
}

/** 主框：板头（搜索钮 + 评分胶囊）+ 时间轴（宽窄窗共用同一份）。 */
@Composable
private fun HomeTimelineBoard(store: JsonStore, score: DayScore, onOpenScore: () -> Unit, onOpenSearch: () -> Unit = {}) {
    var date by remember { mutableStateOf(LocalDate.now()) }
    Column(Modifier.fillMaxSize()) {
        BoardHeader(
            title = if (date == LocalDate.now()) "今天" else date.format(DateTimeFormatter.ofPattern("M月d日")),
            subtitle = date.format(DateTimeFormatter.ofPattern("yyyy年M月d日 EEEE")),
            leading = {
                IconButton(onClick = onOpenSearch, modifier = Modifier.pressScale()) {
                    Icon(Icons.Rounded.Search, "搜索")
                }
            },
            actions = { ScorePill(score, onOpenScore) },
        )
        // 视口高度给时间轴做「矮时不留死白」的撑满
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val viewportH = maxHeight
            var timelineLayout by remember { mutableStateOf<TimelineLayout?>(null) }
            val scroll = rememberScrollState()

            // 现在线滚到视口中央：只在"今天"且首次拿到布局时定位一次（手机端 v59 同款）
            LaunchedEffect(date, timelineLayout, viewportH) {
                val tl = timelineLayout ?: return@LaunchedEffect
                if (date != LocalDate.now()) return@LaunchedEffect
                val now = java.time.LocalDateTime.now()
                val target = tl.minuteToDp(now.hour * 60 + now.minute)
                val y = (target - viewportH.value / 2).coerceIn(0f, tl.totalHeightDp)
                scroll.scrollTo(y.toInt())
            }

            Column(Modifier.fillMaxWidth().verticalScroll(scroll)) {
                TimelineGrid(
                    store = store,
                    date = date,
                    viewportHeightDp = viewportH,
                    onLayout = { timelineLayout = it },
                )
            }
        }
    }
}

/** 副框：今日概览（未选中时右板不许空——这里恒有内容或恒有如实空态）。 */
@Composable
private fun HomeTodayPane(store: JsonStore, score: DayScore, onOpenFocus: () -> Unit, onOpenPlan: () -> Unit, onOpenCalendar: () -> Unit = {}) {
    var todos by remember { mutableStateOf(listOf<JSONObject>()) }
    var schedules by remember { mutableStateOf(listOf<JSONObject>()) }
    LaunchedEffect(Unit) {
        fun reload() {
            todos = store.live("todos")
            schedules = store.live("schedules")
        }
        reload()
        store.observe.collect { reload() }
    }
    val today = LocalDate.now()
    val todayTodos = todos.filter { looseDate(it.optString("date")) == today }
    val done = todayTodos.count { it.optString("status") == "done" }
    val pending = todayTodos.filter { it.optString("status") != "done" }
    val todaySched = schedules
        .filter { looseDate(it.optString("startIso").take(10)) == today }
        .sortedBy { it.optString("startIso") }
    val frac = if (todayTodos.isEmpty()) 0f else done.toFloat() / todayTodos.size

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        BoardHeader(title = "今日概览", subtitle = today.format(DateTimeFormatter.ofPattern("yyyy年M月d日")))
        Column(Modifier.fillMaxWidth().padding(horizontal = BoardLayout.Padding)) {
            PaneTitleRow("完成率")
            PaneStatRing(
                fraction = frac,
                headline = "${(frac * 100).toInt()}%",
                subline = if (todayTodos.isEmpty()) "今天没有待办" else "完成 $done / ${todayTodos.size} 项",
                chips = listOf("日程 ${todaySched.size}", "待办 ${todayTodos.size}"),
            )
            Spacer(Modifier.height(16.dp))

            PaneSectionBlock(title = "待办", titleTrailing = { PaneChip("${pending.size}/${todayTodos.size}") }) {
                if (pending.isEmpty()) {
                    Text(
                        if (todayTodos.isEmpty()) "今天没有待办" else "今天的待办都完成了",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                pending.take(6).forEach { e ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 5.dp)) {
                        Box(
                            Modifier.size(8.dp).clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary)
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            e.optString("title"), style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            e.optString("time"), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Spacer(Modifier.height(16.dp))

            PaneSectionBlock("快捷") {
                PaneActionRow(
                    onClick = onOpenFocus, icon = Icons.Rounded.Timer, title = "专注", subtitle = "番茄钟 · 正计时",
                    trailing = { Text("开始", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) },
                )
                PaneActionRow(
                    onClick = onOpenCalendar, icon = Icons.Rounded.CalendarMonth, title = "日历", subtitle = "月视图 · 倒数日",
                    trailing = { Text("打开", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) },
                )
            }
            Spacer(Modifier.height(16.dp))

            // 今日评分（手机右板同名节块）：完成率/屏幕真数据，睡眠如实写「未接入」
            PaneSectionBlock("今日评分") {
                ScoreLine("完成率", "${(score.rate * 100).roundToInt()}%")
                ScoreBar(score.rate)
                Spacer(Modifier.height(6.dp))
                ScoreLine(
                    "屏幕",
                    score.screenMinutes?.let { m -> "${m} 分${if (score.screenPenalty > 0) " −${score.screenPenalty}" else ""}" }
                        ?: "未接入",
                )
                Spacer(Modifier.height(4.dp))
                ScoreLine("睡眠", "未接入（手机端健康数据）")
                Spacer(Modifier.height(8.dp))
                Text(
                    "综合 ${score.score} 分",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

/** 宽松日期解析（`yyyy-M-d` / ISO 前 10 位；解析不了返回 null，不抛）。 */
private fun looseDate(text: String): LocalDate? = runCatching {
    val t = text.trim()
    if (t.length >= 10) LocalDate.parse(t.take(10)) else LocalDate.parse(t)
}.getOrNull()

/**
 * 评分胶囊（手机 HomeCards.ScorePill 现版逐行对齐，第十四批）：
 * 「评分 <大数字> │ 完成 <大数字>%」——标签 labelMedium 0.75 透明、数值 titleMedium Bold，
 * 四段按基线对齐（alignByBaseline）；两个数字各有 animateFloatAsState(Motion.quick) 滚动过渡
 * （打卡/取消/百分比变化时平滑走过去，不再跳变）；高 40dp、全圆药丸、horizontal 12、段间 5dp。
 */
@Composable
private fun ScorePill(score: DayScore, onClick: () -> Unit) {
    val pct = (score.rate * 100).toInt()
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .height(40.dp)
            .pressScale()
            .clip(RoundedCornerShape(percent = 50))
            .background(MaterialTheme.colorScheme.tertiaryContainer)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp)
            .semantics { contentDescription = "评分 ${score.score}，完成率 $pct%，查看评分详情" },
    ) {
        val scoreF by animateFloatAsState(score.score.toFloat(), Motion.quick(), label = "scorePillScore")
        val pctF by animateFloatAsState(pct.toFloat(), Motion.quick(), label = "scorePillPct")
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(
                "评分",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.75f),
                modifier = Modifier.alignByBaseline(),
            )
            Text(
                "${scoreF.roundToInt()}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.alignByBaseline(),
            )
            Box(
                Modifier.align(Alignment.CenterVertically)
                    .width(1.dp).height(16.dp)
                    .background(MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.35f)),
            )
            Text(
                "完成",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.75f),
                modifier = Modifier.alignByBaseline(),
            )
            Text(
                "${pctF.roundToInt()}%",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.alignByBaseline(),
            )
        }
    }
}

/**
 * 今日评分详情页（手机 v19.2「评分拆解」的桌面等价）：完成率 / 屏幕 / 睡眠三段，
 * 每段给**算式**而不是只给结果——用户要能看懂分是怎么扣的。
 * 睡眠在桌面没有来源，如实写「未接入」且注明不扣分。
 */
@Composable
private fun ScoreDetailBoard(score: DayScore, onBack: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        BoardSubHeader(title = "今日评分", backIcon = Icons.AutoMirrored.Rounded.ArrowBack, onBack = onBack)
        Column(
            Modifier.fillMaxWidth().padding(horizontal = BoardLayout.Padding, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                app.ui.common.CompletionRing(score.rate, sizeDp = 64, strokeDp = 7)
                Spacer(Modifier.width(16.dp))
                Column {
                    Text("${score.score} 分", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                    Text(
                        "完成率 ${(score.rate * 100).roundToInt()}%（${score.done}/${score.total}）" +
                            if (score.screenPenalty + score.sleepPenalty > 0)
                                " − 扣分 ${score.screenPenalty + score.sleepPenalty}" else "",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            PaneSectionBlock("完成率") {
                ScoreLine("今日待办", "${score.done} / ${score.total} 完成")
                ScoreBar(score.rate)
                Text(
                    "评分 = 完成率×100 − 屏幕超时扣分 − 睡眠不足扣分（与手机同一公式）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            PaneSectionBlock("屏幕时间") {
                val mins = score.screenMinutes
                if (mins == null) {
                    Text(
                        "还没采到今天的前台数据（应用刚启动或窗口不在前台）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    ScoreLine("今日前台", "${mins} 分钟")
                    val top = app.shell.ScreenTimeTracker.topToday()
                    top.forEach { (name, sec) ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                            Text(name, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                            Text(
                                "${sec / 60} 分", style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    ScoreLine(
                        "超时扣分",
                        if (score.screenPenalty > 0) "-${score.screenPenalty}（超 480 分钟上限）" else "0（未超 480 分钟）",
                    )
                }
            }
            PaneSectionBlock("睡眠") {
                Text(
                    "桌面版没有睡眠数据来源（手机端来自健康记录）→ 本项**不扣分**，也不拿 0 分钟冒充。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ScoreLine(label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ScoreBar(fraction: Float) {
    Box(
        Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Box(
            Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(MaterialTheme.colorScheme.primary),
        )
    }
}
