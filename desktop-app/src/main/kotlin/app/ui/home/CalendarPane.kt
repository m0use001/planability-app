package app.ui.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ui.common.BoardHeader
import app.ui.common.BoardLayout
import app.ui.common.pressScale
import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * 桌面全屏日历（月视图 + 选中日事项）——2026-12-21 phone-c 第十九批，盘点 Top8 补齐。
 *
 * 手机真源 = `ui/home/CalendarView.kt` 的 MonthGrid + SelectedDayAgenda。桌面此前首页
 * 「日历」快捷卡副标题写「月视图 · 倒数日」却只跳计划 tab（无月视图=误导标签），本批补真页。
 *
 * **倒数日（第二十三批闭环，推翻第十九批挂账）**：dump 契约已补导 `countdowns` 集合，
 * 月历角标（数字下 5dp tertiary 点，手机同构）+ 顶栏 Flag 入口 → [CountdownPane] 列表/增删改。
 * 完成度环按桌面真有的数据算（当日待办完成 / 当日日程+待办总数）。
 * 点日期=选中看当天事项；事项行只读（编辑走计划 tab 编辑器，不在此重复一套编辑链）。
 */

/** 月历纯聚合（可单测）：把 schedules/todos 归到「某天 → (完成数, 总数)」。 */
object MonthAgg {
    private val zone: ZoneId get() = ZoneId.systemDefault()

    /** 待办所属日：date 字段（dayKey ms）优先，退回 createdAt。 */
    fun todoDay(o: JSONObject): LocalDate? {
        val d = o.optLong("date", 0L)
        val src = if (d > 0) d else o.optLong("createdAt", 0L)
        if (src <= 0) return null
        return Instant.ofEpochMilli(src).atZone(zone).toLocalDate()
    }

    /** 日程所属日：startIso 前 10 位。 */
    fun scheduleDay(o: JSONObject): LocalDate? =
        o.optString("startIso").takeIf { it.length >= 10 }?.let { runCatching { LocalDate.parse(it.take(10)) }.getOrNull() }

    /** 某天的 (完成数, 总数)：总数=当日日程+当日待办；完成=当日 status=done 待办。 */
    fun completion(day: LocalDate, schedules: List<JSONObject>, todos: List<JSONObject>): Pair<Int, Int> {
        val sched = schedules.count { scheduleDay(it) == day }
        val dayTodos = todos.filter { todoDay(it) == day }
        val done = dayTodos.count { it.optString("status") == "done" }
        return done to (sched + dayTodos.size)
    }

    /** 某天事项（日程 + 待办），各自按当日时刻升序（日程取 startIso 的 HH:mm，待办取 time）。 */
    fun dayItems(day: LocalDate, schedules: List<JSONObject>, todos: List<JSONObject>): List<Pair<String, JSONObject>> {
        val out = mutableListOf<Pair<String, JSONObject>>()
        schedules.filter { scheduleDay(it) == day }.forEach { out += "schedule" to it }
        todos.filter { todoDay(it) == day }.forEach { out += "todo" to it }
        return out.sortedBy { (_, o) ->
            val iso = o.optString("startIso")
            if (iso.length >= 16) iso.drop(11).take(5) else o.optString("time", "99:99")
        }
    }
}

