package app.ui.automation

import app.ui.common.motionEnter

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ai.ShellWiring
import app.ui.common.BoardHeader
import app.ui.common.BoardRowDivider
import app.ui.common.BoardSectionTitle
import app.ui.common.SplitBoards
import app.ui.common.canSplit
import app.ui.common.pressScale
import app.ui.common.winSizeOf
import io.github.m0use001.planability.desktop.core.tools.AutomationTools
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 自动化页（C4，桌面第 7 页）：左板任务账本（automations.json 唯一真源，与 AI 工具面同一份），
 * 右板选中=详情+就地编辑+最近运行记录，未选中=概览（不许空）。
 *
 * 写路径纪律：开关/编辑走 AutomationStore（数据面本尊）；**「立刻运行」「删除」走 wiring.runTool
 * 经 ToolExecutor**（automation_run/automation_delete）——与模型调用同一条执行面，审批策略不旁路。
 */

/** 触发摘要（纯函数，门：AutomationsPaneGuardTest）。 */
fun automationTriggerLabel(a: JSONObject): String {
    if (a.optBoolean("manual", false)) return "手动（点运行）"
    val iv = a.optInt("intervalMinutes", 0)
    if (iv > 0) return "每 $iv 分钟"
    val h = a.optInt("dailyHour", -1)
    if (h in 0..23) return "每天 %02d:%02d".format(h, a.optInt("dailyMinute", 0))
    return "无触发器"
}

/** 上次运行的相对时间（纯函数；0=从未）。 */
fun automationLastRunLabel(lastRunMs: Long, nowMs: Long): String = when {
    lastRunMs <= 0 -> "从未运行"
    nowMs - lastRunMs < 60_000 -> "刚刚运行过"
    nowMs - lastRunMs < 3_600_000 -> "${(nowMs - lastRunMs) / 60_000} 分钟前运行"
    nowMs - lastRunMs < 86_400_000 -> "${(nowMs - lastRunMs) / 3_600_000} 小时前运行"
    else -> "${(nowMs - lastRunMs) / 86_400_000} 天前运行"
}

/** 运行记录行（新在后 → 展示最新在前）。 */
fun automationLogLines(rows: List<JSONObject>, maxRows: Int = 5): List<String> =
    rows.takeLast(maxRows).reversed().map { r ->
        val t = java.time.Instant.ofEpochMilli(r.optLong("at"))
            .atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm"))
        if (r.optBoolean("ok")) {
            val s = r.optString("summary").lineSequence().firstOrNull()?.take(60).orEmpty()
            "$t ✓ ${s.ifEmpty { "成功" }}"
        } else "$t ✗ ${r.optString("error").ifBlank { "失败" }.take(60)}"
    }

