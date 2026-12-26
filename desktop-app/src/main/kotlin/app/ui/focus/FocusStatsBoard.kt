package app.ui.focus

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import app.ui.common.BoardLayout
import app.ui.common.BoardSubHeader
import app.ui.common.PaneEmptyBlock
import app.ui.common.PaneSectionBlock
import app.ui.common.PaneStatRow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 专注统计页（手机 v76 起是「钻入页」而非弹窗；桌面同形态）。
 *
 * 数据只有一个来源：[FocusLedger] 的 `focus.json` 流水（`[{at, seconds}]`，与 Electron 同契约）。
 * 这里只做聚合展示，不新增存储或口径——四格 = 近30天分钟/日均/番茄段数/最长一天，
 * 近 30 天柱与小时分布都从同一份流水现算。
 */
@Composable
fun FocusStatsBoard(ledger: FocusLedger, onBack: () -> Unit) {
    val zone = ZoneId.systemDefault()
    val entries = ledger.all().filter { it.second > 0 }
    val byDay = entries.groupingBy { Instant.ofEpochMilli(it.first).atZone(zone).toLocalDate() }
        .fold(0) { acc, e -> acc + e.second / 60 }
    val today = LocalDate.now()
    val days = (29 downTo 0).map { today.minusDays(it.toLong()) }
    val dayMinutes = days.map { d -> d to (byDay[d] ?: 0) }
    val maxDay = maxOf(1, dayMinutes.maxOfOrNull { it.second } ?: 1)
    val totalMin = dayMinutes.sumOf { it.second }
    val activeDays = dayMinutes.count { it.second > 0 }
    val avg = if (activeDays == 0) 0 else totalMin / activeDays
    val longest = dayMinutes.maxOfOrNull { it.second } ?: 0
    val byHour = entries.groupingBy { Instant.ofEpochMilli(it.first).atZone(zone).hour }
        .fold(0) { acc, e -> acc + e.second / 60 }
    val hours = (6..23).toList()
    val maxHour = maxOf(1, hours.maxOfOrNull { byHour[it] ?: 0 } ?: 1)
    var streak = 0
    for (i in dayMinutes.indices.reversed()) {
        if (dayMinutes[i].second > 0) streak++ else break
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        BoardSubHeader(title = "专注统计", backIcon = Icons.AutoMirrored.Rounded.ArrowBack, onBack = onBack)
        Column(
            Modifier.fillMaxWidth().padding(horizontal = BoardLayout.Padding, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (entries.isEmpty()) {
                PaneEmptyBlock("还没有完成的专注段——跑完一段计时后会出现在这里")
            }
            PaneStatRow(
                listOf(
                    "$totalMin" to "近30天分钟",
                    "$avg" to "日均",
                    "${entries.size}" to "番茄段数",
                    "$longest" to "最长一天",
                )
            )
            PaneSectionBlock("近 30 天") {
                Row(
                    Modifier.fillMaxWidth().height(88.dp),
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    dayMinutes.forEach { (_, m) ->
                        Box(
                            Modifier
                                .weight(1f)
                                .fillMaxHeight(if (m == 0) 0.03f else (m.toFloat() / maxDay).coerceIn(0.06f, 1f))
                                .clip(RoundedCornerShape(2.dp))
                                .background(
                                    if (m == 0) MaterialTheme.colorScheme.surfaceVariant
                                    else MaterialTheme.colorScheme.primary
                                ),
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "${days.first().monthValue}/${days.first().dayOfMonth} — ${today.monthValue}/${today.dayOfMonth} · 连续 $streak 天",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (entries.isNotEmpty()) {
                PaneSectionBlock("时段分布") {
                    hours.chunked(6).forEach { row ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            row.forEach { h ->
                                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("$h", style = MaterialTheme.typography.labelSmall)
                                    Spacer(Modifier.height(2.dp))
                                    Box(
                                        Modifier
                                            .height((6 + 26 * ((byHour[h] ?: 0)) / maxHour).dp)
                                            .fillMaxWidth(0.5f)
                                            .clip(RoundedCornerShape(2.dp))
                                            .background(MaterialTheme.colorScheme.primary),
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        "${byHour[h] ?: 0}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                    Text(
                        "柱高按各小时专注分钟（6–23 时）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                "口径：只计**完成并落账**的专注段（与手机 focus 会话 completed 同语义）；计时中未落账的这一段不在里面。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
        }
    }
}