@Composable
fun CalendarPane(store: JsonStore, modifier: Modifier = Modifier, onBack: () -> Unit = {}) {
    var schedules by remember { mutableStateOf(listOf<JSONObject>()) }
    var todos by remember { mutableStateOf(listOf<JSONObject>()) }
    var countdowns by remember { mutableStateOf(listOf<JSONObject>()) }
    fun reload() {
        schedules = store.live("schedules")
        todos = store.live("todos")
        countdowns = store.live("countdowns")
    }
    reload()
    // observe 刷新
    androidx.compose.runtime.LaunchedEffect(Unit) { store.observe.collect { reload() } }

    val today = LocalDate.now()
    var month by remember { mutableStateOf(YearMonth.from(today)) }
    var selected by remember { mutableStateOf(today) }
    // 第二十三批：倒数日列表子页（手机 CalendarView 顶栏 Flag 入口同位；
    // TABLETSHOT_OPEN_COUNTDOWN 初值式出图钩子，与 calendarOpen 同模式）
    var showCountdowns by remember { mutableStateOf(System.getenv("TABLETSHOT_OPEN_COUNTDOWN") == "1") }

    if (showCountdowns) {
        CountdownPane(store = store, modifier = modifier, onBack = { showCountdowns = false })
        return
    }

    Column(
        modifier.fillMaxSize()
            .clip(RoundedCornerShape(BoardLayout.Shape))
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        BoardHeader(
            title = "日历",
            leading = {
                if (onBack != {}) IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回")
                }
            },
        )
        // 月份导航行（手机 v12：返回并入导航行）
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(horizontal = BoardLayout.Padding, vertical = 4.dp),
        ) {
            IconButton(onClick = { month = month.minusMonths(1) }, modifier = Modifier.pressScale()) {
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, "上月")
            }
            Text(
                "${month.year}年${month.monthValue}月",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f).clickable {
                    month = YearMonth.from(today); selected = today
                },
            )
            Text(
                "今天",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { month = YearMonth.from(today); selected = today }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
            IconButton(onClick = { month = month.plusMonths(1) }, modifier = Modifier.pressScale()) {
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "下月")
            }
            // 倒数日入口（手机月历顶栏同位 Flag 按钮）
            IconButton(onClick = { showCountdowns = true }, modifier = Modifier.pressScale()) {
                Icon(Icons.Rounded.Flag, "倒数日", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(4.dp))
        MonthGrid(
            month, selected, today, schedules, todos,
            countdownMarks = CountdownCore.marks(countdowns, month),
            onPick = { selected = it },
        )
        HorizontalDivider(
            Modifier.padding(top = 8.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        )
        DayAgenda(selected, schedules, todos, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun MonthGrid(
    month: YearMonth,
    selected: LocalDate,
    today: LocalDate,
    schedules: List<JSONObject>,
    todos: List<JSONObject>,
    countdownMarks: Set<LocalDate>,
    onPick: (LocalDate) -> Unit,
) {
    val first = month.atDay(1)
    val lead = (first.dayOfWeek.value + 6) % 7
    val days = month.lengthOfMonth()
    val rows = (lead + days + 6) / 7
    Column(
        Modifier.fillMaxWidth().widthIn(max = 560.dp).padding(horizontal = BoardLayout.Padding),
    ) {
        Row(Modifier.fillMaxWidth()) {
            listOf("一", "二", "三", "四", "五", "六", "日").forEach {
                Box(Modifier.weight(1f).height(24.dp), contentAlignment = Alignment.Center) {
                    Text(it, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        repeat(rows) { r ->
            Row(Modifier.fillMaxWidth()) {
                repeat(7) { c ->
                    val idx = r * 7 + c - lead
                    Box(Modifier.weight(1f).height(46.dp), contentAlignment = Alignment.Center) {
                        if (idx in 0 until days) {
                            val d = month.atDay(idx + 1)
                            DayCell(
                                d, d == selected, d == today, MonthAgg.completion(d, schedules, todos),
                                hasCountdown = d in countdownMarks,
                            ) { onPick(d) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DayCell(
    day: LocalDate,
    isSel: Boolean,
    isToday: Boolean,
    completion: Pair<Int, Int>,
    hasCountdown: Boolean = false,
    onClick: () -> Unit,
) {
    val (done, total) = completion
    val progress = if (total > 0) done.toFloat() / total else 0f
    val cellBg = when {
        isSel -> MaterialTheme.colorScheme.primary
        isToday -> MaterialTheme.colorScheme.primaryContainer
        else -> Color.Transparent
    }
    val numColor = when {
        isSel -> MaterialTheme.colorScheme.onPrimary
        isToday -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(42.dp)
            .pressScale()
            .clip(CircleShape)
            .background(cellBg)
            .clickable(onClick = onClick),
    ) {
        val ringTrack = if (isSel) MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.6f)
        else MaterialTheme.colorScheme.surfaceVariant
        val ringFg = if (isSel) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.primary
        Canvas(Modifier.size(38.dp)) {
            val sw = 3.5.dp.toPx()
            drawArc(color = ringTrack, startAngle = -90f, sweepAngle = 360f, useCenter = false, style = Stroke(sw))
            if (progress > 0f) {
                drawArc(color = ringFg, startAngle = -90f, sweepAngle = 360f * progress,
                    useCenter = false, style = Stroke(sw, cap = StrokeCap.Round))
            }
        }
        // 日期 + 倒数日角标（手机同构：数字下方 5dp tertiary 圆点）
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("${day.dayOfMonth}", style = MaterialTheme.typography.bodyMedium, color = numColor)
            if (hasCountdown) {
                Box(
                    Modifier
                        .size(5.dp)
                        .background(MaterialTheme.colorScheme.tertiary, CircleShape),
                )
            }
        }
    }
}

@Composable
private fun DayAgenda(
    day: LocalDate,
    schedules: List<JSONObject>,
    todos: List<JSONObject>,
    modifier: Modifier = Modifier,
) {
    val items = MonthAgg.dayItems(day, schedules, todos)
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState())
        .padding(horizontal = BoardLayout.Padding, vertical = 10.dp)) {
        Text(
            "${day.monthValue}月${day.dayOfMonth}日",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(8.dp))
        if (items.isEmpty()) {
            Text(
                "这一天还没有安排",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            items.forEach { (kind, o) ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(
                                if (kind == "schedule") MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.tertiary
                            )
                    )
                    Spacer(Modifier.size(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            o.optString("title").ifBlank { "（无标题）" },
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        val timeText = if (kind == "schedule") {
                            val iso = o.optString("startIso")
                            if (iso.length >= 16) iso.drop(11).take(5) else ""
                        } else o.optString("time", "")
                        if (timeText.isNotBlank()) {
                            Text(timeText, style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (kind == "todo" && o.optString("status") == "done") {
                        Text("已完成", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}
