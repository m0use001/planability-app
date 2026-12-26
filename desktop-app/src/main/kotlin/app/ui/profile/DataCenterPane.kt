package app.ui.profile

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ai.ShellWiring
import app.ui.common.PaneSectionBlock
import app.ui.common.PaneStatRow
import app.ui.focus.FocusLedger
import io.github.m0use001.planability.desktop.core.DesktopPaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/**
 * 桌面「数据中心」+「周小结」两屏（2026-12-21 phone-c 第十八批，盘点 Top7 补齐）。
 *
 * 手机真源 = `ui/profile/ProfileScreens.kt` DataCenterScreen + `ui/profile/ModelWeeklyAchieve.kt`
 * WeeklySummaryScreen。手机数据中心有 XP 等级卡 / 打卡监督 / 睡眠 / 倒数日——桌面数据层
 * **无 xp / supervision / sleep / countdown 集合**，按假旋钮纪律一律不摆，只画有真链的：
 * 专注流水（FocusLedger）日聚合热力图、各集合规模、屏幕时间（screen_time.json）。
 *
 * 周小结：手机「生成本周小结」先试 LLM 再退模板。桌面同样先试 `wiring.provider.summarize`
 * （失败/离线退模板），落桌面本地集合 `weekly_records`（与 ChatSessionsLedger 同类，本地自建）。
 */

// ==================== 纯聚合（可单测） ====================

/** 数据中心 / 周小结的统计聚合——纯函数，输入原始流水与集合，不碰 Compose / 磁盘。 */
object DataAgg {
    private val zone: ZoneId get() = ZoneId.systemDefault()

    /** 专注流水（at, seconds）→ 按本地日聚合分钟（只计 >0 的天）。 */
    fun focusByDay(entries: List<Pair<Long, Int>>): Map<LocalDate, Int> {
        val out = HashMap<LocalDate, Int>()
        entries.forEach { (at, sec) ->
            if (sec <= 0) return@forEach
            val d = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
            out.merge(d, sec / 60, Int::plus)
        }
        return out
    }

    /** 区间 [from, to]（含端）专注分钟。 */
    fun rangeMinutes(entries: List<Pair<Long, Int>>, from: LocalDate, to: LocalDate): Int {
        val a = from.atStartOfDay(zone).toInstant().toEpochMilli()
        val b = to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        return entries.filter { it.first in a until b }.sumOf { it.second } / 60
    }

    /** 近 n 天逐日分钟（含 0，旧→新）。 */
    fun daily(entries: List<Pair<Long, Int>>, n: Int): List<Pair<LocalDate, Int>> {
        val byDay = focusByDay(entries)
        val today = LocalDate.now(zone)
        return (n - 1 downTo 0).map { d -> val day = today.minusDays(d.toLong()); day to (byDay[day] ?: 0) }
    }

    /** screen_time.json（{日期:{app:秒}}）→ 近 n 天逐日总分钟（旧→新）。 */
    fun screenDaily(raw: JSONObject, n: Int): List<Pair<LocalDate, Int>> {
        val today = LocalDate.now(zone)
        return (n - 1 downTo 0).map { back ->
            val day = today.minusDays(back.toLong())
            val obj = raw.optJSONObject(day.toString())
            var sec = 0
            if (obj != null) {
                val keys = obj.keys()
                while (keys.hasNext()) sec += obj.optInt(keys.next(), 0)
            }
            day to sec / 60
        }
    }

    /** 分钟 → 「X 小时 Y 分」/「Y 分」（手机 formatMinutes 同口径）。 */
    fun fmtMinutes(min: Int): String = if (min >= 60) "${min / 60} 小时 ${min % 60} 分" else "$min 分"
}

/** 周小结统计（本周一起）。 */
data class WeeklyStats(
    val weekStart: LocalDate,
    val doneTodos: Int,
    val focusMin: Int,
    val schedules: Int,
    val notes: Int,
) {
    fun headline(): String =
        "本周（${weekStart.monthValue}月${weekStart.dayOfMonth}日 起）：完成待办 $doneTodos 个，" +
            "专注 ${DataAgg.fmtMinutes(focusMin)}，安排日程 $schedules 场，写下笔记 $notes 篇。"

    /** 模板兜底小结（手机 generate 的 getOrElse 分支同语义）。 */
    fun template(): String {
        val parts = mutableListOf<String>()
        parts += if (doneTodos >= 5) "本周完成了 $doneTodos 件待办，节奏保持得不错。"
        else "本周完成 $doneTodos 件待办，还有余力可以再推进一些。"
        parts += if (focusMin >= 120) "累计专注 ${DataAgg.fmtMinutes(focusMin)}，专注习惯正在成形。"
        else "专注 ${DataAgg.fmtMinutes(focusMin)}，试着每天留一个完整的番茄钟给自己。"
        parts += "下周挑一件最重要的事，提前放进日程里。"
        return parts.joinToString(" ")
    }

    /** 喂给模型的统计行（手机 prompt 同形，去睡眠段——桌面无睡眠数据）。 */
    fun prompt(): String =
        "本周完成待办 $doneTodos 个；专注 ${DataAgg.fmtMinutes(focusMin)}（约 ${focusMin / 25} 个番茄）；" +
            "安排日程 $schedules 场；写下笔记 $notes 篇。"
}

