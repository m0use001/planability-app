package app.ui.plan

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ui.common.BoardLayout
import app.ui.common.BoardSubHeader
import app.ui.common.PaneEmptyBlock
import app.ui.common.pressScale
import io.github.m0use001.planability.desktop.core.store.JsonStore
import io.github.m0use001.planability.shared.AppTime
import org.json.JSONObject
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit

/**
 * 打卡面板（第二十五批 Top10，手机 `ui/plan/CheckinBoardScreen` **只读诚实子集**）。
 *
 * 数据链：手机 PhoneDump 导出 `checkin_records` + todos 的监督/数据记录配置（本批契约）→
 * 桌面「导入备份」进本地集合 → 本页浏览。
 *
 * **诚实边界（两条硬缺口，不摆假能力）**：
 * 1. **打卡动作不摆**：桌面写的 checkin_records 没有回流手机的通道（手机不消费桌面导出，
 *    且下次手机导出会整集合覆盖）——摆了打卡钮=数据会丢。文案注明「打卡在手机端」。
 * 2. **完成率/欠账判定不做**：手机的 rate/missed/补交信用分依赖重复规则引擎
 *    （Recurrence.parseTodoRule/occurrencesSince，桌面无此链）——本页只做**记录侧**统计
 *    （总数/连续 streak/月历点/逐条记录），不承诺手机 CheckinLedger 同口径。
 */
object CheckinCore {

    /** 候选（手机 loadBoardCandidates 的字段子集）：监督开 / 数据记录开 / 有打卡记录。 */
    fun candidates(todos: List<JSONObject>, records: List<JSONObject>): List<JSONObject> {
        val withRecords = records.mapNotNull { r ->
            r.optString("todoId").takeIf { it.isNotBlank() }
        }.toSet()
        return todos.filter { t ->
            t.optBoolean("supervisionEnabled") || t.optBoolean("dataRecordEnabled") ||
                t.optString("id") in withRecords
        }
    }

    /** 某待办的打卡记录（dump todoId 与 todos.id 同为 sid 字符串口径），按 dayKey 倒序。 */
    fun recordsOf(records: List<JSONObject>, todoId: String): List<JSONObject> =
        records.filter { it.optString("todoId") == todoId }
            .sortedByDescending { it.optLong("date") }

    /** 连续打卡 streak：从最近一天往回数日期连续（dayKey=当日 0 点毫秒）。 */
    fun streak(dates: List<Long>): Int {
        if (dates.isEmpty()) return 0
        val days = dates.distinct().sortedDescending().map {
            java.time.Instant.ofEpochMilli(it).atZone(AppTime.zone).toLocalDate()
        }
        var n = 1
        for (i in 1 until days.size) {
            if (ChronoUnit.DAYS.between(days[i], days[i - 1]) == 1L) n++ else break
        }
        return n
    }

    /** 月历有记录日（dayKey → LocalDate）。 */
    fun monthMarks(records: List<JSONObject>, ym: YearMonth): Set<LocalDate> =
        records.mapNotNull { r ->
            runCatching {
                java.time.Instant.ofEpochMilli(r.optLong("date"))
                    .atZone(AppTime.zone).toLocalDate()
            }.getOrNull()
        }.filter { it.year == ym.year && it.month == ym.month }.toSet()

    /** 类型徽章文案（监督 / 数据记录 kind）。 */
    fun badge(t: JSONObject): String = when {
        t.optBoolean("supervisionEnabled") -> "监督"
        t.optBoolean("dataRecordEnabled") -> t.optString("dataRecordLabel")
            .ifBlank { t.optString("dataRecordKind").ifBlank { "数据记录" } }
        else -> "打卡"
    }
}

