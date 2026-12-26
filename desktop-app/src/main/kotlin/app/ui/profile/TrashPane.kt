package app.ui.profile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ui.common.AppButtonGroup
import app.ui.common.PaneEmptyBlock
import app.ui.common.pressScale
import io.github.m0use001.planability.desktop.core.store.JsonStore
import kotlinx.coroutines.launch

/** 回收站三个 tab 对应的集合名（与删除入口 softDelete 的集合同名，别各写一份）。 */
private fun trashCollection(tab: Int): String = when (tab) {
    0 -> "schedules"
    1 -> "todos"
    else -> "notes"
}

/**
 * 回收站（手机 `profile/ProfileScreens.kt TrashScreen` 直译，第十批）。
 *
 * **为什么现在才补**：桌面 `PlanPane`/`NotesPane`/`NotebookEditorBoard` 的删除确认文案一直写着
 * 「删除后可在回收站恢复」，但桌面**根本没有回收站页**——文案承诺了做不到的事，是体验 bug
 * （子代理全量盘点 Top 1）。数据层是软删（`JsonStore.softDelete` 打 `deletedAt` 墓碑），
 * 所以只差读取面与恢复/彻底删除两个动作；「清空」与确认框挂在 [ProfileSubPage] 的公共板头 actions
 * （手机 topBar actions 同位），这里不重复画头。
 *
 * 手机构图：BoardSubHeader → 三段 tab → 列表行（标题 + 恢复 + 彻底删除）→ 空态。
 * 桌面无 TabRow，分段用既有 [AppButtonGroup]（批 8 已带滑动指示，与手机 TabRow 指示动画同档）。
 */
@Composable
fun TrashPane(
    store: JsonStore,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(0) }
    var rows by remember { mutableStateOf(listOf<Pair<String, String>>()) }

    fun reload() {
        rows = store.load(trashCollection(tab))
            .filter { it.has("deletedAt") && !it.isNull("deletedAt") }
            .map { it.optString("id") to it.optString("title").ifBlank { "无标题" } }
    }
    LaunchedEffect(tab) { reload() }
    LaunchedEffect(Unit) { store.observe.collect { reload() } }

    Surface(
        modifier = modifier.fillMaxSize(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column {
            AppButtonGroup(
                options = listOf("日程", "待办", "笔记"),
                selectedIndex = tab,
                onSelect = { tab = it },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                if (rows.isEmpty()) {
                    item {
                        PaneEmptyBlock(
                            "回收站是空的",
                            modifier = Modifier.padding(vertical = 16.dp),
                        )
                    }
                }
                items(rows, key = { "${tab}-${it.first}" }) { (id, title) ->
                    // 手机同构：列表自带横内缩，行只留 vertical 6（48dp 触控行 + 12 = 60dp 行距）
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable {
                                // 整行点 = 恢复（正面动作，与手机「恢复」钮同语义）
                                scope.launch { store.restore(trashCollection(tab), id) }
                            }
                            .padding(vertical = 6.dp, horizontal = 4.dp),
                    ) {
                        Text(
                            title,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = {
                            scope.launch { store.restore(trashCollection(tab), id) }
                        }) { Text("恢复") }
                        IconButton(onClick = {
                            scope.launch { store.purge(trashCollection(tab), id) }
                        }, modifier = Modifier.pressScale()) {
                            Icon(
                                Icons.Rounded.Delete, "彻底删除",
                                tint = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
                item { Spacer(Modifier.height(40.dp)) }
            }
        }
    }
}
