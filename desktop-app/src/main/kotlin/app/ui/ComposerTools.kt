package app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import app.ui.common.AppFilterChip
import io.github.m0use001.planability.desktop.core.DesktopPaths
import io.github.m0use001.planability.desktop.core.agents.LinkedRef
import io.github.m0use001.planability.desktop.core.store.JsonStore
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

/**
 * 输入卡四通道（项目/附件/技能/模型）的**真能力**与**复用件**（phone-c 2026-12-20 拆件）：
 *
 *  · **项目**：`projects.json` 真集合 → 选中后加一枚 `LinkedRef("project")` 胶囊，
 *    发送时由 `LinkedResolver` 注入「项目名 + 目录」（内核新增的 project 种类）；
 *  · **附件**：Windows 文件对话框选一个本地文件 → `LinkedRef("file", 路径)` 胶囊，
 *    注入路径与文件名，模型按需用 `file_read_text` 读（不在工作区时如实提示用户）；
 *  · **技能**：`memories` 里 `type=skill` 的真条目 → `LinkedRef("skill")` 胶囊（内核已支持）；
 *  · **模型**（第十五批「模型都没法选择」修复）：清单 = `models.enabled`（kv/config）→
 *    `models.catalog`（点开菜单时 GET 远端 /models 抓的真实目录，缓存）→ 至少当前模型一枚；
 *    点选写 `kv model.current`——壳层 KV 事件订阅会热换主槽（ShellWiring.kvHotApplyTarget），
 *    与 `model_switch` 工具走同一条链，不是另开一条假开关。菜单里带「刷新模型列表」与
 *    明确的失败原因（不再因为 models.enabled 没配就整行点不开）。
 *
 * 2026-12-20 拆分原因：手机信息页的**落地卡**（项目在卡内首行、附件/技能是图标排、
 * 模型胶囊+发送在卡内底行）与**对话卡**（模型胶囊在左、+ 与圆形发送在右）构图不同，
 * 但四通道数据源与菜单是同一份——拆成 [ProjectPicker]/[AttachmentPicker]/[SkillPicker]/
 * [ModelPicker] 四个件，两种构图各自拼，菜单逻辑不复制第二份。
 */

/** 四通道共享数据（磁盘/config 真源）：落地卡与对话卡共用一份 remember。 */
class ComposerData(val store: JsonStore) {
    var projects by mutableStateOf(listOf<JSONObject>())
        private set
    var skills by mutableStateOf(listOf<JSONObject>())
        private set
    var modelList by mutableStateOf(listOf<String>())
        private set
    var modelCurrent by mutableStateOf("")
        private set
    /** 自动化任务（右板自动化胶囊行的启用计数真源）。 */
    var automations by mutableStateOf(listOf<JSONObject>())
        private set

    internal fun reload() {
        projects = store.live("projects")
        automations = store.live("automations")
        skills = store.live("memories").filter { it.optString("type") == "skill" }
        val cfg = runCatching {
            JSONObject(File(DesktopPaths.appRoot(), "config.json").readText(Charsets.UTF_8))
        }.getOrDefault(JSONObject())
        fun csv(s: String?): List<String> =
            s?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        // 当前模型：kv model.current → config.mainModel → env → Electron 缺省（mimo-v2.6-flash）
        modelCurrent = store.kvGet("model.current")?.takeIf { it.isNotBlank() }
            ?: cfg.optString("mainModel").takeIf { it.isNotBlank() }
            ?: System.getenv("PLANABILITY_AI_MAIN_MODEL")?.takeIf { it.isNotBlank() }
            ?: "mimo-v2.6-flash"
        // 可选清单：显式启用清单 → 远端 /models 抓取缓存（models.catalog）→ 至少当前模型一枚
        // （旧版只认 models.enabled，没配就空清单 → 整行点不开，用户报「模型都没法选择」）
        val enabled = csv(store.kvGet("models.enabled")?.takeIf { it.isNotBlank() }
            ?: cfg.optString("modelsEnabled").takeIf { it.isNotBlank() })
        val catalog = csv(store.kvGet("models.catalog"))
        modelList = (if (enabled.isNotEmpty()) enabled else catalog).ifEmpty { listOf(modelCurrent) }
            .distinct()
    }
}

@Composable
fun rememberComposerData(store: JsonStore): ComposerData {
    val data = remember { ComposerData(store) }
    LaunchedEffect(Unit) {
        data.reload()
        store.observe.collect { data.reload() }
    }
    return data
}

