package app.ui.notes

import androidx.compose.animation.AnimatedContent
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ManageSearch
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import app.ui.common.BoardLayout
import io.github.m0use001.planability.desktop.core.rag.NoteRec
import io.github.m0use001.planability.desktop.core.rag.NoteSearchCore
import io.github.m0use001.planability.desktop.core.rag.RagFuse
import io.github.m0use001.planability.desktop.core.rag.SemanticKb
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * 笔记**全库搜索 + 问笔记**双模式板（2026-12-20 phone-c 第十七批，桌面壳 Top4 补齐）。
 *
 * 手机真源 = `ui/notes/NoteSearchUi.kt` 的 GlobalNoteSearchScreen（v54 全库搜索 +
 * v56 双模式：搜笔记=词法列表、问笔记=端侧检索证据包，不生成答案）。
 * 桌面此前板头不摆搜索钮（「桌面没有搜索页 → 不摆假入口」挂账）——本板补上后假入口注释一并撤。
 *
 * 检索走 desktop-core [NoteSearchCore]（词法近似 + 覆盖度拒答）+ 壳层 [SemanticKb] 语义路
 * （没下载 = 纯词面，与手机 NoteVectors 缺席同降级）。
 * 高亮分段抽成 [SearchHighlight.segments] 纯函数（手机同款：长词优先/合并相邻命中/单字不参与）。
 */

/** 命中高亮分段（手机 NoteSearchUi.SearchHighlight 直译，纯函数可单测）。 */
object SearchHighlight {

    fun segments(text: String, needles: List<String>): List<Pair<String, Boolean>> {
        val keys = needles.map { it.trim() }.filter { it.length >= 2 }.distinct().sortedByDescending { it.length }
        if (text.isEmpty() || keys.isEmpty()) return listOf(text to false)
        val out = ArrayList<Pair<String, Boolean>>()
        var i = 0
        while (i < text.length) {
            val hit = keys.firstOrNull { k ->
                i + k.length <= text.length && text.regionMatches(i, k, 0, k.length, ignoreCase = true)
            }
            if (hit != null) {
                val last = out.lastOrNull()
                if (last != null && last.second) out[out.lastIndex] = (last.first + text.substring(i, i + hit.length)) to true
                else out += text.substring(i, i + hit.length) to true
                i += hit.length
            } else {
                val last = out.lastOrNull()
                if (last != null && !last.second) out[out.lastIndex] = (last.first + text[i]) to false
                else out += text[i].toString() to false
                i++
            }
        }
        return out
    }
}

/** 一次检索的视图模型（搜模式 hits / 问模式 verdict+evidence 两态共用一张板）。 */
private data class SearchRow(
    val noteId: String,
    val title: String,
    val snippet: String,
    val bookName: String,
    val source: String,     // 搜模式空串；问模式 = 标题/正文/语义/…
)

private data class AskVerdict(
    val inDomain: Boolean,
    val coverage: Double,
    val noise: Boolean,
    val semanticBest: Float,
)

