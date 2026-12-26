package app.ui.memories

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ai.ShellWiring
import app.ui.common.BoardHeader
import app.ui.common.BoardRowDivider
import app.ui.common.BoardSectionTitle
import app.ui.common.MasterDetail
import app.ui.common.SplitBoards
import app.ui.common.canSplit
import app.ui.common.pressScale
import app.ui.common.subPageTransitionSpec
import app.ui.common.winSizeOf
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 记忆库页（C4，桌面第 8 页）：JsonStore memories 唯一真源（与 memory_search/抽取器同源）。
 * 左板=有效条目列表（搜索过滤，失效不占列表由概览报数）；右板=选中详情（body 全文+失效动作）
 * 或未选中概览（分型计数/失效数/最近更新）。失效动作走 wiring.runTool("memory_invalidate")
 * ——与模型同一执行面（含撤销登记），不在 UI 里私改库。
 */

/** 条目可见性（与 CoreTools.memory_search 同判据：invalidAt 存在即不可见）。纯函数，门钉住。 */
fun memoryVisible(m: JSONObject): Boolean = !(m.has("invalidAt") && !m.isNull("invalidAt"))

/** 列表行副题：类型 + 新鲜度（纯函数）。 */
fun memoryRowSub(m: JSONObject, nowMs: Long): String {
    val updated = m.optLong("updatedAt", m.optLong("createdAt", 0))
    val age = if (updated <= 0) "未知时间" else {
        val days = (nowMs - updated) / 86_400_000
        when {
            days <= 0 -> "今天更新"
            days < 30 -> "$days 天前更新"
            else -> "${days / 30} 个月前更新"
        }
    }
    return "［${m.optString("type", "note")}］ $age"
}

/** 概览：按类型计数（降序）。纯函数。 */
fun memoryTypeCounts(list: List<JSONObject>): List<Pair<String, Int>> =
    list.groupingBy { it.optString("type", "note") }.eachCount().entries.sortedWith(
        compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key },
    ).map { it.key to it.value }

@Composable
fun MemoriesPane(wiring: ShellWiring, modifier: Modifier = Modifier) {
    val store = wiring.store
    var tick by remember { mutableStateOf(0) }
    var all by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf("") }
    var confirmInvalidate by remember { mutableStateOf<JSONObject?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(tick) {
        all = store.live("memories")
    }
    // 记忆抽取是后台写侧：observe 到了就重读（同源刷新，不轮询）
    LaunchedEffect(Unit) { store.observe.collect { tick++ } }

    val visible = remember(all, tick, query) {
        val q = query.trim().lowercase()
        all.filter { memoryVisible(it) }
            .filter { m ->
                q.isEmpty() ||
                    listOf("name", "description", "body").any { m.optString(it).lowercase().contains(q) }
            }
            .sortedByDescending { it.optLong("updatedAt", it.optLong("createdAt", 0)) }
    }
    val invalidCount = remember(all, tick) { all.count { !memoryVisible(it) } }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val wide = winSizeOf(maxWidth).canSplit()
        SplitBoards(
            twoPane = wide,
            detailWidth = MasterDetail.detailWidthFor(maxWidth, content = true),
            primary = {
                Column(Modifier.fillMaxSize()) {
                    BoardHeader(title = "记忆库", subtitle = "${visible.size} 条有效 · $invalidCount 条已失效")
                    BoardRowDivider()
                    OutlinedTextField(
                        value = query, onValueChange = { query = it },
                        placeholder = { Text("搜索名称/描述/正文") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        if (visible.isEmpty()) {
                            Text(
                                if (query.isNotBlank()) "（没有匹配「$query」的记忆）"
                                else "（还没有记忆。日常对话会自动进入抽取；也可以让 AI memory_add）",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                        visible.forEach { m ->
                            val id = m.optString("id")
                            Row(
                                Modifier.fillMaxWidth().pressScale().clickable { selectedId = id }
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(m.optString("name"), fontWeight = FontWeight.SemiBold, maxLines = 1)
                                    Text(
                                        m.optString("description").take(60),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                    )
                                    Text(memoryRowSub(m, System.currentTimeMillis()), style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            BoardRowDivider()
                        }
                    }
                }
            },
            secondary = {
                // 右板 详情⇄概览 切换走子页推入动画（第十四批补齐）
                AnimatedContent(
                    targetState = selectedId,
                    transitionSpec = { subPageTransitionSpec(targetState != null) },
                    label = "memories-detail-push",
                    modifier = Modifier.fillMaxSize(),
                ) { sid ->
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val sel = sid?.let { id -> all.firstOrNull { it.optString("id") == id && memoryVisible(it) } }
                        if (sel == null) {
                            BoardSectionTitle("分布")
                            val counts = memoryTypeCounts(visible)
                            if (counts.isEmpty()) Text("（无数据）", style = MaterialTheme.typography.bodySmall)
                            counts.forEach { (type, n) -> Text("$type：$n 条", style = MaterialTheme.typography.bodyMedium) }
                            Spacer(Modifier.height(8.dp))
                            BoardSectionTitle("最近更新")
                            visible.take(5).forEach {
                                Text("· ${it.optString("name")}", style = MaterialTheme.typography.bodySmall)
                            }
                            if (invalidCount > 0) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    "另有 $invalidCount 条已失效（保留不删，AI 检索不到；恢复需走 memory 工具面）",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        } else {
                            BoardHeader(title = sel.optString("name"), subtitle = memoryRowSub(sel, System.currentTimeMillis()))
                            BoardRowDivider()
                            Text(sel.optString("description"), style = MaterialTheme.typography.bodyMedium)
                            Text(
                                sel.optString("body").ifBlank { "（无正文）" },
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(
                                    enabled = busy.isEmpty(),
                                    onClick = { confirmInvalidate = sel },
                                ) { Text("失效这条", color = MaterialTheme.colorScheme.error) }
                            }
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

    confirmInvalidate?.let { victim ->
        AlertDialog(modifier = Modifier.motionEnter(),
            onDismissRequest = { confirmInvalidate = null },
            title = { Text("失效「${victim.optString("name")}」？") },
            text = { Text("失效不删除：条目保留但 AI 检索不再命中（与手机端 memory_invalidate 同款语义）。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmInvalidate = null
                    busy = "失效中…"
                    scope.launch {
                        val r = wiring.runTool?.invoke(
                            "memory_invalidate",
                            JSONObject().put("names", victim.optString("id")).put("reason", "用户在记忆库页手动失效"),
                        )
                        busy = if (r?.ok == true) "已失效" else "失效失败：${r?.content?.take(60)}"
                        if (selectedId == victim.optString("id")) selectedId = null
                        tick++
                    }
                }) { Text("失效", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmInvalidate = null }) { Text("取消") } },
        )
    }
}
