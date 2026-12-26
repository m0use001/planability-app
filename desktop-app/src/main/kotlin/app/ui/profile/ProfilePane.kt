package app.ui.profile

import app.ui.common.motionEnter

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.CropFree
import androidx.compose.material.icons.rounded.EmojiEvents
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.ShowChart
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.ai.ShellWiring
import app.ui.agents.AgentsPane
import app.ui.automation.AutomationsPane
import app.ui.common.AppFilterChip
import app.ui.common.BoardDivider
import app.ui.common.BoardHeader
import app.ui.common.BoardLayout
import app.ui.common.BoardRowDivider
import app.ui.common.BoardSectionTitle
import app.ui.common.BoardSubHeader
import app.ui.common.PaneContentBlock
import app.ui.common.PaneEmptyBlock
import app.ui.common.PaneStatRow
import app.ui.common.PaneTitleRow
import app.ui.common.SplitBoards
import app.ui.common.boardFrameViewport
import app.ui.common.canSplit
import app.ui.common.pressScale
import app.ui.common.winSizeOf
import app.ui.files.FilesPane
import app.ui.focus.FocusLedger
import app.ui.hub.InfoHubPane
import app.ui.memories.MemoriesPane
import app.ui.theme.FIXED_STYLE_LABELS
import app.ui.theme.ShapeTokens
import app.ui.theme.ThemePrefs
import app.ui.theme.fixedStyleTriad
import io.github.m0use001.planability.desktop.core.DesktopPaths
import io.github.m0use001.planability.desktop.core.rag.EmbeddingModels
import io.github.m0use001.planability.desktop.core.rag.NoteRec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * 「我的」页——按手机平板形态重排（phone-c，2026-12-19；此前是照 Electron Settings.tsx 做的
 * 「五行设置目录 + 右板选中项详情」，与手机 `ui/profile/ProfileScreens.kt` 的宽屏构成完全两样）。
 *
 * 宽屏两板（与手机同构）：
 *  - 左板：板头「我的」+ 三节带图标入口（基础设置 / Agent 能力 / 数据与统计）+ 关于（版本/本机数据）；
 *    点入口 = 主框换成二级页（BoardSubHeader + 返回），右板不动（手机是纸条钻入，桌面先做替换）。
 *  - 右板：「概览」= 账号行 + 数据一览 + 近 7 天专注（未选中时不空）。
 *
 * 二级页去向：桌面已接的接真页面（外观 / 更多设置 / 模型与智能体 / 自动化 / 文件库 / 记忆库…）；
 * **没接的如实写「尚未接入」**，不做假页面（与自动化/文件库「假按钮不做」同纪律）。
 *
 * ## config.json（与 Electron 同一份，merge-patch 写）
 * 读 = 全量 JSON；写 = merge-patch（只动 patch 里的键，不吞别的字段）。主题走 [ThemePrefs]。
 */
@Composable
fun ProfilePane(
    wiring: app.ai.ShellWiring,
    modifier: Modifier = Modifier,
    /** 离屏出图用：直接落到某个二级页（null = 入口列表）。 */
    initialSub: ProfileSub? = null,
) {
    val configPath = remember { File(DesktopPaths.appRoot(), "config.json") }
    var config by remember { mutableStateOf(readConfig(configPath)) }

    fun setConfig(patch: JSONObject) {
        // merge-patch：只动 patch 里的键，不吞别的字段
        val cur = readConfig(configPath)
        val out = JSONObject(cur.toString())
        patch.keys().forEach { k ->
            val v = patch.get(k)
            if (v == JSONObject.NULL) out.remove(k) else out.put(k, v)
        }
        runCatching {
            configPath.parentFile?.mkdirs()
            configPath.writeText(out.toString(1), Charsets.UTF_8)
        }
        config = out
        // 审批档即时生效：策略对象 tier 可变，改档不重开应用（此前只有落盘、运行时仍 confirm）
        if (patch.has("permMode")) {
            wiring.executor.approvalPolicy.tier = out.optString("permMode", "confirm")
        }
        // 模型槽即时生效（第十五批）：「模型都没法选择」修复——改 mainModel/mainKey/mainBaseUrl/
        // worker* 后重建双槽，不用重启（Electron 每次 readSlot() 现读的桌面等价）
        if (listOf("mainModel", "mainKey", "mainBaseUrl", "workerModel", "workerKey").any { patch.has(it) }) {
            wiring.reloadProviderConfig()
        }
    }

    var sub by remember { mutableStateOf(initialSub) }
    BoxWithConstraints(modifier.fillMaxSize()) {
        if (winSizeOf(maxWidth).canSplit()) {
            SplitBoards(
                twoPane = true,
                modifier = Modifier.fillMaxSize().boardFrameViewport(),
                primary = {
                    ProfileMainBoard(
                        sub = sub, wiring = wiring, config = config, setConfig = { setConfig(it) },
                        onOpen = { sub = it }, onBack = { sub = null },
                    )
                },
                secondary = {
                    ProfileOverviewBoard(
                        wiring = wiring, config = config,
                        onRename = { setConfig(JSONObject().put("accountName", it)) },
                    )
                },
            )
        } else {
            Surface(
                modifier = Modifier.fillMaxSize().padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 12.dp),
                shape = RoundedCornerShape(BoardLayout.Shape),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                // 窄窗：同一份主框内容（手机窄屏同序竖排；二级页整框替换）
                ProfileMainBoard(
                    sub = sub, wiring = wiring, config = config, setConfig = { setConfig(it) },
                    onOpen = { sub = it }, onBack = { sub = null },
                )
            }
        }
    }
}