@Composable
fun NoteSearchBoard(
    notes: List<JSONObject>,
    books: List<JSONObject>,
    semantic: SemanticKb?,
    onOpenNote: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var query by remember { mutableStateOf("") }
    // 0 搜笔记 / 1 问笔记（手机 v56 双模式 chips 同款）
    var mode by remember { mutableStateOf(0) }
    var rows by remember { mutableStateOf<List<SearchRow>>(emptyList()) }
    var verdict by remember { mutableStateOf<AskVerdict?>(null) }
    var busy by remember { mutableStateOf(false) }
    val semanticReady = semantic?.activeModel() != null

    val bookNames = remember(books) { books.associate { it.optString("id") to it.optString("name") } }
    val recs = remember(notes) {
        notes.map { n ->
            NoteRec(
                id = n.optString("id"),
                title = n.optString("title"),
                body = n.optString("body").ifEmpty { n.optString("content") },
                stamp = n.optLong("updatedAt", 0L),
            )
        }
    }
    val needles = remember(query) {
        (listOf(query.trim()) + NoteSearchCore.tokenize(query.trim(), 8)).distinct()
    }

    // 防抖：搜 250ms / 问 600ms（手机同口径）
    LaunchedEffect(query, mode) {
        val q = query.trim()
        if (mode != 0 || q.isEmpty()) { rows = emptyList(); busy = false; return@LaunchedEffect }
        busy = true
        delay(250)
        val lex = NoteSearchCore.lexicalIds(q, recs, 30)
        val byId = recs.associateBy { it.id }
        rows = lex.mapNotNull { id ->
            val r = byId[id] ?: return@mapNotNull null
            SearchRow(
                noteId = r.id,
                title = NoteText.stripLine(r.title).ifBlank { "无标题" },
                snippet = NoteSearchCore.snippet(r, q),
                bookName = bookNames[r.id].orEmpty(),
                source = "",
            )
        }
        busy = false
    }
    LaunchedEffect(query, mode) {
        val q = query.trim()
        if (mode != 1 || q.isEmpty()) { rows = emptyList(); verdict = null; busy = false; return@LaunchedEffect }
        busy = true
        delay(600)
        // 词法召回 → 语义路融合（没下载=空，上层自然退纯词面）→ 覆盖度判定
        val lex = NoteSearchCore.lexicalIds(q, recs, 12)
        val vec = semantic?.search(q, recs, 8)?.map { it.first } ?: emptyList()
        val fused = RagFuse.fuseVector(lex, vec).take(8)
        val byId = recs.associateBy { it.id }
        val lexSet = lex.toSet()
        val vecSet = vec.toSet()
        rows = fused.mapNotNull { id ->
            val r = byId[id] ?: return@mapNotNull null
            SearchRow(
                noteId = r.id,
                title = NoteText.stripLine(r.title).ifBlank { "无标题" },
                snippet = NoteSearchCore.snippet(r, q, 110),
                bookName = bookNames[r.id].orEmpty(),
                source = when {
                    id in vecSet && id !in lexSet -> "语义"
                    r.title.isNotBlank() && r.title.lowercase().contains(q.lowercase()) -> "标题"
                    else -> "正文"
                },
            )
        }
        val coverage = NoteSearchCore.coverageRatio(q, rows.take(3).joinToString("\n") { it.title + "\n" + it.snippet })
        val semanticBest = semantic?.search(q, recs, 3)?.maxOfOrNull { it.second } ?: -1f
        val inDomain = NoteSearchCore.inDomain(rows.isEmpty(), coverage, semanticBest)
        verdict = AskVerdict(inDomain, coverage, NoteSearchCore.isNoise(inDomain, coverage), semanticBest)
        busy = false
    }

    Box(
        modifier.fillMaxSize()
            .clip(RoundedCornerShape(app.ui.common.BoardLayout.Shape))
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.fillMaxSize()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回")
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(if (mode == 1) "问个问题，查笔记里的内容" else "搜索全部笔记") },
                    leadingIcon = {
                        Icon(
                            if (mode == 1) Icons.Rounded.ManageSearch else Icons.Rounded.Search,
                            null, Modifier.size(18.dp),
                        )
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, top = 2.dp, bottom = 2.dp),
            ) {
                app.ui.common.AppFilterChip(
                    selected = mode == 0,
                    onClick = { mode = 0 },
                    label = "搜笔记",
                )
                app.ui.common.AppFilterChip(
                    selected = mode == 1,
                    onClick = { mode = 1 },
                    label = "问笔记",
                )
            }
            Text(
                when {
                    mode == 1 -> if (busy) "检索中…" else if (query.isBlank()) "" else "${rows.size} 条证据"
                    busy -> "搜索中…"
                    query.isBlank() -> ""
                    else -> "${rows.size} 条结果"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 20.dp, top = 2.dp, bottom = 4.dp),
            )
            if (mode == 1) {
                verdict?.let { v ->
                    val (container, content) = when {
                        v.noise || rows.isEmpty() ->
                            MaterialTheme.colorScheme.surfaceContainer to MaterialTheme.colorScheme.onSurfaceVariant
                        v.inDomain ->
                            MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
                        else ->
                            MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
                    }
                    Surface(
                        color = container,
                        contentColor = content,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                            Text(
                                when {
                                    v.noise || rows.isEmpty() -> "笔记里没有查到相关内容——可能还没记录"
                                    v.inDomain -> "笔记里有相关记录"
                                    else -> "覆盖度偏低（${(v.coverage * 100).toInt()}%）——以下是间接相关的内容，请自行核对"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (!semanticReady) {
                                Text(
                                    "想连「意思相近」的内容一起查？在设置 → 模型里下载语义模型",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(top = 3.dp),
                                )
                            }
                        }
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            val emptyText = when {
                mode == 1 -> "查笔记、查内容都行：同时检索标题、正文与分块，\n" +
                    "下载语义模型后「意思相近」的内容也能查到。\n全部在本机完成，不出设备。"
                else -> "输入关键词，搜全部笔记的标题与正文"
            }
            when {
                query.isBlank() -> SearchEmpty(emptyText)
                rows.isEmpty() && !busy -> SearchEmpty(
                    if (mode == 1) "笔记里没有查到「${query.trim()}」相关的内容"
                    else "没有找到「${query.trim()}」"
                )
                else -> LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                    items(rows, key = { it.noteId + it.source }) { row ->
                        SearchRowCard(row, needles, onClick = { onOpenNote(row.noteId) })
                    }
                    item { Spacer(Modifier.height(24.dp)) }
                }
            }
        }
    }
}

@Composable
private fun SearchRowCard(row: SearchRow, needles: List<String>, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                row.title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (row.source.isNotBlank()) {
                Spacer(Modifier.size(6.dp))
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(
                        row.source,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
            if (row.bookName.isNotBlank()) {
                Text(
                    "  · ${row.bookName}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
        Spacer(Modifier.height(3.dp))
        HighlightedText(text = NoteText.flatten(row.snippet, row.title, 90), needles = needles)
    }
}

@Composable
private fun HighlightedText(text: String, needles: List<String>, maxLines: Int = 2) {
    val marked = MaterialTheme.colorScheme.primary
    val bg = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
    val annotated = remember(text, needles) {
        buildAnnotatedString {
            SearchHighlight.segments(text, needles).forEach { (s, hit) ->
                if (hit) {
                    withStyle(SpanStyle(color = marked, background = bg, fontWeight = FontWeight.Medium)) { append(s) }
                } else append(s)
            }
        }
    }
    Text(annotated, style = MaterialTheme.typography.bodySmall, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun SearchEmpty(text: String) {
    Box(Modifier.fillMaxSize().padding(top = 96.dp), contentAlignment = Alignment.TopCenter) {
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