/** 本周统计聚合（纯函数）。 */
object WeeklyAgg {
    fun compute(
        todos: List<JSONObject>, schedules: List<JSONObject>, notes: List<JSONObject>,
        focusEntries: List<Pair<Long, Int>>, today: LocalDate,
    ): WeeklyStats {
        val monday = today.with(TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY))
        val zone = ZoneId.systemDefault()
        val weekStartMs = monday.atStartOfDay(zone).toInstant().toEpochMilli()
        // 完成待办：status=done 且 updatedAt 落在本周（桌面无 done 流水，updatedAt 是完成时刻的近似）
        val done = todos.count {
            it.optString("status") == "done" && it.optLong("updatedAt", 0L) >= weekStartMs
        }
        val focus = DataAgg.rangeMinutes(focusEntries, monday, today)
        val sched = schedules.count {
            val iso = it.optString("startIso")
            iso.isNotEmpty() && runCatching { LocalDate.parse(iso.take(10)) >= monday }.getOrDefault(false) &&
                runCatching { LocalDate.parse(iso.take(10)) <= today }.getOrDefault(false)
        }
        val noteCnt = notes.count {
            it.optLong("createdAt", 0L) >= weekStartMs || it.optLong("updatedAt", 0L) >= weekStartMs
        }
        return WeeklyStats(monday, done, focus, sched, noteCnt)
    }
}

// ==================== 数据中心 ====================