@Composable
fun AutomationsPane(wiring: ShellWiring, modifier: Modifier = Modifier) {
    val dataDir = wiring.dataDir
    val aStore = remember(dataDir) { dataDir?.let { AutomationTools.AutomationStore(it) } }
    var tick by remember { mutableStateOf(0) }
    var items by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var selectedId by remember { mutableStateOf<Long?>(null) }
    var busy by remember { mutableStateOf("") }
    var confirmDelete by remember { mutableStateOf<JSONObject?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(tick, dataDir) {
        items = withContext(Dispatchers.IO) { aStore?.list() ?: emptyList() }
    }

    if (aStore == null) {
        Text("自动化账本未接线（dataDir 缺失）", Modifier.padding(24.dp))
        return
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val wide = winSizeOf(maxWidth).canSplit()
        SplitBoards(
            twoPane = wide,
            detailWidth = app.ui.common.MasterDetail.detailWidthFor(maxWidth, content = false),
            primary = {
                // ---------- 左板：任务列表 ----------
                Column(Modifier.fillMaxSize()) {
                    BoardHeader(
                        title = "自动化",
                        subtitle = "${items.count { it.optBoolean("enabled", true) }} 启用 / 共 ${items.size}",
                    )
                    BoardRowDivider()
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (items.isEmpty()) {
                        // 空态占位不蒸发（入口退化展示纪律）
                        Text(
                            "还没有自动化任务。让 AI 建（automation_create），或等「手动快捷指令」按钮入口。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                    items.forEach { a ->
                        val id = a.optLong("id")
                        Row(
                            Modifier.fillMaxWidth()
                                .pressScale()
                                .clickable { selectedId = id }
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(a.optString("name"), fontWeight = FontWeight.SemiBold, maxLines = 1)
                                Text(
                                    automationTriggerLabel(a) + " · " +
                                        automationLastRunLabel(a.optLong("lastRun"), System.currentTimeMillis()),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = a.optBoolean("enabled", true),
                                onCheckedChange = { on ->
                                    scope.launch(Dispatchers.IO) {
                                        aStore.update(id, JSONObject().put("enabled", on))
                                        withContext(Dispatchers.Main) { tick++ }
                                    }
                                },
                            )
                        }
                        BoardRowDivider()
                    }
                }
                }
            },
            secondary = {
                // ---------- 右板：详情/概览（切换走子页推入动画，第十四批）----------
                AnimatedContent(
                    targetState = selectedId,
                    transitionSpec = { app.ui.common.subPageTransitionSpec(targetState != null) },
                    label = "autos-detail-push",
                    modifier = Modifier.fillMaxSize(),
                ) { sid ->
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val sel = sid?.let { id -> items.firstOrNull { it.optLong("id") == id } }
                        if (sel == null) {
                            BoardSectionTitle("概览")
                            val due = items.count {
                                io.github.m0use001.planability.desktop.core.tools.AutomationEngine.isDue(it, System.currentTimeMillis())
                            }
                            Text("启用 ${items.count { it.optBoolean("enabled", true) }} 条；此刻到期的 $due 条（30 秒轮询会自动跑）")
                            Text("手动快捷指令 ${items.count { it.optBoolean("manual", false) }} 条（只认「立刻运行」/AI 触发）")
                            Spacer(Modifier.height(8.dp))
                            BoardSectionTitle("最近活动")
                            val logs = remember(sel, tick) {
                                items.flatMap { a -> aStore.taskHistory(a.optLong("id"), 1).map { a.optString("name") to it } }
                                    .sortedByDescending { it.second.optLong("at") }.take(8)
                            }
                            if (logs.isEmpty()) Text("（还没有运行记录）", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            logs.forEach { (name, r) ->
                                Text(
                                    "${automationLogLines(listOf(r), 1).firstOrNull()} · $name",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        } else {
                            var editing by remember(sel.optLong("id")) { mutableStateOf(false) }
                            var draftPrompt by remember(sel.optLong("id")) { mutableStateOf(sel.optString("prompt")) }
                            BoardHeader(title = sel.optString("name"), subtitle = automationTriggerLabel(sel))
                            BoardRowDivider()
                            if (editing) {
                                OutlinedTextField(
                                    value = draftPrompt, onValueChange = { draftPrompt = it },
                                    label = { Text("指令（prompt）") },
                                    modifier = Modifier.fillMaxWidth().height(160.dp),
                                )
                                Row {
                                    TextButton(onClick = {
                                        scope.launch(Dispatchers.IO) {
                                            aStore.update(sel.optLong("id"), JSONObject().put("prompt", draftPrompt))
                                            withContext(Dispatchers.Main) { editing = false; busy = "已保存"; tick++ }
                                        }
                                    }) { Text("保存") }
                                    TextButton(onClick = { editing = false; draftPrompt = sel.optString("prompt") }) { Text("取消") }
                                }
                            } else {
                                Text(
                                    sel.optString("prompt").ifBlank { "（无 prompt——手动型任务由运行参数给指令）" },
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    automationLastRunLabel(sel.optLong("lastRun"), System.currentTimeMillis()),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.height(4.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    TextButton(onClick = { editing = true }) { Text("编辑") }
                                    TextButton(
                                        enabled = busy.isEmpty(),
                                        onClick = {
                                            busy = "运行中…"
                                            scope.launch {
                                                val r = wiring.runTool?.invoke(
                                                    "automation_run", JSONObject().put("name", sel.optString("name")),
                                                )
                                                busy = if (r?.ok == true) "运行完成" else "运行失败：${r?.content?.take(80) ?: "?"}"
                                                tick++
                                            }
                                        }
                                    ) { Text("立刻运行") }
                                    TextButton(onClick = { confirmDelete = sel }) { Text("删除", color = MaterialTheme.colorScheme.error) }
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            BoardSectionTitle("最近运行")
                            val hist = remember(sel.optLong("id"), tick) {
                                automationLogLines(aStore.taskHistory(sel.optLong("id"), 5))
                            }
                            if (hist.isEmpty()) Text("（还没跑过）", style = MaterialTheme.typography.bodySmall)
                            hist.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                        }
                        if (busy.isNotEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(busy, Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
            },
        )
    }

    confirmDelete?.let { victim ->
        AlertDialog(modifier = Modifier.motionEnter(),
            onDismissRequest = { confirmDelete = null },
            title = { Text("删除「${victim.optString("name")}」？") },
            text = { Text("任务连同运行记录入口一起删除，不可撤销（回收站不含自动化）。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    scope.launch {
                        val r = wiring.runTool?.invoke("automation_delete", JSONObject().put("id", victim.optLong("id")))
                        busy = if (r?.ok == true) "已删除" else "删除失败：${r?.content?.take(60)}"
                        if (selectedId == victim.optLong("id")) selectedId = null
                        tick++
                    }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("取消") } },
        )
    }
}
