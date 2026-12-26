package app.ui.hub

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ai.ShellWiring
import app.ui.ChatSessionsLedger
import app.ui.common.BoardLayout
import app.ui.common.PaneEmptyBlock
import app.ui.common.PaneSectionBlock
import app.ui.common.PaneStatRow
import app.ui.common.pressScale
import io.github.m0use001.planability.desktop.core.DesktopPaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

// ===========================================================================
// 工作台树板的三个真页（phone-c 2026-12-19）：搜索 / 使用统计 / AI 能力体检
// 全部直连既有真数据（ai 会话账本 / 11 集合 / tools_audit.jsonl / 执行器与模型槽），
// 不新增存储、不编数字、失败如实写。
// ===========================================================================

/** 一条搜索结果。 */
private data class SearchHit(val group: String, val title: String, val sub: String, val onClick: () -> Unit)

/**
 * 全局搜索（会话标题+历史正文 / 笔记标题+正文 / 待办 / 日程 / 记忆）。
 * 会话命中 → 直接打开该会话；笔记命中 → 切到笔记页；其余命中只展示（详情在各页里）。
 */
@Composable
fun SearchPane(
    wiring: ShellWiring,
    ledger: ChatSessionsLedger,
    onOpenSession: (String) -> Unit,
    onOpenNotes: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var q by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf(listOf<SearchHit>()) }
    var searched by remember { mutableStateOf("") }
    LaunchedEffect(q) {
        val query = q.trim()
        if (query.isEmpty()) { hits = emptyList(); searched = ""; return@LaunchedEffect }
        val found = withContext(Dispatchers.IO) { searchAll(wiring, ledger, query, onOpenSession, onOpenNotes) }
        hits = found
        searched = query
    }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        OutlinedTextField(
            value = q, onValueChange = { q = it },
            placeholder = { Text("搜会话、笔记、待办、日程、记忆…") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(12.dp))
        if (q.isBlank()) {
            Text(
                "输入关键词即搜。会话会查标题与逐条历史正文，笔记查标题与正文（body）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (hits.isEmpty() && searched == q.trim()) {
            PaneEmptyBlock("没有命中「${q.trim()}」的会话/笔记/待办/日程/记忆")
        } else {
            Text(
                "「$searched」命中 ${hits.size} 条",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            hits.groupBy { it.group }.forEach { (group, list) ->
                Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Text(group, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 4.dp))
                    list.forEach { h ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                                .pressScale()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { h.onClick() }
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(h.title.ifBlank { "（无标题）" }, style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (h.sub.isNotBlank()) {
                                    Text(h.sub, style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            Text("›", style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

private fun searchAll(
    wiring: ShellWiring,
    ledger: ChatSessionsLedger,
    query: String,
    onOpenSession: (String) -> Unit,
    onOpenNotes: () -> Unit,
): List<SearchHit> {
    val q = query.lowercase()
    val out = mutableListOf<SearchHit>()
    fun hit(vararg t: String) = t.any { it.lowercase().contains(q) }
    runCatching {
        ledger.list().forEach { s ->
            val contentHit = runCatching {
                ledger.historyOf(s.id).any { h -> h.optString("content").lowercase().contains(q) }
            }.getOrDefault(false)
            if (hit(s.title) || contentHit) {
                out += SearchHit("会话", s.title.ifBlank { "（无标题）" },
                    if (contentHit && !hit(s.title)) "正文命中" else "",
                    onClick = { onOpenSession(s.id) })
            }
        }
    }
    runCatching {
        wiring.store.live("notes").forEach { n ->
            val body = n.optString("body").ifEmpty { n.optString("content") }
            if (hit(n.optString("title"), body)) {
                val snippet = snippetOf(body, q)
                out += SearchHit("笔记", n.optString("title").ifBlank { "无标题" }, snippet, onClick = onOpenNotes)
            }
        }
    }
    runCatching {
        wiring.store.live("todos").forEach { t ->
            if (hit(t.optString("title"))) out += SearchHit("待办", t.optString("title"),
                listOf(t.optString("date"), t.optString("time")).filter { it.isNotBlank() }.joinToString(" ")) {}
        }
    }
    runCatching {
        wiring.store.live("schedules").forEach { s ->
            if (hit(s.optString("title"), s.optString("note"))) out += SearchHit("日程", s.optString("title"),
                s.optString("startIso").take(16).replace('T', ' ')) {}
        }
    }
    runCatching {
        wiring.store.live("memories").forEach { m ->
            if (hit(m.optString("name"), m.optString("body"))) out += SearchHit("记忆/技能",
                m.optString("name"), snippetOf(m.optString("body"), q)) {}
        }
    }
    return out
}

private fun snippetOf(text: String, q: String): String {
    val i = text.lowercase().indexOf(q)
    if (i < 0) return text.take(40).replace('\n', ' ')
    val s = (i - 12).coerceAtLeast(0)
    return "…" + text.substring(s, (i + q.length + 24).coerceAtMost(text.length)).replace('\n', ' ') + "…"
}

// ===========================================================================

/**
 * 使用统计：`tools_audit.jsonl` 真账本（每次工具执行含被拒都写一行：tool/ok/ms/at）
 * 聚合调用量/成功率/平均耗时 + 近 7 天逐日调用数 + 数据规模。数据改了可点「刷新」。
 */
@Composable
fun UsageStatsPane(wiring: ShellWiring, modifier: Modifier = Modifier) {
    var tick by remember { mutableStateOf(0) }
    var snapshot by remember { mutableStateOf(UsageSnapshot.empty()) }
    LaunchedEffect(tick) {
        snapshot = withContext(Dispatchers.IO) { loadUsage(wiring) }
    }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("使用统计", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Button(onClick = { tick++ }) { Text("刷新") }
        }
        Spacer(Modifier.height(12.dp))
        PaneStatRow(
            listOf(
                "${snapshot.total}" to "工具调用",
                "${snapshot.okPct}%" to "成功率",
                "${snapshot.today}" to "今日调用",
                "${snapshot.last7}" to "近7天",
            )
        )
        Spacer(Modifier.height(16.dp))
        PaneSectionBlock("近 7 天调用") {
            // 共用柱状图（第二十二批）：数值/趋势线/网格/类目/配色/高度走图表默认设置
            app.ui.common.BarChart7(
                store = wiring.store,
                values = snapshot.days.map { it.second },
                labels = snapshot.days.map { it.first },
                series = 0,
                baseHeight = 72,
            )
        }
        Spacer(Modifier.height(16.dp))
        PaneSectionBlock("各工具明细（按调用数）") {
            if (snapshot.byTool.isEmpty()) {
                Text("还没有调用记录（tools_audit.jsonl 为空）", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Row(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
                    ToolCell("工具", 1f, true); ToolCell("次数", .5f, true); ToolCell("失败", .5f, true); ToolCell("均耗", .6f, true)
                }
                snapshot.byTool.forEach { t ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        ToolCell(t.name, 1f); ToolCell("${t.count}", .5f); ToolCell("${t.fail}", .5f); ToolCell("${t.avgMs}ms", .6f)
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        PaneSectionBlock("数据规模") {
            snapshot.counts.forEach { (k, v) ->
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Text(k, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Text("$v", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.ToolCell(text: String, weight: Float, header: Boolean = false) {
    Text(
        text, modifier = Modifier.weight(weight), maxLines = 1, overflow = TextOverflow.Ellipsis,
        style = if (header) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodySmall,
        color = if (header) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
    )
}

private data class ToolRow(val name: String, val count: Int, val fail: Int, val avgMs: Int)

private data class UsageSnapshot(
    val total: Int, val okPct: Int, val today: Int, val last7: Int,
    val days: List<Pair<String, Int>>, val byTool: List<ToolRow>, val counts: List<Pair<String, Int>>,
) {
    companion object { fun empty() = UsageSnapshot(0, 0, 0, 0, emptyList(), emptyList(), emptyList()) }
}

private fun loadUsage(wiring: ShellWiring): UsageSnapshot {
    val file = java.io.File(DesktopPaths.dataDir(), "tools_audit.jsonl")
    val rows = mutableListOf<JSONObject>()
    if (file.isFile) {
        runCatching {
            file.forEachLine { line ->
                val t = line.trim()
                if (t.isNotEmpty()) runCatching { rows += JSONObject(t) }
            }
        }
    }
    val now = System.currentTimeMillis()
    val startOfToday = java.time.LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
    val byTool = rows.groupBy { it.optString("tool") }.map { (name, list) ->
        ToolRow(
            name = name,
            count = list.size,
            fail = list.count { !it.optBoolean("ok", true) },
            avgMs = if (list.isEmpty()) 0 else (list.sumOf { it.optLong("ms") } / list.size).toInt(),
        )
    }.sortedByDescending { it.count }
    val days = (6 downTo 0).map { d ->
        val date = java.time.LocalDate.now().minusDays(d.toLong())
        val s = date.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val e = date.plusDays(1).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        ("${date.monthValue}/${date.dayOfMonth}") to rows.count { it.optLong("at") in s until e }
    }
    val total = rows.size
    val ok = rows.count { it.optBoolean("ok", true) }
    val counts = listOf(
        "工具调用流水" to total,
        "会话（chat_sessions）" to runCatching { wiring.store.live("chat_sessions").size }.getOrDefault(-1).let { if (it <= 0) runCatching { ChatSessionsLedger(DesktopPaths.dataDir()).list().size }.getOrDefault(0) else it },
        "待办" to runCatching { wiring.store.live("todos").size }.getOrDefault(0),
        "日程" to runCatching { wiring.store.live("schedules").size }.getOrDefault(0),
        "笔记" to runCatching { wiring.store.live("notes").size }.getOrDefault(0),
        "笔记本文" to runCatching { wiring.store.live("notebooks").size }.getOrDefault(0),
        "记忆/技能" to runCatching { wiring.store.live("memories").size }.getOrDefault(0),
        "项目" to runCatching { wiring.store.live("projects").size }.getOrDefault(0),
    )
    return UsageSnapshot(
        total = total, okPct = if (total == 0) 0 else ok * 100 / total,
        today = rows.count { it.optLong("at") >= startOfToday },
        last7 = rows.count { it.optLong("at") >= now - 7L * 24 * 3600 * 1000 },
        days = days, byTool = byTool, counts = counts,
    )
}

// ===========================================================================

private data class Check(val name: String, val ok: Boolean?, val detail: String)

/**
 * AI 能力体检（桌面版）：逐项跑**真检查**，每项给证据（条数/比例/耗时/报错原文）：
 * 数据目录可写、数据集合可读、工具注册面 vs 契约数、审批档、模型槽配置、模型连通性（真发一次请求）。
 * 任何一项失败如实标红并写明原因——不写「一切正常」这种口号。
 */
@Composable
fun HealthCheckPane(wiring: ShellWiring, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    var checks by remember { mutableStateOf<List<Check>>(emptyList()) }
    var pingBusy by remember { mutableStateOf(false) }
    var pingResult by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        checks = withContext(Dispatchers.IO) { staticChecks(wiring) }
    }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("AI 能力体检", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Button(onClick = { scope.launch { checks = withContext(Dispatchers.IO) { staticChecks(wiring) } } }) { Text("重新检查") }
        }
        Spacer(Modifier.height(12.dp))
        PaneSectionBlock("静态检查") {
            checks.forEach { c ->
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.Top) {
                    Text(
                        when (c.ok) { true -> "✓"; false -> "✗"; null -> "–" },
                        color = when (c.ok) {
                            true -> MaterialTheme.colorScheme.primary
                            false -> MaterialTheme.colorScheme.error
                            null -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.width(18.dp),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(c.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                        Text(c.detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        PaneSectionBlock("模型连通性（真发一次请求）") {
            Text(
                "点下面按钮会向当前模型槽发一句最小请求（「回复 OK」），返回耗时或报错原文。会消耗一次真实调用。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Button(enabled = !pingBusy, onClick = {
                pingBusy = true
                pingResult = null
                scope.launch {
                    val t0 = System.currentTimeMillis()
                    val r = runCatching {
                        kotlinx.coroutines.withTimeout(30_000) { wiring.provider.summarize("你是连通性测试", "回复 OK") }
                    }
                    val ms = System.currentTimeMillis() - t0
                    pingResult = r.fold(
                        onSuccess = { "✓ 通：${ms}ms，回「${it.trim().take(30)}」" },
                        onFailure = { "✗ 失败（${ms}ms）：${it.message ?: it.javaClass.simpleName}" },
                    )
                    pingBusy = false
                }
            }) { Text(if (pingBusy) "请求中…" else "测试模型连通") }
            pingResult?.let { Spacer(Modifier.height(8.dp)); Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
        Spacer(Modifier.height(16.dp))
        Text(
            "说明：这是桌面版自己的体检（数据/工具/模型/存储），不包含手机端专属项（无障碍、悬浮窗、通知、屏幕时间授权等）。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun staticChecks(wiring: ShellWiring): List<Check> {
    val out = mutableListOf<Check>()
    // 1) 数据目录可写
    runCatching {
        val dir = DesktopPaths.dataDir()
        val probe = java.io.File(dir, ".health_probe")
        probe.writeText("ok", Charsets.UTF_8)
        val readable = probe.readText(Charsets.UTF_8) == "ok"
        probe.delete()
        out += if (readable) Check("数据目录可读写", true, dir.absolutePath) else Check("数据目录可读写", false, "写入后读不回来：${dir.absolutePath}")
    }.onFailure { out += Check("数据目录可读写", false, "失败：${it.message}") }
    // 2) 集合可读
    val collections = listOf("todos", "schedules", "notes", "notebooks", "memories", "projects", "assistants", "memory_scenes", "persona")
    val counts = collections.map { c -> c to runCatching { wiring.store.live(c).size }.getOrElse { -1 } }
    val bad = counts.filter { it.second < 0 }.map { it.first }
    out += if (bad.isEmpty()) Check("数据集合可读（${collections.size} 个）", true, counts.joinToString(" · ") { "${it.first}=${it.second}" })
    else Check("数据集合可读", false, "读失败：${bad.joinToString()}")
    // 3) 工具面
    val registered = wiring.executor.registeredNames()
    val contract = runCatching { io.github.m0use001.planability.desktop.core.tools.ToolCatalog.all().size }.getOrDefault(0)
    out += if (contract > 0 && registered.size >= contract) Check("工具注册面", true, "已注册 ${registered.size} / 契约 ${contract}")
    else Check("工具注册面", contract > 0 && registered.size * 10 >= contract * 9, "已注册 ${registered.size} / 契约 ${contract}")
    // 4) 审批档
    val tier = wiring.executor.approvalPolicy.tier
    out += Check("审批档", true, "当前档位：$tier（只读/询问/自动/全量在「我的 → 更多设置」调整）")
    // 5) 模型槽
    runCatching {
        val slot = wiring.provider.mainSlot()
        val url = slot.url.replace(Regex("(sk-)[A-Za-z0-9_-]+"), "$1***")
        out += Check("模型槽", true, "${if (wiring.localMode) "本地通道" else "远端"} · model=${slot.model} · url=$url")
    }.onFailure { out += Check("模型槽", false, "读取失败：${it.message}") }
    // 6) 会话账本
    runCatching {
        val n = ChatSessionsLedger(DesktopPaths.dataDir()).list().size
        out += Check("会话账本", true, "chat_sessions：$n 个会话")
    }.onFailure { out += Check("会话账本", false, "读取失败：${it.message}") }
    return out
}
