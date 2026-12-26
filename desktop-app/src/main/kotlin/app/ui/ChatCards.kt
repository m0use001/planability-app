package app.ui

import app.ui.common.motionEnter

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import org.json.JSONObject

/**
 * P2.5 四卡渲染 —— 从手机端 `ui/info/ChatComponents.kt`（PlanCard/QaCard/ScheduleCard/
 * ChecklistCard + 卡片动作文本）直译。
 *
 * 卡片由 [ChatComp.parse] 从 assistant 正文里识别（```plan/qa/schedule/checklist 围栏）；
 * 本文件只管**显示什么 + 交互回传什么文本**，用户点「发送回答/创建请求/转待办」时
 * 通过 [onSend] 把它当作用户消息送进真链（模型再调工具落库）——与手机端同语义。
 *
 * 桌面差异：无触感/剪贴板 Toast；markdown 行内样式暂退化为普通 Text（P3 排版层另立）；
 * 冲突检测取 JsonStore 的 schedules 做本地重叠（手机端走 Graph.plan.scheduleOccurrences）。
 */

// ---------- 纯逻辑（无 Compose，单测直接覆盖） ----------

/** 步骤名序号裁决：列表序号剥掉卡片自己编号；小数/章节号（3.8）原样保留且不套自动序号。 */
data class CardStepLabel(val showIndex: Boolean, val text: String)

private val STEP_NUM_PREFIX = Regex("""^\s*(\d+)(\s*([.、．)）]))?(\s*)""")

fun cardStepLabel(rawName: String): CardStepLabel {
    val name = rawName.trim()
    if (name.isEmpty()) return CardStepLabel(showIndex = false, text = name)
    val m = STEP_NUM_PREFIX.find(name) ?: return CardStepLabel(true, name)
    val digits = m.groupValues[1]
    val delim = m.groupValues[3]
    val rest = name.substring(m.range.last + 1)
    if (delim.isEmpty()) {
        return if (digits.length <= 2 && rest.isNotBlank()) CardStepLabel(true, rest)
        else CardStepLabel(true, name)
    }
    if (rest.isNotEmpty() && rest[0].isDigit()) return CardStepLabel(false, name) // 3.8 章节号
    return CardStepLabel(true, rest.ifBlank { name })
}

fun qaQuestions(json: JSONObject): List<String> {
    val qs = json.optJSONArray("questions") ?: return emptyList()
    return (0 until qs.length()).map { qs.optJSONObject(it)?.optString("q") ?: "" }
}

/** 模型常把 options 写成逗号分隔字符串 → 数组/字符串双收。 */
fun qaOptions(json: JSONObject): List<List<String>> {
    val qs = json.optJSONArray("questions") ?: return emptyList()
    return (0 until qs.length()).map { i ->
        val o = qs.optJSONObject(i)
        o?.optJSONArray("options")?.let { arr -> (0 until arr.length()).map { arr.optString(it) } }
            ?: o?.optString("options")?.split(",", "，")
                ?.map { it.trim().trim('"', '\'') }?.filter { it.isNotBlank() }
            ?: emptyList()
    }
}

/** 从留痕串 "0=1;1=2" 还原选择；不足题数 = 未作答。 */
private fun qaPicksFromMarker(marker: String?, size: Int): List<Int>? {
    if (marker.isNullOrBlank()) return null
    val map = marker.split(";").mapNotNull {
        val kv = it.split("=")
        if (kv.size == 2) kv[0].trim().toIntOrNull() to kv[1].trim().toIntOrNull() else null
    }.toMap()
    if (map.size < size) return null
    return (0 until size).map { map[it] ?: -1 }
}

/** 选择 → 回传文本（自定义输入优先，空时退回选项原文，不把占位词当答案）。 */
fun qaAnswerText(json: JSONObject, picks: List<Int>, custom: Map<Int, String> = emptyMap()): String {
    val qs = qaQuestions(json)
    val opts = qaOptions(json)
    return qs.mapIndexed { qi, q ->
        val p = picks.getOrElse(qi) { ChatComp.CUSTOM_INDEX }
        val raw = opts.getOrNull(qi)?.getOrNull(p) ?: ""
        val a = if (p == ChatComp.CUSTOM_INDEX) custom[qi]?.trim()?.takeIf { it.isNotEmpty() } ?: raw else raw
        "${qi + 1}. $q → $a"
    }.joinToString("\n")
}