/** 桌面壳版本（与 build.gradle.kts 的 packageVersion 同值，改一处同步另一处）。 */
private const val DESKTOP_VERSION = "1.0.0（Compose 桌面壳）"

/** 二级页清单（与手机端 `ProfileSub` 同名同序；[ProfilePane] 的参数要暴露它，故 public）。 */
enum class ProfileSub(val title: String) {
    Appearance("外观"), TimeZone("时区"), MoreSettings("更多设置"), AppLock("应用锁"),
    Backup("备份与恢复"), Permissions("系统权限"), Guide("使用指引"),
    Model("模型与智能体"), ToolsHub("工具与扩展"), ChartDefaults("图表默认设置"),
    PhoneUseRegion("手机操控区域"), Automation("自动化任务"), Import("导入"),
    FileLibrary("文件库"), Memory("记忆库"),
    Usage("使用统计"), DataCenter("数据中心"), Achieve("成就墙"), Weekly("周小结"), Trash("回收站"),
}

/** 一条入口（图标/文案/去向与手机端三份清单同源同序）。 */
private class Entry(val icon: ImageVector, val label: String, val sub: ProfileSub)

private val BASIC_ENTRIES = listOf(
    Entry(Icons.Rounded.Palette, "外观", ProfileSub.Appearance),
    Entry(Icons.Rounded.Public, "时区", ProfileSub.TimeZone),
    Entry(Icons.Rounded.Tune, "更多设置", ProfileSub.MoreSettings),
    Entry(Icons.Rounded.Lock, "应用锁", ProfileSub.AppLock),
    Entry(Icons.Rounded.Save, "备份与恢复", ProfileSub.Backup),
    Entry(Icons.Rounded.Security, "系统权限", ProfileSub.Permissions),
    Entry(Icons.Rounded.Save, "使用指引", ProfileSub.Guide),
)

private val AGENT_ENTRIES = listOf(
    Entry(Icons.Rounded.Settings, "模型与智能体", ProfileSub.Model),
    Entry(Icons.Rounded.Extension, "工具与扩展", ProfileSub.ToolsHub),
    Entry(Icons.Rounded.BarChart, "图表默认设置", ProfileSub.ChartDefaults),
    Entry(Icons.Rounded.CropFree, "手机操控区域", ProfileSub.PhoneUseRegion),
    Entry(Icons.Rounded.Sensors, "自动化任务", ProfileSub.Automation),
    Entry(Icons.Rounded.Upload, "导入", ProfileSub.Import),
    Entry(Icons.Rounded.InsertDriveFile, "文件库", ProfileSub.FileLibrary),
    Entry(Icons.Rounded.SmartToy, "记忆库", ProfileSub.Memory),
)

private val STATS_ENTRIES = listOf(
    Entry(Icons.Rounded.ShowChart, "使用统计", ProfileSub.Usage),
    Entry(Icons.Rounded.BarChart, "数据中心", ProfileSub.DataCenter),
    Entry(Icons.Rounded.EmojiEvents, "成就墙", ProfileSub.Achieve),
    Entry(Icons.Rounded.Timer, "周小结", ProfileSub.Weekly),
    Entry(Icons.Rounded.Archive, "回收站", ProfileSub.Trash),
)

