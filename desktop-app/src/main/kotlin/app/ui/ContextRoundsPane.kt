package app.ui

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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ui.common.BoardHeader
import org.json.JSONArray
import org.json.JSONObject

/**
 * 上下文轮览面板（2026-12-21 phone-c 第二十一批，Top6 会话面板族诚实子集）。
 *
 * 手机真源 = `ui/info/ChatContextEditor.kt` ContextEditorScreen：按 user 边界分轮、逐轮
 * token、原文预览、连续选区、压缩/恢复。桌面 chat_sessions.history 有完整消息链（role/content/
 * tool_calls），token 口径与 ContextBudget.estimateTokens 同（(chars+3)/4）→ **轮分组+token+
 * 预览+连续选区+复制选中**能做真。
 *
 * **诚实边界**：手机「压缩/恢复」依赖 CompactMarker 表——桌面**无该集合**，不摆假按钮
 * （SessionHistory 的检查点是另一套语义，不混用）；「工作流页」依赖会话绑定的 model/thinking/
 * perm/plan checklist——桌面 chat_sessions 无这些字段、thinking 也无，按假旋钮纪律挂账不摆。
 */

/** 一轮消息（手机 ChatRound 同构）。 */
data class ContextRound(
    val indexRange: IntRange,
    val firstUser: String,
    val tokens: Int,
    val preview: String,
    val roles: List<String>,
)

object ContextRounds {
    /** token 估算（手机 ContextEngine.estTokens / 桌面 ContextBudget.estimateTokens 同口径）。 */
    fun tokensOf(m: JSONObject): Int {
        val content = m.optString("content")
        val calls = m.optString("tool_calls")
        return (content.length + calls.length + 3) / 4
    }

    /** 按 user 边界分轮：每遇 role=user 开新轮，轮含其后 assistant/tool（手机 chatRounds 同算法）。 */
    fun group(history: List<JSONObject>): List<ContextRound> {
        if (history.isEmpty()) return emptyList()
        val out = mutableListOf<ContextRound>()
        var start = 0
        for (i in 1..history.size) {
            val isBoundary = i == history.size || history[i].optString("role") == "user"
            if (isBoundary) {
                val slice = history.subList(start, i)
                val firstUser = slice.first().optString("content")
                out += ContextRound(
                    indexRange = start..(i - 1),
                    firstUser = firstUser,
                    tokens = slice.sumOf { tokensOf(it) },
                    preview = firstUser.lineSequence().firstOrNull()?.take(60) ?: "",
                    roles = slice.map { it.optString("role") },
                )
                start = i
            }
        }
        return out
    }

    /** 连续选区：点第 i 轮 —— 与选区相邻扩选、边缘缩选、否则从该轮重开（手机同语义）。 */
    fun toggleSelection(first: Int, last: Int, clicked: Int): Pair<Int, Int> = when {
        first < 0 -> clicked to clicked
        clicked == first - 1 -> (clicked to last)
        clicked == last + 1 -> (first to clicked)
        clicked == first -> (first + 1 to last).takeIf { it.first <= it.second } ?: (-1 to -1)
        clicked == last -> (first to last - 1).takeIf { it.first <= it.second } ?: (-1 to -1)
        clicked in first..last -> (-1 to -1)
        else -> clicked to clicked
    }

    /** 选区原文（用于复制/导出，轮之间空行分隔）。 */
    fun selectedText(history: List<JSONObject>, rounds: List<ContextRound>, sel: Pair<Int, Int>): String {
        if (sel.first < 0) return ""
        return rounds.let { rs ->
            val lo = rs.getOrNull(sel.first)?.indexRange?.first ?: return ""
            val hi = rs.getOrNull(sel.second)?.indexRange?.last ?: return ""
            history.subList(lo, hi + 1).joinToString("\n\n") { m ->
                val role = m.optString("role")
                "[$role] " + m.optString("content")
            }
        }
    }
}

@Composable
fun ContextRoundsPane(
    session: JSONObject,
    modifier: Modifier = Modifier,
    onBack: () -> Unit = {},
) {
    val history = remember(session) {
        runCatching {
            val arr = session.optJSONArray("history") ?: JSONArray()
            (0 until arr.length()).map { arr.getJSONObject(it) }
        }.getOrDefault(emptyList())
    }
    val rounds = remember(history) { ContextRounds.group(history) }
    var sel by remember { mutableStateOf(-1 to -1) }
    val totalTok = rounds.sumOf { it.tokens }

    Box(
        modifier.fillMaxSize()
            .clip(RoundedCornerShape(app.ui.common.BoardLayout.Shape))
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.fillMaxSize()) {
            BoardHeader(
                title = "上下文",
                leading = {
                    androidx.compose.material3.IconButton(onClick = onBack) {
                        androidx.compose.material3.Icon(
                            Icons.Rounded.ArrowBack, "返回"
                        )
                    }
                },
            )
            Spacer(Modifier.height(4.dp))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = app.ui.common.BoardLayout.Padding),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    session.optString("title").ifBlank { "（无标题会话）" },
                    style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "共 ${rounds.size} 轮 · ≈ $totalTok tokens",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            HorizontalDivider(Modifier.padding(vertical = 6.dp))
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = app.ui.common.BoardLayout.Padding)) {
                items(rounds, key = { it.indexRange.first }) { r ->
                    val i = rounds.indexOf(r)
                    val inSel = sel.first >= 0 && i in sel.first..sel.second
                    Column(
                        Modifier.fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (inSel) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceContainer
                            )
                            .clickable { sel = ContextRounds.toggleSelection(sel.first, sel.second, i) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "第 ${i + 1} 轮", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            Text("≈ ${r.tokens} tokens", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary)
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(
                            r.preview.ifBlank { "（空消息）" }, style = MaterialTheme.typography.bodySmall,
                            maxLines = 3, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                item { Spacer(Modifier.height(16.dp)) }
            }
        }
        // 底部选区操作条（复制选中 → 写剪贴板，真能力）
        if (sel.first >= 0) {
            Box(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(MaterialTheme.colorScheme.secondaryContainer),
            ) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "已选第 ${sel.first + 1}–${sel.second + 1} 轮",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    Spacer(Modifier.width(12.dp))
                    OutlinedButton(onClick = {
                        val text = ContextRounds.selectedText(history, rounds, sel)
                        runCatching {
                            java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(
                                java.awt.datatransfer.StringSelection(text), null
                            )
                        }
                    }) { Text("复制选中") }
                }
            }
        }
    }
}
