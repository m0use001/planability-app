package app.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ui.common.AppFilterChip
import app.ui.common.BoardLayout
import app.ui.common.BoardSubHeader
import app.ui.common.PaneEmptyBlock
import app.ui.common.motionEnter
import app.ui.common.pressScale
import io.github.m0use001.planability.data.Countdown
import io.github.m0use001.planability.desktop.core.store.JsonStore
import io.github.m0use001.planability.shared.toLocalDate
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/**
 * 倒数日（第二十三批，盘点 Top8 倒数日挂账的数据链闭环；手机 `PlanScreen.CountdownManageScreen`
 * + `CalendarView` 月历角标语义的桌面直译）。
 *
 * 数据链：手机 PhoneDump 导出 `countdowns` 集合（本批契约）→ 桌面「导入备份」mergeDump 进
 * `countdowns.json` → 本页列表 + 月历角标消费。桌面本地也用同集合（upsert/purge，与手机
 * dump 经 mergeDump 自然合并）。
 *
 * 纯函数 [CountdownCore] 可单测：解析/月角标/剩余天数/文案，全部与手机实体口径同源
 * （`Countdown.nextDate/weekdayLabel/kindLabel` 直接复用 shared 实体，不抄逻辑）。
 */
object CountdownCore {

    /** JSON → 实体（桌面 e_xxx 字符串 id 不进 Long 主键——操作键用 JSON 自己的 id） */
    fun parse(o: JSONObject): Countdown = Countdown(
        id = 0,
        title = o.optString("title"),
        target = o.optLong("target"),
        repeatYearly = o.optBoolean("repeatYearly"),
        note = o.optString("note"),
        weekday = o.optInt("weekday", -1),
        dayOfMonth = o.optInt("dayOfMonth", -1),
    )

    /**
     * 当月角标日（手机 CalendarView 同语义）：每周几型=月内所有该周几；每月几号型=月内该号
     * （小月取月末）；其余（固定日/每年）=target 落在当月才标。
     */
    fun marks(items: List<JSONObject>, ym: YearMonth): Set<LocalDate> = buildSet {
        val from = ym.atDay(1)
        val to = ym.atEndOfMonth()
        for (o in items) {
            val c = parse(o)
            if (c.weekly) {
                var d = from
                while (!d.isAfter(to)) {
                    if (d.dayOfWeek.value == c.weekday) add(d)
                    d = d.plusDays(1)
                }
            } else if (c.monthly) {
                add(ym.atDay(minOf(c.dayOfMonth, ym.lengthOfMonth())))
            } else {
                val t = c.target.toLocalDate()
                if (t.year == ym.year && t.month == ym.month) add(t)
            }
        }
    }

    /** 距下一次出现的天数（实体 nextDate 同口径：0=就是今天，负=已过） */
    fun daysLeft(o: JSONObject, today: LocalDate): Long =
        ChronoUnit.DAYS.between(today, parse(o).nextDate(today))

    /** 日期行文案（手机列表行同构）：每周五 / 每月5号（大月取月末）/ 2026年12月25日 */
    fun dateLabel(o: JSONObject): String {
        val c = parse(o)
        return when {
            c.weekly -> "每" + (c.weekdayLabel() ?: "")
            c.monthly -> "每月${c.dayOfMonth}号（大月取月末）"
            else -> c.target.toLocalDate().let { "${it.year}年${it.monthValue}月${it.dayOfMonth}日" }
        }
    }

    /** 类型胶囊（手机 kindLabel + 「每年」；固定一次性返回 null 不摆） */
    fun kindBadge(o: JSONObject): String? {
        val c = parse(o)
        return when {
            c.weekly -> c.weekdayLabel()
            c.monthly -> "每月${c.dayOfMonth}号"
            c.repeatYearly -> "每年"
            else -> null
        }
    }

    /** 类型档（编辑对话框 chips 用）：0 一次 / 1 每年 / 2 每周几 / 3 每月几号 */
    fun typeOf(o: JSONObject): Int {
        val c = parse(o)
        return when {
            c.weekly -> 2
            c.monthly -> 3
            c.repeatYearly -> 1
            else -> 0
        }
    }

    /** 保存用 JSON（upsert 补 id/createdAt/updatedAt；target 对周期型是占位——同手机表注释） */
    fun toJson(
        id: String?,
        title: String,
        type: Int,
        date: LocalDate,
        weekday: Int,
        dayOfMonth: Int,
        note: String,
    ): JSONObject = JSONObject().apply {
        if (id != null) put("id", id)
        put("title", title)
        put(
            "target",
            date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
        )
        put("repeatYearly", type == 1)
        put("weekday", if (type == 2) weekday else -1)
        put("dayOfMonth", if (type == 3) dayOfMonth else -1)
        if (note.isNotBlank()) put("note", note)
    }
}

/**
 * 倒数日列表板（月历顶栏 Flag 入口的落点）：列表 + 新建/编辑对话框 + 删除。
 * 行样式对齐手机（18dp 圆角卡 + 大字标题 + 类型胶囊 + 日期行 + 右侧剩余天数）。
 */