/**
 * 选择器弹层（手机 ModalBottomSheet 的桌面等价，2026-12-21 phone-c 第二十批）。
 *
 * 用户截图点名：桌面模型菜单是裸 `DropdownMenu`（文字塞 ✓、无标题、行距松散），
 * 手机是带「标题 + 副标题 + 前置选中图标 + 限高滚动」的 sheet。这里收一个统一口径，
 * Model/Project/Skill 三个选择器共用，别再各写一份裸菜单（漂移根）。
 *
 * 桌面是窗口应用不照搬底部抽屉手势，但**内容构图对齐手机 sheet**：圆角 surfaceContainer、
 * 头部标题+副标题、限高内滚的条目区。条目用 [PickerRow]（前置 CheckCircle/FiberManualRecord）。
 */
@Composable
private fun PickerMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(16.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier.widthIn(max = 320.dp),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Column(
            Modifier.fillMaxWidth().heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 4.dp),
            content = content,
        )
        Spacer(Modifier.height(8.dp))
    }
}

/** 选择器条目（手机模型 sheet 行同构：前置选中图标 + 名称，圆角可点、紧凑内距）。 */
@Composable
private fun PickerRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
    ) {
        Icon(
            if (selected) Icons.Rounded.CheckCircle else Icons.Rounded.FiberManualRecord,
            null, Modifier.size(15.dp),
            tint = if (selected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f, fill = false),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (trailing != null) {
            Spacer(Modifier.width(6.dp))
            trailing()
        }
    }
}

/** 项目通道。[asRow]=手机落地卡卡内首行的纯文本行构图；默认胶囊构图。 */
@Composable
fun ProjectPicker(
    data: ComposerData,
    pickedProject: String?,
    onAddChip: (LinkedChip) -> Unit,
    modifier: Modifier = Modifier,
    asRow: Boolean = false,
) {
    var menu by remember { mutableStateOf(false) }
    Box(modifier) {
        if (asRow) {
            // 手机 InfoCenterScreen 落地卡首行同构（2026-12-20 真机 + 源码对账）：
            // 图标 18 + 6dp + labelMedium 文案，药丸触控区，**无 ▾**（旧桌面的尖角是脑补）。
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .padding(start = 4.dp, bottom = 8.dp)
                    .clip(RoundedCornerShape(percent = 50))
                    .clickable { menu = true }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Icon(
                    Icons.Rounded.FolderOpen, null, Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    pickedProject ?: "选择项目",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (pickedProject != null) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 200.dp),
                )
            }
        } else {
            AppFilterChip(
                selected = pickedProject != null,
                onClick = { menu = true },
                label = (pickedProject ?: "选择项目") + " ▾",
            )
        }
        PickerMenu(expanded = menu, onDismiss = { menu = false }, title = "选择项目", subtitle = "勾连到本轮对话") {
            if (data.projects.isEmpty()) {
                Text("（还没有项目）", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp))
            }
            data.projects.forEach { p ->
                val name = p.optString("name").ifBlank { "未命名项目" }
                PickerRow(label = name, selected = pickedProject == name, onClick = {
                    menu = false
                    onAddChip(LinkedChip(LinkedRef("project", p.optString("id"), name), "项目·$name"))
                })
            }
        }
    }
}

