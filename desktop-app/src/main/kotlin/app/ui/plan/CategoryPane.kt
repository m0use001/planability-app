package app.ui.plan

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ui.common.AppButtonGroup
import app.ui.common.AppFilterChip
import app.ui.common.BoardLayout
import app.ui.common.BoardSubHeader
import app.ui.common.DesktopLabelStore
import app.ui.common.PaneEmptyBlock
import app.ui.common.motionEnter
import app.ui.common.pressScale
import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONObject

/**
 * 分类管理（第二十四批 Top9，手机 `PlanScreen.CategoryManagerScreen` 诚实子集）。
 *
 * 手机两 Tab：**标签页**展示真实 labels 自由文本（kind=0 分类体系 v14 后已退役，手机也
 * 不再从编辑器写入）+ **地点页**（CategoryEntity kind=1，添加/改坐标走地图选点）。
 *
 * 桌面诚实边界：**地图选点不摆**（MapPicker 依赖 Android 地图/POI SDK）——地点支持手输
 * 名称与经纬度、displayNames（两级地点的显示地名）换行编辑；「地图选点在手机端」文案写明。
 * 标签改名/删除扫三集合 labels CSV（与 [DesktopLabelStore.names] 来源一致，改完下拉即时同步）；
 * 手机删除标签还会清 label_colors——桌面无该集合，颜色键保留不清（挂账注明）。
 */
object CategoryCore {

    /** 三处带 labels 的集合（与 DesktopLabelStore.names 来源同口径）。 */
    val LABEL_SOURCES = listOf("notebooks", "todos", "schedules")

    /** 改名：所有含 old 的记录 CSV 替换（手机 renameLabelEverywhere 同语义，返回改动数）。 */
    fun renameLabelEverywhere(store: JsonStore, old: String, new: String): Int {
        if (old == new || new.isBlank()) return 0
        var n = 0
        LABEL_SOURCES.forEach { col ->
            store.live(col).forEach { r ->
                if (DesktopLabelStore.has(r, old)) {
                    val merged = JSONObject(r.toString())
                        .put("labels", DesktopLabelStore.replace(r.optString("labels"), old, new))
                    store.upsert(col, merged)
                    n++
                }
            }
        }
        return n
    }

    /** 删除：从所有条目上摘掉该标签（手机 deleteLabelEverywhere 的条目半；label_colors 无集合不清）。 */
    fun deleteLabelEverywhere(store: JsonStore, label: String): Int {
        var n = 0
        LABEL_SOURCES.forEach { col ->
            store.live(col).forEach { r ->
                if (DesktopLabelStore.has(r, label)) {
                    val merged = JSONObject(r.toString())
                        .put("labels", DesktopLabelStore.remove(r.optString("labels"), label))
                    store.upsert(col, merged)
                    n++
                }
            }
        }
        return n
    }

    /** 地点分类（kind=1）→ 编辑器/列表用三元组。 */
    fun places(store: JsonStore): List<JSONObject> =
        store.live("categories").filter { it.optInt("kind") == 1 }
}