fun scheduleItems(json: JSONObject): List<Triple<String, String, String>> {
    val arr = json.optJSONArray("items") ?: return emptyList()
    return (0 until arr.length()).map { i ->
        val o = arr.optJSONObject(i) ?: JSONObject()
        Triple(o.optString("title"),
            o.optString("start") + (o.optString("end").takeIf { it.isNotBlank() }?.let { "-$it" } ?: ""),
            o.optString("location"))
    }
}

private fun scheduleFromMarker(marker: String?): List<Triple<String, String, String>>? {
    if (marker.isNullOrBlank()) return null
    return marker.split(";;").mapNotNull { seg ->
        val p = seg.split("|")
        if (p.isNotEmpty() && p[0].isNotBlank()) Triple(p[0], p.getOrElse(1) { "" }, p.getOrElse(2) { "" }) else null
    }.takeIf { it.isNotEmpty() }
}

fun scheduleRequestText(items: List<Triple<String, String, String>>): String =
    "请用 schedule_create 帮我创建以下日程（逐条创建，时间照原样解析）：\n" +
        items.mapIndexed { i, (t, time, loc) ->
            "${i + 1}. $t（$time）" + if (loc.isNotBlank()) " @ $loc" else ""
        }.joinToString("\n")

fun checklistItems(json: JSONObject): List<String> {
    val arr = json.optJSONArray("items") ?: return emptyList()
    return (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
}

private fun checkDoneFromMarker(marker: String?, size: Int): Set<Int>? {
    if (marker.isNullOrBlank()) return null
    return marker.split(",").mapNotNull { it.trim().toIntOrNull() }.filter { it in 0 until size }.toSet()
}

fun checklistRequestText(json: JSONObject, checked: List<Int>): String =
    "请把以下条目逐条创建为待办：\n" +
        checked.mapIndexed { j, idx -> "${j + 1}. ${checklistItems(json)[idx]}" }.joinToString("\n")

// ---------- 卡壳（统一材质：标题栏+状态+内容区） ----------

@Composable
private fun CardShell(
    label: String,
    status: String?,
    statusTint: Color? = null,
    icon: String,
    content: @Composable () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 4.dp)
            .clip(RoundedCornerShape(14.dp))
            .backgroundCard()
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(icon, style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.width(6.dp))
            Text(label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f))
            if (status != null) Text(status, style = MaterialTheme.typography.labelSmall,
                color = statusTint ?: MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(8.dp))
        content()
    }
}

@Composable
private fun Modifier.backgroundCard(): Modifier =
    this.background(MaterialTheme.colorScheme.surfaceContainerLow)

// ---------- 计划卡 ----------