@Composable
fun CountdownPane(store: JsonStore, modifier: Modifier = Modifier, onBack: () -> Unit = {}) {
    var items by remember { mutableStateOf(listOf<JSONObject>()) }
    fun reload() {
        items = store.live("countdowns").sortedByDescending {
            // 手机 allOrdered 口径：先按「下一次出现」近的在前——纯排序用 target 即可（周期型占位）
            it.optLong("target")
        }
    }
    reload()
    androidx.compose.runtime.LaunchedEffect(Unit) { store.observe.collect { reload() } }

    var editing by remember { mutableStateOf<JSONObject?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    val today = LocalDate.now()

    Column(
        modifier.fillMaxSize()
            .clip(RoundedCornerShape(BoardLayout.Shape))
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        BoardSubHeader(
            title = "倒数日",
            backIcon = Icons.AutoMirrored.Rounded.ArrowBack,
            onBack = onBack,
            actions = {
                IconButton(onClick = { editing = null; showEditor = true }) {
                    Icon(Icons.Rounded.Add, "新建")
                }
            },
        )
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = BoardLayout.Padding, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (items.isEmpty()) {
                PaneEmptyBlock("记录值得纪念的日子")
            }
            items.forEach { o ->
                CountdownRow(o, today) {
                    editing = o
                    showEditor = true
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }

    if (showEditor) {
        CountdownEditor(
            store = store,
            initial = editing,
            onDismiss = { showEditor = false },
        )
    }
}

/** 一行倒数日（手机列表行同构：18dp 卡 + 标题/类型胶囊 + 日期 + 右侧剩余天数） */
@Composable
private fun CountdownRow(o: JSONObject, today: LocalDate, onClick: () -> Unit) {
    val days = CountdownCore.daysLeft(o, today)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .pressScale()
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .clickable(onClick = onClick)
            .padding(16.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(o.optString("title"), style = MaterialTheme.typography.titleLarge)
                CountdownCore.kindBadge(o)?.let { kind ->
                    Spacer(Modifier.width(6.dp))
                    Text(
                        kind,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
            }
            Text(
                CountdownCore.dateLabel(o),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (days == 0L) {
            Text(
                "就是今天",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold,
            )
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (days > 0) "还有 " else "已过 ",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    "${kotlin.math.abs(days)}",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    " 天",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

/** 新建/编辑对话框（手机编辑器字段同集：标题/类型/日期/每周几/每月几号/备注 + 删除） */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CountdownEditor(
    store: JsonStore,
    initial: JSONObject?,
    onDismiss: () -> Unit,
) {
    var title by remember { mutableStateOf(initial?.optString("title") ?: "") }
    var type by remember { mutableStateOf(CountdownCore.typeOf(initial ?: JSONObject())) }
    val initDate = initial?.let { CountdownCore.parse(it).target.toLocalDate() } ?: LocalDate.now()
    var date by remember { mutableStateOf(initDate) }
    var weekday by remember { mutableStateOf(initial?.optInt("weekday", 1)?.takeIf { it in 1..7 } ?: 1) }
    var dayOfMonth by remember { mutableStateOf(initial?.optInt("dayOfMonth", 1)?.takeIf { it in 1..31 } ?: 1) }
    var note by remember { mutableStateOf(initial?.optString("note") ?: "") }
    var pickDate by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    AlertDialog(
        modifier = Modifier.motionEnter(),
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "新建倒数日" else "编辑倒数日") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("一次", "每年", "每周几", "每月几号").forEachIndexed { i, label ->
                        AppFilterChip(selected = type == i, onClick = { type = i }, label = label)
                    }
                }
                when (type) {
                    0, 1 -> Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "${date.year}年${date.monthValue}月${date.dayOfMonth}日",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        TextButton(onClick = { pickDate = true }) { Text("选日期") }
                    }
                    2 -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日").forEachIndexed { i, label ->
                            AppFilterChip(
                                selected = weekday == i + 1,
                                onClick = { weekday = i + 1 },
                                label = label,
                            )
                        }
                    }
                    else -> Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("每月", style = MaterialTheme.typography.bodyLarge)
                        OutlinedTextField(
                            value = dayOfMonth.toString(),
                            onValueChange = { s ->
                                s.filter { it.isDigit() }.toIntOrNull()?.let { n ->
                                    dayOfMonth = n.coerceIn(1, 31)
                                }
                            },
                            singleLine = true,
                            modifier = Modifier.width(72.dp),
                        )
                        Text("号（大月取月末）", style = MaterialTheme.typography.bodyLarge)
                    }
                }
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text("备注（可选）") },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (initial != null) {
                    TextButton(
                        onClick = { confirmDelete = true },
                        modifier = Modifier.align(Alignment.End),
                    ) { Text("删除", color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = title.isNotBlank(),
                onClick = {
                    store.upsert(
                        "countdowns",
                        CountdownCore.toJson(
                            id = initial?.optString("id"),
                            title = title.trim(),
                            type = type,
                            date = date,
                            weekday = weekday,
                            dayOfMonth = dayOfMonth,
                            note = note.trim(),
                        ),
                    )
                    onDismiss()
                },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )

    if (pickDate) {
        val dateState = rememberDatePickerState(
            initialSelectedDateMillis = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
        )
        DatePickerDialog(
            onDismissRequest = { pickDate = false },
            confirmButton = {
                TextButton(onClick = {
                    dateState.selectedDateMillis?.let { ms ->
                        date = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate()
                    }
                    pickDate = false
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { pickDate = false }) { Text("取消") } },
        ) { DatePicker(state = dateState) }
    }

    if (confirmDelete) {
        AlertDialog(
            modifier = Modifier.motionEnter(),
            onDismissRequest = { confirmDelete = false },
            title = { Text("删除倒数日") },
            text = { Text("将删除「${initial?.optString("title")}」，不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    initial?.optString("id")?.takeIf { it.isNotBlank() }?.let { store.purge("countdowns", it) }
                    confirmDelete = false
                    onDismiss()
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } },
        )
    }
}