/** 分类管理整板（标签 / 地点 两段）。 */
@Composable
fun CategoryPane(store: JsonStore, modifier: Modifier = Modifier, onBack: () -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    var tick by remember { mutableIntStateOf(0) }
    // 标签页：频次与名字同源现算（改名/删除后 tick 刷新）
    val labelCounts = remember(tick) {
        val freq = LinkedHashMap<String, Int>()
        CategoryCore.LABEL_SOURCES.forEach { col ->
            store.live(col).forEach { r ->
                DesktopLabelStore.parse(r.optString("labels")).forEach { freq[it] = (freq[it] ?: 0) + 1 }
            }
        }
        freq.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key to it.value }
    }
    val places = remember(tick) { CategoryCore.places(store) }

    var renameFrom by remember { mutableStateOf<String?>(null) }
    var deleteFrom by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<JSONObject?>(null) }
    var showEditor by remember { mutableStateOf(false) }

    Column(
        modifier.fillMaxSize()
            .clip(RoundedCornerShape(BoardLayout.Shape))
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        BoardSubHeader(
            title = "分类管理",
            backIcon = Icons.AutoMirrored.Rounded.ArrowBack,
            onBack = onBack,
            actions = {
                IconButton(onClick = { editing = null; showEditor = true }) {
                    Icon(Icons.Rounded.Add, "添加")
                }
            },
        )
        AppButtonGroup(
            options = listOf("标签", "地点"),
            selectedIndex = tab,
            onSelect = { tab = it },
            modifier = Modifier.padding(horizontal = BoardLayout.Padding).padding(bottom = 8.dp),
        )
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = BoardLayout.Padding, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (tab == 0) {
                if (labelCounts.isEmpty()) {
                    PaneEmptyBlock("还没有标签——在日程/待办/笔记本上打标签后这里会汇总")
                }
                labelCounts.forEach { (name, count) ->
                    CategoryRow(
                        title = name,
                        subtitle = "被 $count 条记录使用",
                        onClick = { renameFrom = name },
                        onDelete = { deleteFrom = name },
                    )
                }
            } else {
                if (places.isEmpty()) {
                    PaneEmptyBlock("还没有地点——新建一个（地图选点在手机端，桌面手输名称与坐标）")
                }
                places.forEach { p ->
                    val lat = p.optDouble("lat", 0.0)
                    val lng = p.optDouble("lng", 0.0)
                    CategoryRow(
                        title = p.optString("name"),
                        subtitle = buildString {
                            if (lat != 0.0 || lng != 0.0) append("%.5f, %.5f".format(lat, lng))
                            else append("未绑坐标")
                            val dn = p.optString("displayNames").split('\n').map { it.trim() }.filter { it.isNotEmpty() }
                            if (dn.isNotEmpty()) append(" · 显示名 ${dn.size} 个")
                        },
                        onClick = { editing = p; showEditor = true },
                        onDelete = { store.purge("categories", p.optString("id")); tick++ },
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    renameFrom?.let { old ->
        LabelRenameDialog(
            old = old,
            onConfirm = { new ->
                CategoryCore.renameLabelEverywhere(store, old, new)
                renameFrom = null
                tick++
            },
            onDismiss = { renameFrom = null },
        )
    }
    deleteFrom?.let { name ->
        AlertDialog(
            modifier = Modifier.motionEnter(),
            onDismissRequest = { deleteFrom = null },
            title = { Text("删除标签「$name」？") },
            text = { Text("会从所有日程/待办/笔记本上移除这个标签；条目本身不会被删。（桌面无标签颜色库，颜色键保留）") },
            confirmButton = {
                TextButton(onClick = {
                    CategoryCore.deleteLabelEverywhere(store, name)
                    deleteFrom = null
                    tick++
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteFrom = null }) { Text("取消") } },
        )
    }
    if (showEditor) {
        PlaceEditor(
            store = store,
            initial = editing,
            onSaved = { tick++ },
            onDismiss = { showEditor = false },
        )
    }
}

/** 一行（18dp 卡：标题+副行+改/删两钮） */
@Composable
private fun CategoryRow(title: String, subtitle: String, onClick: () -> Unit, onDelete: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .pressScale()
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton(onClick = onClick) {
            Icon(Icons.Rounded.Edit, "改名", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton(onClick = onDelete) {
            Icon(Icons.Rounded.Delete, "删除", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun LabelRenameDialog(old: String, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var newName by remember { mutableStateOf(old) }
    AlertDialog(
        modifier = Modifier.motionEnter(),
        onDismissRequest = onDismiss,
        title = { Text("改名标签") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("「$old」→", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    singleLine = true,
                    label = { Text("新名称") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = newName.isNotBlank() && newName.trim() != old,
                onClick = { onConfirm(newName.trim()) },
            ) { Text("改名") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/** 地点新建/编辑（名称 + 可选经纬度 + 显示名多行；地图选点在手机端）。 */
@Composable
private fun PlaceEditor(store: JsonStore, initial: JSONObject?, onSaved: () -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(initial?.optString("name") ?: "") }
    var lat by remember { mutableStateOf(initial?.optDouble("lat", 0.0)?.takeIf { it != 0.0 }?.toString() ?: "") }
    var lng by remember { mutableStateOf(initial?.optDouble("lng", 0.0)?.takeIf { it != 0.0 }?.toString() ?: "") }
    var displayNames by remember { mutableStateOf(initial?.optString("displayNames") ?: "") }

    AlertDialog(
        modifier = Modifier.motionEnter(),
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "新建地点" else "编辑地点") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text("地点名称（绑定地名）") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = lat, onValueChange = { lat = it },
                        label = { Text("纬度（可选）") }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = lng, onValueChange = { lng = it },
                        label = { Text("经度（可选）") }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                Text(
                    "地图选点在手机端（桌面无地图）；坐标可手输，不填=未绑坐标。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = displayNames, onValueChange = { displayNames = it },
                    label = { Text("显示地名（每行一个，可选）") },
                    modifier = Modifier.fillMaxWidth(), minLines = 2,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank(),
                onClick = {
                    val rec = JSONObject(initial?.toString() ?: JSONObject().put("id", JsonStore.newId()))
                    rec.put("name", name.trim())
                        .put("kind", 1)
                        .put("createdAt", initial?.optLong("createdAt") ?: System.currentTimeMillis())
                    val la = lat.trim().toDoubleOrNull() ?: 0.0
                    val lo = lng.trim().toDoubleOrNull() ?: 0.0
                    rec.put("lat", la).put("lng", lo)
                    if (displayNames.isNotBlank()) rec.put("displayNames", displayNames)
                    else rec.remove("displayNames")
                    store.upsert("categories", rec)
                    onSaved()
                    onDismiss()
                },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