@Composable
fun PlanCard(json: JSONObject) {
    var expanded by remember { mutableStateOf(false) }
    val title = json.optString("title")
    val goal = json.optString("goal")
    val steps = json.optJSONArray("steps")?.let { arr ->
        (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { cardStepLabel(it.optString("name")) to it.optString("detail") }
        }
    } ?: emptyList()
    val note = json.optString("note")

    CardShell(
        label = "计划" + if (title.isNotBlank()) " · $title" else "",
        status = "${steps.size} 步", icon = "📋",
    ) {
        if (goal.isNotBlank()) {
            Text("目标", style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(goal, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))
        }
        steps.take(if (expanded) steps.size else 3).forEachIndexed { i, (label, d) ->
            Row(Modifier.padding(vertical = 2.dp)) {
                if (label.showIndex) Text("${i + 1}. ", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                Column {
                    Text(label.text, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                    if (d.isNotBlank() && expanded) Text(d, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (steps.size > 3 || note.isNotBlank()) {
            TextButton(onClick = { expanded = !expanded },
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp, vertical = 0.dp)
            ) { Text(if (expanded) "收起计划" else "查看完整计划 →", style = MaterialTheme.typography.labelMedium) }
        }
        if (expanded && note.isNotBlank()) Text("备注：$note", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ---------- 问答卡 ----------

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun QaCard(
    json: JSONObject,
    msgContent: String,
    onSend: (String) -> Unit,
    onTrace: (String) -> Unit,
    stale: Boolean = false,
) {
    val questions = qaQuestions(json)
    val options = qaOptions(json)
    if (questions.isEmpty()) return
    val meta = remember(msgContent) { ChatComp.metaOf(msgContent) }
    val picksFromMarker = remember(msgContent) { qaPicksFromMarker(meta["qa-result"], questions.size) }
    val customMap = remember(msgContent) {
        meta["qa-custom"]?.split(";")?.mapNotNull {
            val kv = it.split("=", limit = 2)
            if (kv.size == 2) kv[0].trim().toIntOrNull() to kv[1] else null
        }?.toMap().orEmpty()
    }
    val already = picksFromMarker != null
    val dead = stale && !already
    val sel = remember(msgContent) { mutableStateListOf(*IntArray(questions.size) { -1 }.toList().toTypedArray()) }
    val custom = remember(msgContent) { mutableStateMapOf<Int, String>() }

    CardShell(
        label = "问答", status = if (already) "已回复" else if (dead) "已失效" else "待回答", icon = "❓",
    ) {
        if (already) {
            questions.forEachIndexed { qi, q ->
                Text(q, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                val pick = picksFromMarker!![qi]
                val answer = if (pick == ChatComp.CUSTOM_INDEX) customMap[qi] ?: ""
                else options.getOrNull(qi)?.getOrNull(pick) ?: ""
                Text("→ $answer", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 10.dp))
            }
            Text("回答已发送", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            questions.forEachIndexed { qi, q ->
                Text(q, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(4.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    options.getOrNull(qi)?.forEachIndexed { oi, opt ->
                        AssistChip(
                            onClick = { if (!dead) sel[qi] = if (sel[qi] == oi) -1 else oi },
                            label = { Text(opt, style = MaterialTheme.typography.labelSmall) },
                            colors = AssistChipDefaults.assistChipColors(
                                containerColor = if (sel[qi] == oi) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceContainer,
                            ),
                        )
                    }
                    AssistChip(
                        enabled = !dead,
                        onClick = { sel[qi] = ChatComp.CUSTOM_INDEX },
                        label = { Text(ChatComp.CUSTOM_LABEL, style = MaterialTheme.typography.labelSmall) },
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = if (sel[qi] == ChatComp.CUSTOM_INDEX) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceContainer,
                        ),
                    )
                }
                if (sel[qi] == ChatComp.CUSTOM_INDEX && !dead) {
                    OutlinedTextField(
                        value = custom[qi] ?: "",
                        onValueChange = { custom[qi] = it },
                        placeholder = { Text("写下你的想法", style = MaterialTheme.typography.labelSmall) },
                        singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    )
                }
                Spacer(Modifier.height(6.dp))
            }
            // 自定义题必须写了字（CUSTOM_INDEX=-2 不能被 p>=0 误判为没选——真机踩过）
            val allPicked = questions.indices.all { qi ->
                val p = sel[qi]
                (p >= 0 || p == ChatComp.CUSTOM_INDEX) &&
                    (p != ChatComp.CUSTOM_INDEX || custom[qi]?.isNotBlank() == true)
            }
            Button(
                onClick = {
                    onTrace("[qa-result] " + questions.indices.joinToString(";") { "${it}=${sel[it]}" })
                    if (custom.isNotEmpty()) {
                        onTrace("[qa-custom] " + custom.entries.joinToString(";") { "${it.key}=${it.value}" })
                    }
                    onSend(qaAnswerText(json, questions.indices.map { sel[it] }, custom))
                },
                enabled = allPicked && !dead,
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 4.dp),
            ) { Text("发送回答", style = MaterialTheme.typography.labelMedium) }
        }
    }
}

// ---------- 日程建议卡 ----------

@Composable
fun ScheduleCard(
    json: JSONObject,
    msgContent: String,
    onSend: (String) -> Unit,
    onTrace: (String) -> Unit,
    stale: Boolean = false,
) {
    val sentMarker = remember(msgContent) { scheduleFromMarker(ChatComp.metaOf(msgContent)["sched-sent"]) }
    val initial = sentMarker ?: scheduleItems(json)
    if (initial.isEmpty()) return
    val already = sentMarker != null
    val dead = stale && !already
    val items = remember(msgContent) { mutableStateListOf(*initial.toTypedArray()) }
    var editIdx by remember { mutableStateOf(-1) }
    var editText by remember { mutableStateOf("") }

    CardShell(
        label = "日程建议", status = if (already) "已发送" else if (dead) "已失效" else "${items.size} 条",
        icon = "📅",
    ) {
        items.forEachIndexed { idx, (t, time, loc) ->
            Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(6.dp).clip(RoundedCornerShape(50))
                    .background(MaterialTheme.colorScheme.primary))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(t, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                    Text(time + if (loc.isNotBlank()) " · $loc" else "", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!already && !dead) TextButton(onClick = { editIdx = idx; editText = time },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                ) { Text("修改", style = MaterialTheme.typography.labelSmall) }
            }
        }
        Spacer(Modifier.height(4.dp))
        if (!already && !dead) {
            Button(
                onClick = {
                    onTrace("[sched-sent] " + items.joinToString(";;") { "${it.first}|${it.second}|${it.third}" })
                    onSend(scheduleRequestText(items.toList()))
                },
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 4.dp),
            ) { Text("发送创建请求", style = MaterialTheme.typography.labelMedium) }
        } else if (already) {
            Text("创建请求已发送（以上为最终时间）", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    if (editIdx >= 0 && editIdx < items.size) {
        AlertDialog(modifier = Modifier.motionEnter(),
            onDismissRequest = { editIdx = -1 },
            title = { Text("修改时间", style = MaterialTheme.typography.titleSmall) },
            text = {
                Column {
                    Text(items[editIdx].first, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(value = editText, onValueChange = { editText = it }, singleLine = true,
                        placeholder = { Text("如：明天 21:00-22:00") })
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val v = editText.trim()
                    if (v.isNotEmpty()) items[editIdx] = items[editIdx].copy(second = v)
                    editIdx = -1
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { editIdx = -1 }) { Text("取消") } },
        )
    }
}

// ---------- 清单卡 ----------

@Composable
fun ChecklistCard(
    json: JSONObject,
    msgContent: String,
    onSend: (String) -> Unit,
    onTrace: (String) -> Unit,
    stale: Boolean = false,
) {
    val items = checklistItems(json)
    if (items.isEmpty()) return
    val done = remember(msgContent) { checkDoneFromMarker(ChatComp.metaOf(msgContent)["check-done"], items.size) }
    val already = done != null
    val dead = stale && !already
    val checked = remember(msgContent) { mutableStateListOf(*BooleanArray(items.size) { false }.toList().toTypedArray()) }

    CardShell(
        label = "清单" + (json.optString("title").takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
        status = if (already) "已发送" else if (dead) "已失效" else null,
        icon = "✅",
    ) {
        items.forEachIndexed { i, item ->
            val isDone = done?.contains(i) == true
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = isDone || checked[i],
                    onCheckedChange = { if (!already && !dead) checked[i] = it },
                    enabled = !already && !dead
                )
                Text(item, style = MaterialTheme.typography.bodySmall.copy(
                    textDecoration = if (isDone) TextDecoration.LineThrough else null))
            }
        }
        Spacer(Modifier.height(2.dp))
        if (!already && !dead) {
            Button(
                onClick = {
                    val picked = checked.indices.filter { checked[it] }
                    onTrace("[check-done] " + picked.joinToString(","))
                    onSend(checklistRequestText(json, picked))
                },
                enabled = checked.any { it },
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 4.dp),
            ) { Text("把勾选项转为待办", style = MaterialTheme.typography.labelMedium) }
        } else {
            Text("已发送创建请求", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** 分派入口（ChatPane 正文分段调用）。 */
@Composable
fun ChatCard(
    seg: ChatSegment.Card,
    msgContent: String,
    onSend: (String) -> Unit,
    onTrace: (String) -> Unit,
) {
    when (seg.type) {
        "plan" -> PlanCard(seg.json)
        "qa" -> QaCard(seg.json, msgContent, onSend, onTrace)
        "schedule" -> ScheduleCard(seg.json, msgContent, onSend, onTrace)
        "checklist" -> ChecklistCard(seg.json, msgContent, onSend, onTrace)
    }
}