/** 打卡面板整板（列表 ⇄ 详情）。 */
@Composable
fun CheckinPane(store: JsonStore, modifier: Modifier = Modifier, onBack: () -> Unit) {
    var tick by remember { mutableStateOf(0) }
    val todos = remember(tick) { store.live("todos") }
    val records = remember(tick) { store.live("checkin_records") }
    val items = remember(tick) { CheckinCore.candidates(todos, records) }
    var selectedId by remember { mutableStateOf<String?>(null) }

    val selected = items.firstOrNull { it.optString("id") == selectedId }

    Column(
        modifier.fillMaxSize()
            .clip(RoundedCornerShape(BoardLayout.Shape))
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        BoardSubHeader(
            title = if (selected == null) "打卡" else "打卡详情",
            backIcon = Icons.AutoMirrored.Rounded.ArrowBack,
            onBack = { if (selected != null) selectedId = null else onBack() },
        )
        if (selected == null) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(horizontal = BoardLayout.Padding, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    "打卡动作在手机端（桌面没有回流通道，写了会被下次同步覆盖）；完成率/欠账判定也在手机端。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                if (items.isEmpty()) {
                    PaneEmptyBlock("还没有带打卡配置的待办——在手机上给待办开监督或数据记录后，这里会汇总")
                }
                items.forEach { t ->
                    val mine = CheckinCore.recordsOf(records, t.optString("id"))
                    val dates = mine.map { it.optLong("date") }
                    CheckinRow(
                        title = t.optString("title").ifBlank { "（无标题）" },
                        badge = CheckinCore.badge(t),
                        subtitle = if (mine.isEmpty()) "还没有打卡记录"
                        else "共 ${mine.size} 次 · 连续 ${CheckinCore.streak(dates)} 天",
                        onClick = { selectedId = t.optString("id") },
                    )
                }
                Spacer(Modifier.height(16.dp))
            }
        } else {
            CheckinDetail(
                todo = selected,
                records = CheckinCore.recordsOf(records, selected.optString("id")),
                onBack = { selectedId = null },
            )
        }
    }
}

/** 一行候选（18dp 卡：标题 + 类型徽章 + 记录统计） */
@Composable
private fun CheckinRow(title: String, badge: String, subtitle: String, onClick: () -> Unit) {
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
                Text(title, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.width(6.dp))
                Text(
                    badge,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                )
            }
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(
            Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 详情：统计三枚 + 近两月日历点 + 逐条记录（全只读） */
@Composable
private fun CheckinDetail(todo: JSONObject, records: List<JSONObject>, onBack: () -> Unit) {
    val dates = records.map { it.optLong("date") }
    val today = LocalDate.now()
    val ym = remember { YearMonth.from(today) }
    val marks = remember(records, ym) { CheckinCore.monthMarks(records, ym) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = BoardLayout.Padding, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(todo.optString("title").ifBlank { "（无标题）" }, style = MaterialTheme.typography.titleMedium)
        // 统计三枚
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatPill("${records.size}", "总打卡")
            StatPill("${CheckinCore.streak(dates)}", "连续天")
            StatPill(
                records.firstOrNull()?.let {
                    java.time.Instant.ofEpochMilli(it.optLong("date"))
                        .atZone(AppTime.zone).toLocalDate().let { d -> "${d.monthValue}/${d.dayOfMonth}" }
                } ?: "—",
                "最近一次",
            )
        }
        // 月历点（当月有记录的日期画实心点）
        Text("${ym.year}年${ym.monthValue}月", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        MonthDots(ym, marks)
        // 记录列表
        Text("记录", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        if (records.isEmpty()) {
            Text("还没有打卡记录", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        records.take(50).forEach { r ->
            val day = runCatching {
                java.time.Instant.ofEpochMilli(r.optLong("date")).atZone(AppTime.zone).toLocalDate()
            }.getOrNull()
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    day?.let { "${it.year}-${it.monthValue}-${it.dayOfMonth}" } ?: "—",
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f),
                )
                val kind = r.optString("kind")
                val num = r.optString("numValue")
                val unit = r.optString("unit")
                val text = r.optString("textValue")
                Text(
                    when {
                        text.isNotBlank() -> text
                        num.isNotBlank() && num != "0.0" -> "$num$unit"
                        else -> kind.ifBlank { "打卡" }
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (records.size > 50) {
            Text("仅显示最近 50 条（共 ${records.size} 条）", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(
            "打卡动作与完成率判定在手机端——桌面只浏览记录（无回流通道与重复规则引擎）。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
    }
}

/** 当月日历 7 列点阵（有记录日画 primary 实心点） */
@Composable
private fun MonthDots(ym: YearMonth, marks: Set<LocalDate>) {
    val first = ym.atDay(1)
    val lead = (first.dayOfWeek.value + 6) % 7
    val days = ym.lengthOfMonth()
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth()) {
            listOf("一", "二", "三", "四", "五", "六", "日").forEach {
                Text(
                    it, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        val rows = (lead + days + 6) / 7
        repeat(rows) { r ->
            Row(Modifier.fillMaxWidth()) {
                repeat(7) { c ->
                    val idx = r * 7 + c - lead
                    Box(Modifier.weight(1f).height(32.dp), contentAlignment = Alignment.Center) {
                        if (idx in 0 until days) {
                            val d = ym.atDay(idx + 1)
                            val on = d in marks
                            Box(
                                Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (on) MaterialTheme.colorScheme.primaryContainer
                                        else androidx.compose.ui.graphics.Color.Transparent,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    "${d.dayOfMonth}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (on) MaterialTheme.colorScheme.onPrimaryContainer
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatPill(value: String, label: String) {
    Column(
        Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