/** 附件通道（真文件对话框）。[asIcon]=图标钮构图；默认胶囊。 */
@Composable
fun AttachmentPicker(onAddChip: (LinkedChip) -> Unit, modifier: Modifier = Modifier, asIcon: Boolean = false) {
    fun pick() {
        val picked = pickLocalFile() ?: return
        onAddChip(LinkedChip(LinkedRef("file", picked.absolutePath, picked.name), "附件·${picked.name}"))
    }
    if (asIcon) {
        IconButton(onClick = ::pick, modifier = modifier) {
            Icon(
                Icons.Rounded.AttachFile, "附件", Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    } else {
        AppFilterChip(selected = false, onClick = ::pick, label = "附件", modifier = modifier)
    }
}

/** 技能通道（memories type=skill）。[asIcon]=图标钮构图；默认胶囊。 */
@Composable
fun SkillPicker(
    data: ComposerData,
    selected: Boolean,
    onAddChip: (LinkedChip) -> Unit,
    modifier: Modifier = Modifier,
    asIcon: Boolean = false,
) {
    var menu by remember { mutableStateOf(false) }
    Box(modifier) {
        if (asIcon) {
            IconButton(onClick = { menu = true }) {
                Icon(
                    Icons.Rounded.AutoAwesome, "技能", Modifier.size(20.dp),
                    tint = if (selected) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            AppFilterChip(selected = selected, onClick = { menu = true }, label = "技能 ▾")
        }
        PickerMenu(expanded = menu, onDismiss = { menu = false }, title = "选择技能", subtitle = "技能会注入本轮上下文") {
            if (data.skills.isEmpty()) {
                Text("（还没有技能，可在记忆库里新建 type=skill）", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp))
            }
            data.skills.forEach { m ->
                val name = m.optString("name").ifBlank { "未命名技能" }
                PickerRow(label = name, selected = false, onClick = {
                    menu = false
                    onAddChip(LinkedChip(LinkedRef("skill", m.optString("id"), name), "技能·$name"))
                })
            }
        }
    }
}

/**
 * 模型通道（真切换：写 kv model.current → 壳层热换主槽）。
 * [onRefreshModels]：远端模型目录抓取（ShellWiring.fetchModelCatalog → GET /models）；
 * 菜单点开时清单还只有兜底一枚就自动抓一次；菜单底部常驻「刷新模型列表」与失败原因。
 */
@Composable
fun ModelPicker(
    data: ComposerData,
    modifier: Modifier = Modifier,
    asSummaryRow: Boolean = false,
    onRefreshModels: (suspend () -> Result<List<String>>)? = null,
) {
    var menu by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var fetchError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun refresh() {
        val fn = onRefreshModels ?: return
        if (refreshing) return
        refreshing = true
        fetchError = null
        scope.launch {
            val r = runCatching { fn() }.getOrElse { Result.failure(it) }
            refreshing = false
            r.onSuccess { list ->
                if (list.isEmpty()) {
                    fetchError = "模型列表为空（服务端 /models 没有返回条目）"
                } else {
                    data.store.kvPut("models.catalog", list.joinToString(","))
                    data.reload()
                }
            }.onFailure { fetchError = "获取模型列表失败：${it.message?.take(80) ?: "?"}" }
        }
    }
    fun openMenu() {
        menu = true
        // 既没配 models.enabled 也没抓过目录缓存 → 自动抓一次 /models；已有任一份就不打扰
        val hasExplicit = !data.store.kvGet("models.enabled").isNullOrBlank() ||
            !data.store.kvGet("models.catalog").isNullOrBlank()
        if (!hasExplicit) refresh()
    }
    Box(modifier) {
        if (asSummaryRow) {
            // 手机落地卡底行同构（2026-12-20）：Tune 图标 + 「助手 · 模型」摘要 + 右尖角，
            // 整行可点 opens 模型菜单；旧桌面的胶囊构图是脑补。
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { openMenu() }
                    .padding(horizontal = 6.dp, vertical = 6.dp),
            ) {
                Icon(
                    Icons.Rounded.Tune, null, Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    listOfNotNull("桌面助手", data.modelCurrent.ifBlank { null }).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    Icons.Rounded.ExpandMore, "模型菜单",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            AppFilterChip(
                selected = false,
                onClick = { openMenu() },
                label = "模型 ${data.modelCurrent} ▾",
            )
        }
        PickerMenu(
            expanded = menu,
            onDismiss = { menu = false },
            title = "选择模型",
            subtitle = "切换后本会话后续轮次使用新模型",
        ) {
            data.modelList.forEach { m ->
                PickerRow(label = m, selected = m == data.modelCurrent, onClick = {
                    menu = false
                    data.store.kvPut("model.current", m)
                    data.reload()
                })
            }
            if (onRefreshModels != null) {
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                PickerRow(
                    label = if (refreshing) "刷新模型列表中…" else "刷新模型列表",
                    selected = false,
                    onClick = { if (!refreshing) refresh() },
                )
                fetchError?.let { msg ->
                    Text(
                        msg, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
        }
    }
}

/** 窄窗回退与历史调用方的横排四件（胶囊构图，与拆分前同形）。 */
@Composable
fun ComposerToolsRow(
    store: JsonStore,
    chips: List<LinkedChip>,
    onAddChip: (LinkedChip) -> Unit,
    modifier: Modifier = Modifier,
) {
    val data = rememberComposerData(store)
    val pickedProject = chips.firstOrNull { it.ref.kind == "project" }?.label?.removePrefix("项目·")
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        ProjectPicker(data, pickedProject, onAddChip)
        AttachmentPicker(onAddChip)
        SkillPicker(data, chips.any { it.ref.kind == "skill" }, onAddChip)
        ModelPicker(data)
        Spacer(Modifier.weight(1f))
    }
}

/** Windows 原生文件对话框选一个本地文件；取消返回 null。 */
private fun pickLocalFile(): File? = runCatching {
    val fd = java.awt.FileDialog(null as java.awt.Frame?, "选择附件", java.awt.FileDialog.LOAD)
    fd.isMultipleMode = false
    fd.isVisible = true
    val f = fd.file ?: return@runCatching null
    File(fd.directory ?: "", f)
}.getOrNull()