@Composable
fun DataCenterPane(wiring: ShellWiring, modifier: Modifier = Modifier) {
    var tick by remember { mutableStateOf(0) }
    var focusAll by remember { mutableStateOf<List<Pair<Long, Int>>>(emptyList()) }
    var counts by remember { mutableStateOf<List<Pair<String, Int>>>(emptyList()) }
    var screenRaw by remember { mutableStateOf(JSONObject()) }

    LaunchedEffect(tick) {
        withContext(Dispatchers.IO) {
            focusAll = FocusLedger(DesktopPaths.dataDir()).all()
            val st = wiring.store
            counts = listOf(
                "日程总数" to st.live("schedules").size,
                "待办总数" to st.live("todos").size,
                "待办完成" to st.live("todos").count { it.optString("status") == "done" },
                "笔记总数" to st.live("notes").size,
                "笔记本" to st.live("notebooks").size,
                "记忆总数" to st.live("memories").size,
                "会话数" to st.live("chat_sessions").size,
                "项目数" to st.live("projects").size,
            )
            screenRaw = runCatching {
                val f = File(DesktopPaths.dataDir(), "screen_time.json")
                if (f.isFile) JSONObject(f.readText(Charsets.UTF_8)) else JSONObject()
            }.getOrDefault(JSONObject())
        }
    }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("数据中心", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f))
            Button(onClick = { tick++ }) { Text("刷新") }
        }
        Spacer(Modifier.height(12.dp))

        val today = LocalDate.now()
        val monday = today.with(TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY))
        val monthStart = today.withDayOfMonth(1)
        val weekMin = DataAgg.rangeMinutes(focusAll, monday, today)
        val monthMin = DataAgg.rangeMinutes(focusAll, monthStart, today)
        val last7 = DataAgg.rangeMinutes(focusAll, today.minusDays(6), today)
        val total = focusAll.sumOf { it.second } / 60
        PaneStatRow(
            listOf(
                DataAgg.fmtMinutes(weekMin) to "本周专注",
                DataAgg.fmtMinutes(last7) to "近7天",
                DataAgg.fmtMinutes(total) to "累计专注",
                "${counts.firstOrNull { it.first == "待办完成" }?.second ?: 0}" to "待办完成",
            )
        )
        Spacer(Modifier.height(16.dp))

        // 专注热力图：近 20 周 × 7 天（手机 28 周桌面收一档，宽度够看）
        PaneSectionBlock("专注热力图（近 20 周）") {
            FocusHeatmap(DataAgg.focusByDay(focusAll))
        }
        Spacer(Modifier.height(16.dp))

        // 共用柱状图（第二十二批）：图表默认设置六项真消费（series 0=主系列色）
        val focus7 = DataAgg.daily(focusAll, 7)
        PaneSectionBlock("近 7 天专注") {
            app.ui.common.BarChart7(
                store = wiring.store,
                values = focus7.map { it.second },
                labels = focus7.map { "${it.first.monthValue}/${it.first.dayOfMonth}" },
                series = 0,
                baseHeight = 80,
            )
        }
        Spacer(Modifier.height(16.dp))

        if (screenRaw.length() > 0) {
            val screen7 = DataAgg.screenDaily(screenRaw, 7)
            PaneSectionBlock("近 7 天屏幕时间") {
                app.ui.common.BarChart7(
                    store = wiring.store,
                    values = screen7.map { it.second },
                    labels = screen7.map { "${it.first.monthValue}/${it.first.dayOfMonth}" },
                    series = 1,
                    baseHeight = 80,
                )
            }
            Spacer(Modifier.height(16.dp))
        }

        PaneSectionBlock("数据规模") {
            counts.forEach { (k, v) ->
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Text(k, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Text("$v", style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "睡眠 / 打卡监督 / 倒数日 / XP 成就需桌面数据链补齐后展示（当前桌面端无这些集合）。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
    }
}

/** 热力图单元格强度（0 / <15 / <30 / <60 / ≥60 分钟 → 4 档 primary alpha）。 */
private fun heatAlpha(min: Int): Float = when {
    min <= 0 -> 0.06f
    min < 15 -> 0.30f
    min < 30 -> 0.55f
    min < 60 -> 0.78f
    else -> 1.0f
}

@Composable
private fun FocusHeatmap(byDay: Map<LocalDate, Int>) {
    val today = LocalDate.now()
    // 以今天所在周的周日为末列（ISO 周一=1…周日=7 → 7-value 天到本周日），往前 20 周
    val endOfWeekSunday = today.plusDays((7 - today.dayOfWeek.value).toLong())
    val primary = MaterialTheme.colorScheme.primary
    val surface = MaterialTheme.colorScheme.surfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        // 列头（一/三/五/日）
        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            listOf("一", "", "三", "", "五", "", "日").forEach { lbl ->
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Text(lbl, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        // 逐周行（旧→新）
        for (w in 19 downTo 0) {
            val weekSunday = endOfWeekSunday.minusWeeks(w.toLong())
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                for (d in 0 until 7) {
                    val day = weekSunday.minusDays((6 - d).toLong())
                    val future = day.isAfter(today)
                    val min = byDay[day] ?: 0
                    Box(
                        Modifier
                            .weight(1f)
                            .height(14.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(
                                when {
                                    future -> surface.copy(alpha = 0.15f)
                                    min <= 0 -> surface.copy(alpha = 0.4f)
                                    else -> primary.copy(alpha = heatAlpha(min))
                                }
                            )
                    )
                }
            }
        }
    }
}

// ==================== 周小结 ====================

@Composable
fun WeeklyPane(wiring: ShellWiring, modifier: Modifier = Modifier) {
    var tick by remember { mutableStateOf(0) }
    var stats by remember { mutableStateOf<WeeklyStats?>(null) }
    var current by remember { mutableStateOf<JSONObject?>(null) }
    var history by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var generating by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(tick, generating) {
        withContext(Dispatchers.IO) {
            val st = wiring.store
            val focus = FocusLedger(DesktopPaths.dataDir()).all()
            val todos = st.live("todos"); val sched = st.live("schedules"); val notes = st.live("notes")
            val s = WeeklyAgg.compute(todos, sched, notes, focus, LocalDate.now())
            stats = s
            val all = st.live("weekly_records")
            current = all.firstOrNull { it.optLong("weekStart") == dayKey(s.weekStart) }
            history = all.filter { it.optLong("weekStart") != dayKey(s.weekStart) }
                .sortedByDescending { it.optLong("weekStart") }
        }
    }

    // 组合期 scope（生成按钮里挂协程）
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("周小结", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f))
            Button(onClick = { tick++ }) { Text("刷新") }
        }
        Spacer(Modifier.height(12.dp))

        stats?.let { s ->
            PaneSectionBlock("本周统计") {
                Text(s.headline(), style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = {
                    if (generating) return@OutlinedButton
                    generating = true; msg = null
                    scope.launch {
                        val text = runCatching {
                            withContext(Dispatchers.IO) {
                                wiring.provider.summarize(
                                    "你是学习/生活教练。用一两句中文，基于给出的本周数据写一段鼓励且具体的小结，不要编造未给出的事实。",
                                    s.prompt(),
                                )
                            }
                        }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                        val finalText = text ?: s.template()
                        val source = if (text != null) "llm" else "template"
                        withContext(Dispatchers.IO) {
                            wiring.store.upsert(
                                "weekly_records",
                                JSONObject().put("weekStart", dayKey(s.weekStart))
                                    .put("text", finalText).put("source", source),
                            )
                        }
                        generating = false
                        msg = if (source == "llm") "已用 AI 生成本周小结" else "已生成本周小结（模板）"
                        tick++
                    }
                },
                enabled = !generating,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (generating) "生成中…" else "生成本周小结") }
            msg?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
            Spacer(Modifier.height(12.dp))

            current?.let { rec ->
                PaneSectionBlock("本周小结 · ${if (rec.optString("source") == "llm") "AI 生成" else "模板"}") {
                    Text(rec.optString("text"), style = MaterialTheme.typography.bodyLarge)
                }
                Spacer(Modifier.height(12.dp))
            }

            if (history.isNotEmpty()) {
                PaneSectionBlock("历史") {
                    history.forEach { rec ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                            Text(
                                LocalDate.ofEpochDay(rec.optLong("weekStart")).let { "${it.monthValue}月${it.dayOfMonth}日 那周" },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(rec.optString("text"), style = MaterialTheme.typography.bodySmall,
                                maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

private fun dayKey(d: LocalDate): Long =
    d.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