/** 左板（主框）：列表 或 二级页（互斥，同一份内容宽窄窗共用）。 */
@Composable
private fun ProfileMainBoard(
    sub: ProfileSub?,
    wiring: ShellWiring,
    config: JSONObject,
    setConfig: (JSONObject) -> Unit,
    onOpen: (ProfileSub) -> Unit,
    onBack: () -> Unit,
) {
    // 子页钻入动画（2026-12-19 夜 phone-c）：进二级页从右滑入、返回反向——
    // 与手机「纸条钻入」同语义的桌面轻量版（桌面没接 NavHost 栈，用 AnimatedContent 同口径）。
    // 方向在组合期算好（transitionSpec 不是 @Composable）；用 rememberUpdatedState 防
    // 「上一帧还停在入口列表、下一帧 sub 已变」时方向取反。
    // 「返回」语义由子页自己的返回钮触发（点入口永远是进）——方向按目标定：
    // 进二级页 = 从右滑入（forward）；二级页回入口 = 反向（slideIn 走 -1/3 让位）。
    AnimatedContent(
        targetState = sub,
        transitionSpec = {
            app.ui.common.subPageTransitionSpec(targetState != null)
        },
        label = "profile-sub-push",
        modifier = Modifier.fillMaxSize(),
    ) { cur ->
        Column(Modifier.fillMaxSize()) {
            if (cur != null) {
                ProfileSubPage(sub = cur, onBack = onBack, onOpen = onOpen, wiring = wiring, config = config, setConfig = setConfig)
            } else {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    BoardHeader(title = "我的")
                    BoardSectionTitle("基础设置")
                    BoardEntryList(BASIC_ENTRIES, onOpen)
                    BoardDivider()
                    BoardSectionTitle("Agent 能力")
                    BoardEntryList(AGENT_ENTRIES, onOpen)
                    // 数据与统计的入口 + 关于（版本/本机数据）归左板；右板只留账号 + 数据可视化
                    BoardDivider()
                    BoardSectionTitle("数据与统计")
                    BoardEntryList(STATS_ENTRIES, onOpen)
                    BoardDivider()
                    ProfileAboutSection()
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }
}

/** 扁平行 + 行间细线（板内不套浮起 Card；层次靠分组标题 + 细线）。 */
@Composable
private fun BoardEntryList(entries: List<Entry>, onOpen: (ProfileSub) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        entries.forEachIndexed { i, e ->
            if (i > 0) BoardRowDivider()
            SettingRow(e.icon, e.label) { onOpen(e.sub) }
        }
    }
}

/** 设置行（整个「我的」体系所有二级页的入口）。 */
@Composable
private fun SettingRow(icon: ImageVector, label: String, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .pressScale()
            // 圆角水波：裸 Row 没有圆角底，clickable 的 indication 会画成整块直角矩形
            .clip(ShapeTokens.listRow)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 13.dp),
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 二级页：板头带返回；内容按去向分发（全页唯一一份分发口）。 */
@Composable
private fun ProfileSubPage(
    sub: ProfileSub,
    onBack: () -> Unit,
    onOpen: (ProfileSub) -> Unit,
    wiring: ShellWiring,
    config: JSONObject,
    setConfig: (JSONObject) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var confirmEmpty by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        // 「清空回收站」挂在公共板头上（手机 TrashScreen 的 topBar actions 同位）；
        // 确认态留在这里，子页只管列表与恢复/彻底删除。
        val trashActions: (@Composable () -> Unit)? = if (sub == ProfileSub.Trash) {
            {
                TextButton(onClick = { confirmEmpty = true }) {
                    Text("清空", color = MaterialTheme.colorScheme.error)
                }
            }
        } else null
        // 文件库页面自带板头（含路径副标题/返回/新建粘贴）——外层不再叠 BoardSubHeader，
        // 否则「我的 → 文件库」双板头（第十批挂账；第十二批随写面一起修）
        if (sub != ProfileSub.FileLibrary) {
            BoardSubHeader(
                title = sub.title,
                backIcon = Icons.AutoMirrored.Rounded.ArrowBack,
                onBack = onBack,
                actions = trashActions,
            )
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (sub) {
                ProfileSub.Appearance -> SubScroll { AppearanceSettings() }
                ProfileSub.TimeZone -> SubScroll { TimeZoneSettings() }
                ProfileSub.MoreSettings -> SubScroll { MoreSettings(wiring, config, setConfig) }
                ProfileSub.AppLock -> SubScroll { AppLockSettings(config, setConfig) }
                ProfileSub.ChartDefaults -> SubScroll { ChartDefaultsPane(wiring) }
                ProfileSub.Backup -> SubScroll { BackupSettings(wiring) }
                ProfileSub.Permissions -> SubScroll { PermissionsNote(onOpen) }
                ProfileSub.Guide -> SubScroll { GuideBody() }
                ProfileSub.Model -> AgentsPane(wiring, Modifier.fillMaxSize())
                ProfileSub.ToolsHub -> InfoHubPane(wiring, Modifier.fillMaxSize())
                ProfileSub.Automation, ProfileSub.Import -> AutomationsPane(wiring, Modifier.fillMaxSize())
                ProfileSub.FileLibrary -> FilesPane(wiring, Modifier.fillMaxSize(), onBack = onBack)
                ProfileSub.Memory -> MemoriesPane(wiring, Modifier.fillMaxSize())
                // 回收站：删除确认文案一直承诺「可去回收站恢复」，此前却没这个页（第十批补）
                ProfileSub.Trash -> TrashPane(store = wiring.store)
                // 使用统计 / 数据中心 / 周小结（第十八批补齐真页；成就墙无 XP 集合仍挂账）
                ProfileSub.Usage -> app.ui.hub.UsageStatsPane(wiring, Modifier.fillMaxSize())
                ProfileSub.DataCenter -> DataCenterPane(wiring, Modifier.fillMaxSize())
                ProfileSub.Weekly -> WeeklyPane(wiring, Modifier.fillMaxSize())
                else -> SubScroll { PendingNote(sub.title) }
            }
        }
        // 清空 = 不可逆，二次确认（手机 ConfirmDialog 同文案）
        if (confirmEmpty) {
            AlertDialog(
                onDismissRequest = { confirmEmpty = false },
                modifier = Modifier.motionEnter(),
                title = { Text("清空回收站") },
                text = { Text("将彻底删除回收站中所有项目，不可恢复。") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmEmpty = false
                        scope.launch {
                            listOf("schedules", "todos", "notes").forEach { wiring.store.emptyTrash(it) }
                        }
                    }) { Text("清空", color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = { TextButton(onClick = { confirmEmpty = false }) { Text("取消") } },
            )
        }
    }
}

/** 二级页滚动体（统一内缩 16）。 */
@Composable
private fun SubScroll(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = BoardLayout.Padding, vertical = 8.dp),
        content = content,
    )
}

/** 桌面版还没接的二级页：如实说，不装可用。 */
@Composable
private fun PendingNote(title: String) {
    PaneEmptyBlock("桌面版尚未接入「$title」（手机端有）。")
}

/** 外观：明暗 + 拼色方案（与手机外观页同四套方案、同「跟随系统」语义）。 */
@Composable
private fun AppearanceSettings() {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        GroupTitle("明暗")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(0 to "跟随系统", 1 to "浅色", 2 to "深色").forEach { (k, label) ->
                AppFilterChip(
                    selected = ThemePrefs.mode.intValue == k,
                    onClick = { ThemePrefs.setMode(k) },
                    label = label,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        GroupTitle("配色（与手机外观页同四套）")
        val dark = isSystemInDarkTheme()
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            FIXED_STYLE_LABELS.forEachIndexed { i, label ->
                val selected = ThemePrefs.variant.intValue == i
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier
                            .size(40.dp)
                            .pressScale()
                            .clip(CircleShape)
                            .background(fixedStyleTriad(i, dark)[0])
                            .then(
                                if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, CircleShape)
                                else Modifier
                            )
                            .clickable { ThemePrefs.setVariant(i) },
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        label, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Text(
            "字体：拉丁/数字用 Google Sans Flex（与手机同文件），中文走系统字体。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 时区：桌面跟随系统，没有独立时区设置（如实说明）。 */
@Composable
private fun TimeZoneSettings() {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        InfoRow("当前时区", java.time.ZoneId.systemDefault().id)
        Text(
            "桌面版跟随系统时区（手机端可在这里单独选时区）。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 更多设置：桌面版的权限档 / 思考档 / 记忆注入 / 悬浮胶囊 / 同步自启 / 笔记语义检索——
 * 都是 config.json 或 kv 里的真字段（门：ProfilePaneGuardTest）。
 */
@Composable
private fun MoreSettings(wiring: app.ai.ShellWiring, config: JSONObject, setConfig: (JSONObject) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        GroupTitle("权限档（写操作怎么过）")
        val mode = config.optString("permMode", "confirm")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("ro" to "只读", "confirm" to "询问", "auto" to "自动", "full" to "全量").forEach { (k, label) ->
                AppFilterChip(
                    selected = mode == k,
                    onClick = { setConfig(JSONObject().put("permMode", k)) },
                    label = label,
                )
            }
        }
        GearSwitch(
            label = "记忆注入",
            desc = "系统提示词前带一条召回提示",
            on = config.optBoolean("memInject", true),
            onToggle = { setConfig(JSONObject().put("memInject", it)) },
        )
        Spacer(Modifier.height(8.dp))
        GroupTitle("思考档（推理过程显示）")
        val think = config.optString("thinkMode", "adaptive")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("adaptive" to "自适应", "on" to "常显", "off" to "隐藏").forEach { (k, label) ->
                AppFilterChip(
                    selected = think == k,
                    onClick = { setConfig(JSONObject().put("thinkMode", k)) },
                    label = label,
                )
            }
        }
        GearSwitch(
            label = "悬浮胶囊",
            desc = "专注计时的置顶小窗",
            on = app.ui.focus.FocusCapsule.visible,
            onToggle = { app.ui.focus.FocusCapsule.visible = it },
        )
        GearSwitch(
            label = "随启动拉起 Syncthing 内核",
            // Compose 壳 v1 未带同步引擎，这个键现在只有旧 Electron 版消费（config.json 同源）
            desc = "写入共享配置（旧桌面版消费）；Compose 壳的同步中心随下一版一起接入",
            on = config.optBoolean("syncAutoStart", true),
            onToggle = { setConfig(JSONObject().put("syncAutoStart", it)) },
        )
        Spacer(Modifier.height(8.dp))
        KbSemanticSection(wiring)
        Spacer(Modifier.height(8.dp))
        // 模型槽（第十五批「模型都没法选择」修复）：对齐 Electron provider/config 契约的可编辑面——
        // mainModel / mainKey / mainBaseUrl 直接落 config.json，保存即重建双槽（不重启）。
        GroupTitle("模型槽（对话用的主模型）")
        var modelText by remember(config) { mutableStateOf(config.optString("mainModel")) }
        var keyText by remember(config) { mutableStateOf(config.optString("mainKey")) }
        var baseText by remember(config) { mutableStateOf(config.optString("mainBaseUrl")) }
        OutlinedTextField(
            value = modelText,
            onValueChange = { modelText = it },
            label = { Text("主槽模型") },
            placeholder = { Text("mimo-v2.6-flash") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = keyText,
            onValueChange = { keyText = it },
            label = { Text("主槽 API Key") },
            placeholder = { Text("仅存本机 config.json") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = baseText,
            onValueChange = { baseText = it },
            label = { Text("主槽地址（留空 = 官方端点）") },
            placeholder = { Text("https://api.xiaomimimo.com/v1") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = {
                setConfig(
                    JSONObject()
                        .put("mainModel", modelText.trim())
                        .put("mainKey", keyText.trim())
                        .put("mainBaseUrl", baseText.trim()),
                )
            }) { Text("保存模型槽") }
            TextButton(onClick = {
                modelText = config.optString("mainModel")
                keyText = config.optString("mainKey")
                baseText = config.optString("mainBaseUrl")
            }) { Text("还原") }
        }
        Text(
            "保存后下一轮对话即生效（重建主槽）；模型清单可在对话输入卡「桌面助手 · 模型」行点开，自动从远端 /models 拉取。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 备份与恢复（第二十二批，手机 `ExportImportScreen` 同语义）：导出 = `JsonStore.exportDump()`
 * 落一个 JSON 文件；导入 = 读 JSON 走 `JsonStore.mergeDump()`（id 优先 → 自然键兜底 → 新者胜，
 * **不是覆盖**——手机文案「已覆盖本地数据」指逐条合并，桌面文案如实写「逐条合并（新者胜）」）。
 * 文件选择用 AWT FileDialog（附件选择同款），存取都在 Dispatchers.IO。
 */
@Composable
private fun BackupSettings(wiring: app.ai.ShellWiring) {
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        InfoRow("数据目录", DesktopPaths.dataDir().absolutePath)
        InfoRow("配置文件", File(DesktopPaths.appRoot(), "config.json").absolutePath)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = !busy,
                onClick = {
                    val fd = java.awt.FileDialog(null as java.awt.Frame?, "导出备份", java.awt.FileDialog.SAVE)
                    fd.setFile("planability-desktop-backup.json")
                    fd.isVisible = true
                    val name = fd.file ?: return@Button
                    val target = File(fd.directory ?: "", name)
                    scope.launch {
                        busy = true
                        status = "正在导出…"
                        runCatching {
                            withContext(Dispatchers.IO) {
                                val json = wiring.store.exportDump()
                                target.writeText(json.toString(2), Charsets.UTF_8)
                            }
                        }.onSuccess { status = "导出完成 ✓（${target.name}）" }
                            .onFailure { status = "导出失败：${it.message}" }
                        busy = false
                    }
                },
            ) { Text("导出备份") }
            Button(
                enabled = !busy,
                onClick = {
                    val fd = java.awt.FileDialog(null as java.awt.Frame?, "导入备份", java.awt.FileDialog.LOAD)
                    fd.isVisible = true
                    val name = fd.file ?: return@Button
                    val src = File(fd.directory ?: "", name)
                    scope.launch {
                        busy = true
                        status = "正在导入…"
                        runCatching {
                            val n = withContext(Dispatchers.IO) {
                                wiring.store.mergeDump(JSONObject(src.readText(Charsets.UTF_8)))
                            }
                            n
                        }.onSuccess { status = "导入完成 ✓（合并 $it 条）" }
                            .onFailure { status = "导入失败：${it.message}" }
                        busy = false
                    }
                },
            ) { Text("导入备份") }
        }
        status?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(
            "导出 = 全部集合成一个 JSON（与手机 phone-dump 同契约）；导入 = 逐条合并（新者胜，本地与备份都保留）。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 系统权限：桌面没有运行时权限申请这一层；AI 写操作的权限档在「更多设置」。 */
@Composable
private fun PermissionsNote(onOpen: (ProfileSub) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PaneEmptyBlock("桌面版没有系统权限申请；AI 写操作的权限档在「更多设置」。")
        TextButton(onClick = { onOpen(ProfileSub.MoreSettings) }) { Text("去「更多设置」调权限档") }
    }
}

/**
 * 应用锁（第二十二批，手机 AppLockSettingsScreen 桌面直译）：PIN 落 config.json
 * `lockEnabled`/`lockPin`（与手机 KV lock.* 语义同源；config 是桌面设置的既有真源，
 * merge-patch 写与 permMode 同一条路径）。启动时在 MainPage 外层套 AppLockGate。
 * 生物识别是 Android 独有——桌面没有这一层，不摆假开关。
 */
@Composable
private fun AppLockSettings(config: JSONObject, setConfig: (JSONObject) -> Unit) {
    var pin by remember { mutableStateOf("") }
    val enabled = config.optBoolean("lockEnabled", false)
    val savedPin = config.optString("lockPin", "")
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        GearSwitch(
            label = "启用应用锁（启动时输入 PIN）",
            desc = if (enabled) "已开启" else "关闭状态",
            on = enabled,
            onToggle = { on ->
                if (on && savedPin.isEmpty()) {
                    // 还没设 PIN：先让它显示提示，不落 true
                    setConfig(JSONObject().put("lockEnabled", false))
                } else {
                    setConfig(JSONObject().put("lockEnabled", on))
                }
            },
        )
        OutlinedTextField(
            value = pin,
            onValueChange = { pin = it.filter { c -> c.isDigit() }.take(6) },
            label = { Text(if (savedPin.isEmpty()) "设置 PIN（4-6 位数字）" else "修改 PIN") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.width(240.dp),
        )
        TextButton(
            enabled = pin.length >= 4,
            onClick = {
                // 手机同语义：保存 PIN 即开启锁
                setConfig(JSONObject().put("lockPin", pin).put("lockEnabled", true))
                pin = ""
            },
        ) { Text("保存 PIN 并开启") }
        Text(
            "PIN 存在本机 config.json（明文目录锁不住拿到机器的人——与手机「Keystore 密钥随卸载销毁」同级别的本机防护）。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 图表默认设置（第二十二批，手机 ChartDefaultsDialog 桌面直译）：六项写 kv `chart.*`
 * （与手机 SettingsRepo 逐键同名），消费面是共用柱状图 BarChart7——订阅 kv 变更热更新，
 * 改完设置回到统计页即刻生效。「显示图例」对应饼图/圆环（手机语义），桌面没有这类图，不摆。
 */
@Composable
private fun ChartDefaultsPane(wiring: app.ai.ShellWiring) {
    val store = wiring.store
    var d by remember { mutableStateOf(app.ui.common.ChartDefaults.fromKv(store::kvGet)) }
    fun commit(next: app.ui.common.ChartDefaults) {
        next.saveTo(store::kvPut, d)
        d = next
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            "这里改的是所有图表的默认值（近 7 天柱状图等）；改完立即生效。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        GearSwitch(
            label = "显示数值标注",
            desc = "在柱顶标出具体数值",
            on = d.showValues,
        ) { commit(d.copy(showValues = it)) }
        GearSwitch(
            label = "显示趋势线",
            desc = "柱状图叠加最小二乘趋势线",
            on = d.showTrend,
        ) { commit(d.copy(showTrend = it)) }
        GearSwitch(
            label = "显示网格",
            desc = "图表上的水平辅助网格线",
            on = d.showGrid,
        ) { commit(d.copy(showGrid = it)) }
        GearSwitch(
            label = "显示类目名",
            desc = "X 轴下方的类别文字",
            on = d.showLabels,
        ) { commit(d.copy(showLabels = it)) }
        GroupTitle("配色")
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            (0 until 5).forEach { i ->
                AppFilterChip(
                    selected = d.palette == i,
                    onClick = { commit(d.copy(palette = i)) },
                    label = "配${i + 1}",
                )
            }
        }
        GroupTitle("高度")
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(0 to "默认", 200 to "高", 280 to "更高").forEach { (v, label) ->
                AppFilterChip(
                    selected = d.heightDp == v,
                    onClick = { commit(d.copy(heightDp = v)) },
                    label = label,
                )
            }
        }
        Text(
            "手机端的「显示图例」对应饼图/圆环图——桌面暂无这类图，故不摆该开关。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 使用指引：桌面壳真实可用的东西。 */
@Composable
private fun GuideBody() {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (line in listOf(
            "Ctrl+Shift+F9 唤起主窗，Ctrl+Shift+F10 唤起胶囊（抢不到热键时走托盘菜单）。",
            "关闭主窗不退出：程序常驻托盘，退出走托盘菜单。",
            "信息页是工作台：左边对话，右边项目、会话与功能入口。",
            "写操作默认「询问」后才执行；权限档在「我的 → 更多设置」。",
        )) {
            Text(line, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** 右板（副框）：概览——账号 + 数据可视化（未选中时不许空）。 */
@Composable
private fun ProfileOverviewBoard(wiring: ShellWiring, config: JSONObject, onRename: (String) -> Unit) {
    var doneTodos by remember { mutableIntStateOf(0) }
    var schedules by remember { mutableIntStateOf(0) }
    var notes by remember { mutableIntStateOf(0) }
    val ledger = remember { FocusLedger(DesktopPaths.dataDir()) }
    LaunchedEffect(Unit) {
        fun reload() {
            doneTodos = wiring.store.live("todos").count { it.optString("status") == "done" }
            schedules = wiring.store.live("schedules").size
            notes = wiring.store.live("notes").size
        }
        reload()
        wiring.store.observe.collect { reload() }
    }
    val name = config.optString("accountName").ifBlank { "我" }
    var showRename by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        BoardHeader(title = "概览", subtitle = "账号与本机数据")

        // 账号：板内扁平行（点它改昵称），不是浮卡
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .pressScale()
                .clip(ShapeTokens.listRow)
                .clickable { showRename = true }
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            AccountIdentity(name, Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        BoardDivider()
        // 标题与圆角矩形内缩 BoardLayout.Padding：否则贴到板框圆角边缘
        Column(Modifier.fillMaxWidth().padding(horizontal = BoardLayout.Padding)) {
            PaneTitleRow("数据一览")
            PaneStatRow(
                listOf(
                    "$doneTodos" to "待办完成",
                    "$schedules" to "日程",
                    "$notes" to "笔记",
                    formatMinutes(ledger.totalMinutes()) to "专注",
                )
            )
            Spacer(Modifier.height(16.dp))
            PaneTitleRow("近 7 天专注")
            PaneContentBlock { ProfileWeekBars(ledger.week()) }
            Spacer(Modifier.height(16.dp))
        }
    }

    if (showRename) {
        var draft by remember { mutableStateOf(name) }
        AlertDialog(modifier = Modifier.motionEnter(),
            onDismissRequest = { showRename = false },
            title = { Text("昵称") },
            text = { OutlinedTextField(value = draft, onValueChange = { draft = it }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = { onRename(draft.trim()); showRename = false }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { showRename = false }) { Text("取消") } },
        )
    }
}

/** 账号标识：头像 + 昵称 + 说明（与手机同款：小面积主色容器头像，其余中性）。 */
@Composable
private fun AccountIdentity(name: String, modifier: Modifier = Modifier) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(52.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
        ) {
            Text(
                name.take(1), color = MaterialTheme.colorScheme.onPrimaryContainer,
                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                name, style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                "本地账号 · 纯离线",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 「关于」段（版本号 + 本机数据占用）；库大小后台线程读，不在重组里做文件 IO。 */
@Composable
private fun ProfileAboutSection() {
    var dataBytes by remember { mutableStateOf(0L) }
    LaunchedEffect(Unit) {
        dataBytes = withContext(Dispatchers.IO) { dirSize(DesktopPaths.dataDir()) }
    }
    BoardSectionTitle("关于")
    InfoRow("版本", DESKTOP_VERSION)
    BoardRowDivider()
    InfoRow("本机数据", formatBytes(dataBytes))
}

/** 近 7 天专注柱（与手机 ProfileWeekBars 同形：底轨 + 主色柱 + 日期标签）。 */
@Composable
private fun ProfileWeekBars(week: List<Triple<Int, String, Int>>) {
    val barColor = MaterialTheme.colorScheme.primary
    val trackColor = MaterialTheme.colorScheme.surfaceVariant
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val maxV = week.maxOfOrNull { it.third }?.coerceAtLeast(1) ?: 1
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(
            Modifier.fillMaxWidth().height(72.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            week.forEach { (_, _, v) ->
                Box(Modifier.weight(1f).fillMaxSize()) {
                    // 底轨（让 0 值的天也有存在感，不整列消失）
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(trackColor),
                    )
                    if (v > 0) {
                        val frac = v.toFloat() / maxV
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .fillMaxHeight(frac.coerceIn(0.06f, 1f))
                                .clip(RoundedCornerShape(4.dp))
                                .background(barColor),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            week.forEach { (_, label, _) ->
                Text(
                    label,
                    style = MaterialTheme.typography.labelSmall,
                    color = labelColor,
                    modifier = Modifier.weight(1f),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** 板内的「标签 — 值」信息行（不可点）。 */
@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun readConfig(f: File): JSONObject = runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrDefault(JSONObject())

private fun dirSize(dir: File): Long =
    dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

/** 字节数 → 人类可读。0 / 读不到时给「—」（不留「0 KB」这种看起来像坏了的字样）。 */
private fun formatBytes(bytes: Long): String = when {
    bytes <= 0L -> "—"
    bytes < 1024L * 1024L -> "${bytes / 1024L} KB"
    else -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
}

/** 与手机 `ui/common/Ui.kt formatMinutes` 同口径。 */
private fun formatMinutes(minutes: Int): String = when {
    minutes >= 60 -> "${minutes / 60} 小时 ${minutes % 60} 分钟"
    else -> "$minutes 分钟"
}

/**
 * 知识库段三态（门：KbPanelStateTest）：kv kb.model 没选=off（关闭态）；
 * 选了但模型文件未达标=download（给下载按钮）；达标=active（只报状态）。
 * 「没选但 ready=true」仍判 off——脏 kv 值不许把界面带进有下载按钮的态。
 */
internal fun kbPanelState(selectedId: String?, ready: Boolean): String =
    if (selectedId == null) "off" else if (!ready) "download" else "active"

/**
 * 笔记语义检索段（接 pc-a P5 账）：kb_ask 语义路选模型写 kv `kb.model`
 * （经 b26a7922 KV 事件通道；SemanticKb 每次现读，切换不用重启）。
 * 三态走纯函数 kbPanelState：关闭 / 选中未下载（给「下载模型」按钮，
 * ModelStore.download 带 onLabel 进度）/ 已就绪（statusNote 报已索引 n/m）。
 * 状态行一律 SemanticKb.statusNote——诚实口径（未启用/未下载按字面）与 kb_ask 头同源。
 */
@Composable
private fun KbSemanticSection(wiring: app.ai.ShellWiring) {
    val ms = wiring.kbModels
    val kb = wiring.semanticKb
    if (ms == null || kb == null) {
        // 壳层没接语义路（单测构造/降级路径）：如实说，不装可用
        Text(
            "语义路未接线（内核未启用 kb 模块）",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    val scope = rememberCoroutineScope()
    // kv/文件状态非快照态：tick 手动 bump 触发重读（select/download 完成后）
    var tick by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var label by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }
    val selectedId = remember(tick) { ms.selectedId() }
    val model = remember(tick, selectedId) { selectedId?.let { EmbeddingModels.byId(it) } }
    val ready = remember(tick, model) { model != null && ms.isReady(model) }
    val note = remember(tick, selectedId, ready, busy) {
        kb.statusNote(wiring.store.live("notes").map { NoteRec.of(it) })
    }
    val state = kbPanelState(selectedId, ready)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        GroupTitle("笔记语义检索（kb_ask）")
        Text(
            "给知识库检索加一路本地向量召回（不占显卡，与手机同模型同向量空间）。模型只在下载时用网络。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppFilterChip(
                selected = state == "off",
                onClick = { ms.select(null); busy = false; err = null; tick++ },
                label = "关闭",
            )
            EmbeddingModels.ALL.forEach { m ->
                AppFilterChip(
                    selected = selectedId?.equals(m.id, ignoreCase = true) == true,
                    onClick = { ms.select(m); busy = false; err = null; tick++ },
                    label = if (m.id == "bge-small-zh") "中文轻量" else if (m.id == "bge-small-en") "英文轻量" else m.id,
                )
            }
        }
        Text(note, style = MaterialTheme.typography.bodyMedium)
        if (state == "download" && model != null) {
            if (busy) {
                Text(label.ifBlank { "准备下载…" }, style = MaterialTheme.typography.bodySmall)
            } else {
                Button(onClick = {
                    busy = true; err = null
                    scope.launch(Dispatchers.IO) {
                        val r = runCatching { ms.download(model) { l -> label = l } }
                        withContext(Dispatchers.Main) {
                            busy = false
                            r.exceptionOrNull()?.let { err = "下载失败：${it.message ?: it.javaClass.simpleName}" }
                            tick++
                        }
                    }
                }) { Text("下载模型（约 ${model.approxMb}MB）") }
            }
        }
        err?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun GroupTitle(text: String) {
    Text(
        text, style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(bottom = 4.dp),
    )
}

@Composable
private fun GearSwitch(label: String, desc: String, on: Boolean, onToggle: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(
                desc, style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = on, onCheckedChange = onToggle)
    }
}
