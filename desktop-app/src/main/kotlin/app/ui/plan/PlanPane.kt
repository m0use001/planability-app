package app.ui.plan

import app.ui.common.motionEnter

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AccessTime
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDialog
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ui.LocalThemeDark
import app.ui.common.AppButtonGroup
import app.ui.common.AppFilterChip
import app.ui.common.AppIconFilterChip
import app.ui.common.BoardDivider
import app.ui.common.BoardHeader
import app.ui.common.BoardLayout
import app.ui.common.BoardRowDivider
import app.ui.common.BoardSectionTitle
import app.ui.common.BoardSubHeader
import app.ui.common.PaneChip
import app.ui.common.PaneEmptyBlock
import app.ui.common.PaneSectionBlock
import app.ui.common.PaneStatRow
import app.ui.common.MediumFab
import app.ui.common.SplitBoards
import app.ui.common.canSplit
import app.ui.common.editorContentEnter
import app.ui.common.pressScale
import app.ui.common.wobbleOn
import app.ui.common.WinSize
import app.ui.common.boardFrameViewport
import app.ui.common.winSizeOf
import app.ui.home.parseHm
import app.ui.home.parseLooseDate
import app.ui.theme.SeedColors
import io.github.m0use001.planability.desktop.core.store.JsonStore
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.roundToInt

/**
 * P2 计划页 —— 桌面版主从两板（手机端 ui/plan/PlanScreen.kt + PlanWidePane.kt 对齐）。
 *
 * ## 范围（按桌面数据真源收窄，不是偷工）
 * 手机端计划页还有打卡账本、监督统计、重复系列明细、紧急·重要筛选——这些在
 * Electron 数据层没有对应物（schedules/todos 无 repeat/checkin/supervision 字段），
 * 桌面版不做；做的是**与数据真源等宽**的语义：
 * - 两段（日程/待办）+ 范围筛选（全部/今天/本周）+ 待办状态筛选；
 * - 宽屏主从两板：右板未选中 = 「今天」概览（对齐 PlanTodayPane v72 的「填宽屏的空」）；
 *   选中 = 就地编辑器（对齐手机 v62 宽屏 selected 模式，不再盖一层 Dialog）；
 * - 窄窗回退单列（`winSizeOf().canSplit()`，Expanded≥840 才分栏）。
 *
 * ## 字段契约（Electron 库直读，与 TimelineGrid 同一形状）
 * - schedules：`startIso`/`endIso`（`yyyy-M-dTHH:mm[:ss]`）+ `title`/`note`；
 * - todos：`date`（`yyyy-M-d`）+ `time`（`HH:mm`）+ `status`（open/done）+ `title`。
 * 日程编辑保存 = 重组 startIso/endIso；解析复用 [parseLooseDate]/[parseHm]（唯一裁决处）。
 */
@Composable
fun PlanPane(store: JsonStore, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()

    var schedules by remember { mutableStateOf(listOf<JSONObject>()) }
    var todos by remember { mutableStateOf(listOf<JSONObject>()) }
    LaunchedEffect(Unit) {
        fun reload() {
            schedules = store.live("schedules")
            todos = store.live("todos")
        }
        reload()
        store.observe.collect { reload() }
    }

    // 段位与筛选（手机端同名语义：0 日程 1 待办；range all/today/week；待办状态 active/all）
    var segment by remember { mutableIntStateOf(0) }
    var range by remember { mutableStateOf("all") }
    var statusFilter by remember { mutableStateOf("active") }

    // 选中态（宽屏就地编辑；kind = "schedule"/"todo"/""）
    // 出图钩子（tabletshot，第八批）：1=schedule / todo=待办，初值式直开编辑器
    // （无头 ImageComposeScene 的 AnimatedContent 弹簧时钟不推进，导航式钩子无效）。
    val shotEditor = System.getenv("TABLETSHOT_OPEN_EDITOR")
    var selectedKind by remember {
        mutableStateOf(if (shotEditor == "1") "schedule" else if (shotEditor == "todo") "todo" else "")
    }
    var selectedId by remember {
        mutableStateOf(
            if (shotEditor == "1" || shotEditor == "todo") runCatching {
                store.live(if (shotEditor == "todo") "todos" else "schedules")
                    .firstOrNull()?.optString("id") ?: ""
            }.getOrDefault("") else ""
        )
    }
    // 手机 ScheduleEditScreen 用 scheduleId==0 区分「新建/编辑」；桌面是先 upsert 再编辑，
    // 所以单独存一枚标志——决定板头标题（新建日程/编辑日程）与是否摆删除键。
    var editorNew by remember { mutableStateOf(false) }

    fun selectedRecord(): JSONObject? = when (selectedKind) {
        "schedule" -> schedules.firstOrNull { it.optString("id") == selectedId }
        "todo" -> todos.firstOrNull { it.optString("id") == selectedId }
        else -> null
    }

    val today = remember { LocalDate.now() }

    // 手机 v59 口径：「近 N 天」= 过去 N 天 + 未来 N 天（不是只往回看）
    fun daysFromToday(d: LocalDate?): Long? =
        d?.let { java.time.temporal.ChronoUnit.DAYS.between(today, it) }

    fun inRange(d: LocalDate?): Boolean = when (range) {
        "today" -> d == today
        "week" -> daysFromToday(d)?.let { kotlin.math.abs(it) <= 7 } == true
        "month" -> daysFromToday(d)?.let { kotlin.math.abs(it) <= 30 } == true
        else -> true
    }

    /** 日程状态档（手机：未开始 / 已过去 / 全部——日程没有归档与欠打卡，别硬凑）。 */
    fun scheduleMatches(e: JSONObject): Boolean {
        val d = parseLooseDate(e.optString("startIso").take(10)) ?: return statusFilter == "all"
        return when (statusFilter) {
            "active" -> !d.isBefore(today)
            "done" -> d.isBefore(today)
            else -> true
        }
    }

    /** 待办状态档（手机：进行中 / 已归档 / 过期 N / 全部；「已完成」口径叫已归档）。 */
    fun todoMatches(e: JSONObject): Boolean {
        val done = e.optString("status") == "done"
        val d = parseLooseDate(e.optString("date"))
        val overdue = !done && d != null && d.isBefore(today)
        return when (statusFilter) {
            "active" -> !done && !overdue
            "done" -> done
            "overdue" -> overdue
            else -> true
        }
    }

    val shownSchedules = schedules
        .mapNotNull { e ->
            val d = parseLooseDate(e.optString("startIso").take(10))
            if (inRange(d) && scheduleMatches(e)) e else null
        }
        .sortedBy { it.optString("startIso") }
    val shownTodos = todos
        .filter { todoMatches(it) }
        .mapNotNull { e ->
            val d = parseLooseDate(e.optString("date"))
            if (inRange(d)) e else null
        }
        .sortedWith(compareBy({ it.optString("date") }, { it.optString("time") }))
    // 过期角标：筛选 chip 上直接给个数，省得切过去数（手机同款）
    val overdueCount = todos.count {
        val d = parseLooseDate(it.optString("date"))
        it.optString("status") != "done" && d != null && d.isBefore(today)
    }

    fun openEditor(kind: String, id: String) { selectedKind = kind; selectedId = id; editorNew = false }
    fun closeEditor() { selectedKind = ""; selectedId = "" }

    fun newSchedule() {
        scope.launch {
            val rec = JSONObject()
                .put("title", "新日程")
                .put("startIso", "${today}T09:00:00")
                .put("endIso", "${today}T10:00:00")
            val saved = store.upsert("schedules", rec)
            openEditor("schedule", saved.optString("id"))
            editorNew = true
            segment = 0
        }
    }
    fun newTodo() {
        scope.launch {
            val saved = store.upsert(
                "todos",
                JSONObject().put("title", "新待办").put("date", today.toString()).put("time", "09:00")
            )
            openEditor("todo", saved.optString("id"))
            editorNew = true
            segment = 1
        }
    }

    // 分类管理整板（第二十四批 Top9：手机计划页 ⋮ 菜单同位入口；
    // TABLETSHOT_OPEN_CATEGORIES 初值式出图钩子）
    var showCategories by remember {
        mutableStateOf(System.getenv("TABLETSHOT_OPEN_CATEGORIES") == "1")
    }
    // 打卡面板整板（第二十五批 Top10；TABLETSHOT_OPEN_CHECKIN 初值式出图钩子）
    var showCheckin by remember {
        mutableStateOf(System.getenv("TABLETSHOT_OPEN_CHECKIN") == "1")
    }
    if (showCheckin) {
        CheckinPane(store = store, modifier = modifier, onBack = { showCheckin = false })
        return
    }
    if (showCategories) {
        CategoryPane(store = store, modifier = modifier, onBack = { showCategories = false })
        return
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        // 桌面无 LocalConfiguration，宽窄必须 BoxWithConstraints 实测（宽屏件铁律）
        val size = winSizeOf(maxWidth)
        if (size.canSplit()) {
            SplitBoards(
                twoPane = true,
                modifier = Modifier.fillMaxSize().boardFrameViewport(),
                primary = {
                    PlanListBoard(
                        segment = segment,
                        onSegment = { segment = it; closeEditor() },
                        range = range, onRange = { range = it },
                        statusFilter = statusFilter, onStatusFilter = { statusFilter = it },
                        overdueCount = overdueCount,
                        schedules = shownSchedules, todos = shownTodos,
                        selectedKind = selectedKind, selectedId = selectedId,
                        onOpen = ::openEditor,
                        onNewSchedule = ::newSchedule, onNewTodo = ::newTodo,
                        onOpenCategories = { showCategories = true },
                        onOpenCheckin = { showCheckin = true },
                    )
                },
                secondary = {
                    // 右板 概览⇄编辑器 切换走子页推入动画（手机宽屏 BoardDrill 钻入同构，第十四批）
                    AnimatedContent(
                        targetState = selectedId,
                        transitionSpec = { app.ui.common.subPageTransitionSpec(targetState.isNotBlank()) },
                        label = "plan-editor-push",
                        modifier = Modifier.fillMaxSize(),
                    ) { sel ->
                        val rec = if (sel.isBlank()) null else when (selectedKind) {
                            "todo" -> todos.firstOrNull { it.optString("id") == sel }
                            else -> schedules.firstOrNull { it.optString("id") == sel }
                        }
                        if (rec == null) {
                            TodayOverviewBoard(
                                schedules = schedules, todos = todos, today = today,
                                onOpen = ::openEditor,
                            )
                        } else {
                            PlanEditorBoard(
                                kind = selectedKind, rec = rec, isNew = editorNew,
                                placeOptions = store.live("categories").filter { it.optInt("kind") == 1 }
                                    .map { Triple(it.optString("name"), it.optDouble("lat", 0.0), it.optDouble("lng", 0.0)) },
                                onClose = ::closeEditor,
                                onDelete = {
                                    scope.launch {
                                        store.softDelete(if (selectedKind == "todo") "todos" else "schedules", selectedId)
                                        closeEditor()
                                    }
                                },
                                onSave = { kind, fields ->
                                    scope.launch {
                                        val out = JSONObject(rec.toString())
                                        if (kind == "schedule") {
                                            out.put("title", fields.title).put("note", fields.note)
                                                .put("startIso", "${fields.date}T${fields.start}:00")
                                                .put("endIso", "${fields.date}T${fields.end}:00")
                                        } else {
                                            out.put("title", fields.title).put("date", fields.date)
                                                .put("time", fields.time).put("status", fields.status)
                                        }
                                        // 重要度滑块动过才写（未设置档保留库里原值；手机 saveSchedule 同口径）
                                        if (fields.importance >= 0) {
                                            out.put("priority", PlanPriority.priorityOf(fields.importance))
                                        }
                                        // 第二十四批 Top9：地点/标签写回（dump 已同步的字段——
                                        // 空值 remove 清旧字段，坐标只在从已有地点选中时带出）
                                        if (fields.place.isNotBlank()) out.put("place", fields.place)
                                        else out.remove("place")
                                        if (fields.placeLat != 0.0 || fields.placeLng != 0.0) {
                                            out.put("lat", fields.placeLat).put("lng", fields.placeLng)
                                        } else {
                                            out.remove("lat"); out.remove("lng")
                                        }
                                        if (fields.labels.isNotBlank()) out.put("labels", fields.labels)
                                        else out.remove("labels")
                                        // 第二十六批：重复/提醒/百分比写回（日程 repeatRule 桌面不写=在手机改）
                                        out.put("remindMin", fields.remindMin)
                                        if (kind == "todo") {
                                            out.put("repeatType", fields.repeatType)
                                            if (fields.repeatType == "interval") {
                                                out.put("repeatInterval", fields.intervalDays)
                                            } else out.remove("repeatInterval")
                                            if (fields.repeatEnd > 0L) out.put("repeatEnd", fields.repeatEnd)
                                            else out.remove("repeatEnd")
                                            // 手机同语义：重复且无截止 = 常驻（permanent）
                                            if (fields.repeatType != "none" && fields.repeatEnd == 0L) {
                                                out.put("permanent", true)
                                            } else out.remove("permanent")
                                            if (fields.repeatType == "weekly") {
                                                // 简版每周=锚定日期的星期几（周几多选在手机）
                                                parseLooseDate(fields.date)?.let { d ->
                                                    out.put("repeatDays", d.dayOfWeek.value.toString())
                                                }
                                            } else out.remove("repeatDays")
                                            if (fields.percentOn) out.put("percentDone", fields.percentVal.coerceIn(0, 100))
                                            else out.put("percentDone", -1)
                                        }
                                        store.upsert(if (kind == "todo") "todos" else "schedules", out)
                                    }
                                },
                            )
                        }
                    }
                },
            )
        } else {
            // 窄窗单列：选中时编辑器顶到整板，返回回列表（板材质与宽屏同源；切换带动画）
            AnimatedContent(
                targetState = selectedId,
                transitionSpec = { app.ui.common.subPageTransitionSpec(targetState.isNotBlank()) },
                label = "plan-editor-push-narrow",
                modifier = Modifier.fillMaxSize(),
            ) { sel ->
                val rec = if (sel.isBlank()) null else when (selectedKind) {
                    "todo" -> todos.firstOrNull { it.optString("id") == sel }
                    else -> schedules.firstOrNull { it.optString("id") == sel }
                }
                if (rec == null) {
                    Surface(
                        modifier = Modifier.fillMaxSize().padding(start = 8.dp, end = 8.dp, top = 4.dp),
                        shape = RoundedCornerShape(BoardLayout.Shape),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        PlanListBoard(
                            segment = segment,
                            onSegment = { segment = it },
                            range = range, onRange = { range = it },
                            statusFilter = statusFilter, onStatusFilter = { statusFilter = it },
                            overdueCount = overdueCount,
                            schedules = shownSchedules, todos = shownTodos,
                            selectedKind = "", selectedId = "",
                            onOpen = ::openEditor,
                            onNewSchedule = ::newSchedule, onNewTodo = ::newTodo,
                        onOpenCategories = { showCategories = true },
                        onOpenCheckin = { showCheckin = true },
                        )
                    }
                } else {
                    Surface(
                        modifier = Modifier.fillMaxSize().padding(start = 8.dp, end = 8.dp, top = 4.dp),
                        shape = RoundedCornerShape(BoardLayout.Shape),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        PlanEditorBoard(
                            kind = selectedKind, rec = rec, isNew = editorNew,
                            placeOptions = store.live("categories").filter { it.optInt("kind") == 1 }
                                .map { Triple(it.optString("name"), it.optDouble("lat", 0.0), it.optDouble("lng", 0.0)) },
                            onClose = ::closeEditor,
                            onDelete = {
                                scope.launch {
                                    store.softDelete(if (selectedKind == "todo") "todos" else "schedules", selectedId)
                                    closeEditor()
                                }
                            },
                        ) { kind, fields ->
                            scope.launch {
                                val out = JSONObject(rec.toString())
                                if (kind == "schedule") {
                                    out.put("title", fields.title).put("note", fields.note)
                                        .put("startIso", "${fields.date}T${fields.start}:00")
                                        .put("endIso", "${fields.date}T${fields.end}:00")
                                } else {
                                    out.put("title", fields.title).put("date", fields.date)
                                        .put("time", fields.time).put("status", fields.status)
                                }
                                if (fields.importance >= 0) {
                                    out.put("priority", PlanPriority.priorityOf(fields.importance))
                                }
                                // 第二十四~二十六批：窄窗路与宽屏路同款写回
                                //（批24 replace_all 只匹配到宽屏一路——两路缩进不同，本路一直漏接，2026-12-22 补）
                                if (fields.place.isNotBlank()) out.put("place", fields.place)
                                else out.remove("place")
                                if (fields.placeLat != 0.0 || fields.placeLng != 0.0) {
                                    out.put("lat", fields.placeLat).put("lng", fields.placeLng)
                                } else {
                                    out.remove("lat"); out.remove("lng")
                                }
                                if (fields.labels.isNotBlank()) out.put("labels", fields.labels)
                                else out.remove("labels")
                                out.put("remindMin", fields.remindMin)
                                if (kind == "todo") {
                                    out.put("repeatType", fields.repeatType)
                                    if (fields.repeatType == "interval") {
                                        out.put("repeatInterval", fields.intervalDays)
                                    } else out.remove("repeatInterval")
                                    if (fields.repeatEnd > 0L) out.put("repeatEnd", fields.repeatEnd)
                                    else out.remove("repeatEnd")
                                    if (fields.repeatType != "none" && fields.repeatEnd == 0L) {
                                        out.put("permanent", true)
                                    } else out.remove("permanent")
                                    if (fields.repeatType == "weekly") {
                                        parseLooseDate(fields.date)?.let { d ->
                                            out.put("repeatDays", d.dayOfWeek.value.toString())
                                        }
                                    } else out.remove("repeatDays")
                                    if (fields.percentOn) out.put("percentDone", fields.percentVal.coerceIn(0, 100))
                                    else out.put("percentDone", -1)
                                }
                                store.upsert(if (kind == "todo") "todos" else "schedules", out)
                            }
                        }
                    }
                }
            }
        }
    }
}

// 别名防误用：窄窗分支不复用 wide pane 判定，直接按选中态切换

// ---------------------------------------------------------------------------
// 左板：段位 + 筛选 + 行列表
// ---------------------------------------------------------------------------

@Composable
private fun PlanListBoard(
    segment: Int,
    onSegment: (Int) -> Unit,
    range: String,
    onRange: (String) -> Unit,
    statusFilter: String,
    onStatusFilter: (String) -> Unit,
    overdueCount: Int,
    schedules: List<JSONObject>,
    todos: List<JSONObject>,
    selectedKind: String,
    selectedId: String,
    onOpen: (String, String) -> Unit,
    onNewSchedule: () -> Unit,
    onNewTodo: () -> Unit,
    onOpenCategories: () -> Unit,
    onOpenCheckin: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        // 板头：手机是「计划」+ ⋮ 菜单（分类管理等收在菜单里）；桌面没有分类管理，
        // 菜单给两条**真会执行**的：新建日程 / 新建待办。新建入口本身是板内右下 FAB。
        BoardHeader(
            title = "计划",
            actions = {
                var menu by remember { mutableStateOf(false) }
                Box {
                    IconButton(onClick = { menu = true }, modifier = Modifier.pressScale()) {
                        Icon(Icons.Rounded.MoreVert, "更多")
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text("新建日程") },
                            onClick = { menu = false; onNewSchedule() },
                        )
                        DropdownMenuItem(
                            text = { Text("新建待办") },
                            onClick = { menu = false; onNewTodo() },
                        )
                        // 第二十四批 Top9：手机计划页 ⋮ 同位「分类管理」（标签/地点两段）
                        DropdownMenuItem(
                            text = { Text("分类管理") },
                            onClick = { menu = false; onOpenCategories() },
                        )
                        // 第二十五批 Top10：打卡面板（手机计划页同位）
                        DropdownMenuItem(
                            text = { Text("打卡面板") },
                            onClick = { menu = false; onOpenCheckin() },
                        )
                    }
                }
            },
        )
        // 控制行（钉在板头下不随列表滚）：连体分段 → 范围四等分 → 状态行
        AppButtonGroup(
            options = listOf("日程", "待办"),
            selectedIndex = segment,
            onSelect = onSegment,
            modifier = Modifier.padding(horizontal = BoardLayout.Padding).padding(bottom = 8.dp),
        )
        Row(
            Modifier.widthIn(max = 480.dp).fillMaxWidth()
                .padding(horizontal = BoardLayout.Padding).padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            listOf("all" to "全部", "today" to "今天", "week" to "近7天", "month" to "近30天").forEach { (k, label) ->
                AppFilterChip(selected = range == k, onClick = { onRange(k) }, label = label, modifier = Modifier.weight(1f))
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = BoardLayout.Padding).padding(bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (segment == 1) {
                AppFilterChip(selected = statusFilter == "active", onClick = { onStatusFilter("active") }, label = "进行中", modifier = Modifier.weight(1f))
                AppFilterChip(selected = statusFilter == "done", onClick = { onStatusFilter("done") }, label = "已归档", modifier = Modifier.weight(1f))
                AppFilterChip(
                    selected = statusFilter == "overdue", onClick = { onStatusFilter("overdue") },
                    label = if (overdueCount > 0) "过期 $overdueCount" else "过期", modifier = Modifier.weight(1f),
                )
                AppFilterChip(selected = statusFilter == "all", onClick = { onStatusFilter("all") }, label = "全部", modifier = Modifier.weight(1f))
            } else {
                AppFilterChip(selected = statusFilter == "active", onClick = { onStatusFilter("active") }, label = "未开始", modifier = Modifier.weight(1f))
                AppFilterChip(selected = statusFilter == "done", onClick = { onStatusFilter("done") }, label = "已过去", modifier = Modifier.weight(1f))
                AppFilterChip(selected = statusFilter == "all", onClick = { onStatusFilter("all") }, label = "全部", modifier = Modifier.weight(1f))
            }
        }

        // 列表 + 板内右下 FAB（手机 v60 口径：宽屏 FAB 归左板容器，别飘到整窗正中）
        Box(Modifier.fillMaxWidth().weight(1f)) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(bottom = 88.dp),
            ) {
                if (segment == 0) {
                    if (schedules.isEmpty()) EmptyHint("这个范围里没有日程")
                    schedules.forEachIndexed { i, e ->
                        if (i > 0) BoardRowDivider()
                        ScheduleRow(
                            e = e,
                            selected = selectedKind == "schedule" && selectedId == e.optString("id"),
                            onClick = { onOpen("schedule", e.optString("id")) },
                        )
                    }
                } else {
                    if (todos.isEmpty()) EmptyHint(
                        when (statusFilter) {
                            "overdue" -> "没有过期的待办"
                            "done" -> "还没有归档的待办"
                            else -> "这个范围里没有待办"
                        }
                    )
                    todos.forEachIndexed { i, e ->
                        if (i > 0) BoardRowDivider()
                        TodoListRow(
                            e = e,
                            selected = selectedKind == "todo" && selectedId == e.optString("id"),
                            onClick = { onOpen("todo", e.optString("id")) },
                        )
                    }
                }
            }
            // 手机 v62 定案：两栏时 MediumFab（圆形 primaryContainer）贴左板右下角
            MediumFab(
                onClick = if (segment == 0) onNewSchedule else onNewTodo,
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = 20.dp),
            ) { Icon(Icons.Rounded.Add, if (segment == 0) "新建日程" else "新建待办") }
        }
    }
}

/** 日程行（手机同构）：左列时间段 + 标题/备注 + 右下项目胶囊（有字段才画，不编）。 */
@Composable
private fun ScheduleRow(e: JSONObject, selected: Boolean, onClick: () -> Unit) {
    val startIso = e.optString("startIso")
    val endIso = e.optString("endIso")
    val start = if (startIso.length >= 16) startIso.drop(11).take(5) else ""
    val end = if (endIso.length >= 16) endIso.drop(11).take(5) else ""
    val timeRange = if (start.isNotEmpty() && end.isNotEmpty()) "$start-$end" else start
    Row(
        verticalAlignment = Alignment.Top,
        modifier = Modifier
            .fillMaxWidth()
            .pressScale()
            .background(rowSelectedBg(selected))
            .clickable(onClick = onClick)
            .padding(horizontal = BoardLayout.Padding, vertical = 12.dp),
    ) {
        Text(
            timeRange, style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(66.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(
                e.optString("title"), style = MaterialTheme.typography.bodyLarge,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            if (e.optString("note").isNotBlank()) {
                Text(
                    e.optString("note"), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            ProjectTag(e)
        }
    }
}

/** 行选中底色：可交互一律主色族（手机 2026-10-24 口径；secondaryContainer 在绿方案下是暗梅红）。 */
@Composable
private fun rowSelectedBg(selected: Boolean) =
    if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
    else MaterialTheme.colorScheme.surfaceContainerLow

/**
 * 项目/分类胶囊（手机行右下那颗带色点的胶囊）。
 * 桌面数据（Electron 库）里日程/待办**没有项目关联字段** → 有 `category`/`projectName` 才画，
 * 没有就不画，绝不拿 createdAt 之类凑一个假标签。
 */
@Composable
private fun ProjectTag(e: JSONObject) {
    val tag = e.optString("category").ifBlank { e.optString("projectName") }
    if (tag.isBlank()) return
    Row(
        Modifier.fillMaxWidth().padding(top = 6.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        Box(
            Modifier.clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .padding(horizontal = 8.dp, vertical = 3.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(6.dp).clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                )
                Spacer(Modifier.width(6.dp))
                Text(tag, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun TodoListRow(e: JSONObject, selected: Boolean, onClick: () -> Unit) {
    val done = e.optString("status") == "done"
    Row(
        verticalAlignment = Alignment.Top,
        modifier = Modifier
            .fillMaxWidth()
            .pressScale()
            .background(rowSelectedBg(selected))
            .clickable(onClick = onClick)
            .padding(horizontal = BoardLayout.Padding, vertical = 12.dp),
    ) {
        // 状态点（对齐 PlanTodayPane 的 FiberManualRecord 语义；桌面用色点）
        androidx.compose.foundation.layout.Box(
            Modifier
                .size(10.dp)
                .align(Alignment.CenterVertically)
                .clip(RoundedCornerShape(50))
                .background(
                    if (done) MaterialTheme.colorScheme.outlineVariant
                    else MaterialTheme.colorScheme.primary
                )
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                e.optString("title"), style = MaterialTheme.typography.bodyLarge,
                textDecoration = if (done) androidx.compose.ui.text.style.TextDecoration.LineThrough else null,
                color = if (done) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            val sub = listOf(e.optString("date"), e.optString("time")).filter { it.isNotBlank() }.joinToString(" ")
            if (sub.isNotBlank()) {
                Text(
                    sub, style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            ProjectTag(e)
        }
    }
}

@Composable
private fun EmptyHint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = BoardLayout.Padding, vertical = 18.dp),
    )
}

// ---------------------------------------------------------------------------
// 右板（未选中）：今天概览 —— 对齐手机 PlanTodayPane v72（填宽屏的空，不许空着）
// ---------------------------------------------------------------------------

@Composable
private fun TodayOverviewBoard(
    schedules: List<JSONObject>,
    todos: List<JSONObject>,
    today: LocalDate,
    onOpen: (String, String) -> Unit,
) {
    val todaySchedules = schedules
        .filter { parseLooseDate(it.optString("startIso").take(10)) == today }
        .sortedBy { it.optString("startIso") }
    val todayTodos = todos
        .filter { parseLooseDate(it.optString("date")) == today }
    val pending = todayTodos.filter { it.optString("status") != "done" }

    Column(Modifier.fillMaxSize()) {
        // 栏头钉住不滚（手机 PlanTodayPane v72.2）：标题 + 日期 + **一个**矩形里的三格统计
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text("今天", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                Text(
                    today.format(java.time.format.DateTimeFormatter.ofPattern("yyyy年M月d日")),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 3.dp),
                )
            }
            Spacer(Modifier.height(10.dp))
            PaneStatRow(
                listOf(
                    "${todaySchedules.size}" to "日程",
                    "${todayTodos.size}" to "待办",
                    "${todayTodos.size - pending.size}" to "已完成",
                )
            )
            Spacer(Modifier.height(12.dp))
        }
        BoardDivider()
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                .padding(horizontal = BoardLayout.Padding, vertical = 12.dp),
        ) {
            PaneSectionBlock("今日日程", titleTrailing = { PaneChip("共 ${todaySchedules.size}") }) {
                if (todaySchedules.isEmpty()) PaneEmptyBlock("今天没有日程")
                todaySchedules.forEach { e ->
                    val startIso = e.optString("startIso")
                    Row(
                        verticalAlignment = Alignment.Top,
                        modifier = Modifier
                            .fillMaxWidth()
                            .pressScale()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onOpen("schedule", e.optString("id")) }
                            .padding(vertical = 6.dp, horizontal = 4.dp),
                    ) {
                        Text(
                            if (startIso.length >= 16) startIso.drop(11).take(5) else "--:--",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.width(46.dp),
                        )
                        Text(
                            e.optString("title"), style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            PaneSectionBlock("待办", titleTrailing = { PaneChip("${pending.size}/${todayTodos.size}") }) {
                if (pending.isEmpty()) {
                    PaneEmptyBlock(if (todayTodos.isEmpty()) "今天没有待办" else "今天的待办都完成了")
                }
                pending.forEach { e ->
                    Row(
                        verticalAlignment = Alignment.Top,
                        modifier = Modifier
                            .fillMaxWidth()
                            .pressScale()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onOpen("todo", e.optString("id")) }
                            .padding(vertical = 6.dp, horizontal = 4.dp),
                    ) {
                        Icon(
                            Icons.Rounded.FiberManualRecord, null,
                            Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            e.optString("title"), style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (e.optString("time").isNotBlank()) {
                            Text(
                                e.optString("time"), style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 右板（选中）：就地编辑器（表单型，显式保存——对齐 Electron 版写库语义）
// ---------------------------------------------------------------------------

/** 编辑器表单快照（保存时重组 Electron 字段）。 */
private data class PlanFields(
    val title: String,
    val date: String,   // yyyy-MM-dd
    val start: String,  // HH:mm（日程）
    val end: String,    // HH:mm（日程）
    val time: String,   // HH:mm（待办；空=无时间待办）
    val status: String, // open/done（待办）
    val note: String,
    /** 重要度 0..4（-1=未设置）；与手机 PriorityMap 同口径，落库时折成三档 priority。 */
    val importance: Int = -1,
    /** 地点文本（第二十四批 Top9：dump 已同步 place 字段——手机同名同义）。 */
    val place: String = "",
    /** 从已有地点分类选中时带出的坐标（手输=0，0 不写进记录）。 */
    val placeLat: Double = 0.0,
    val placeLng: Double = 0.0,
    /** 标签 CSV（手机 labels 同口径：逗号分隔自由文本）。 */
    val labels: String = "",
    // 第二十六批：重复/提醒/百分比（dump 已同步字段）
    /** 仅待办：none/daily/weekly/monthly/interval（手机 Recurrence.parseTodoRule 同枚举）。 */
    val repeatType: String = "none",
    val intervalDays: Int = 2,
    /** 截止 dayKey（0=无截止；重复且无截止=permanent，手机同语义）。 */
    val repeatEnd: Long = 0L,
    val remindMin: Int = 15,
    val percentOn: Boolean = false,
    val percentVal: Int = 0,
)

/**
 * 重要度↔priority（手机 shared/PlanEntities.kt PriorityMap 直译）：
 * priority 0=高/1=中/2=低；importance 0..4=低/偏低/中/偏高/高。
 */
private object PlanPriority {
    fun priorityOf(importance: Int): Int = when {
        importance < 0 -> 1
        importance >= 3 -> 0
        importance == 2 -> 1
        else -> 2
    }
    fun importanceOf(priority: Int): Int = when (priority) {
        0 -> 4
        2 -> 0
        else -> 2
    }
    fun labelOf(level: Int): String = when (level.coerceIn(0, 4)) {
        0 -> "低"
        1 -> "偏低"
        2 -> "中"
        3 -> "偏高"
        else -> "高"
    }
}

/**
 * 日程/待办编辑器（手机 `ui/edit/Editors.kt` 的 EditorScaffold embedded 形态直译，第八批）。
 *
 * 旧桌面版 = 5 个描边输入框（日期/开始/结束都手打）+ 底部大绿保存 + 红色「删除」文字钮。
 * 手机真构图：52dp 板内头（返回 / 标题 / **保存 TextButton 在右侧** / 中性垃圾桶 + 删除确认）、
 * 内容 SectionLabel 分区 + **日期/时间药丸**（点开日历和时间段选择器）、重要度五档滑块、
 * 状态胶囊、备注（minLines2）；保存/删除都走同一份真方法。
 * 重复/提醒/百分比已接（第二十六批：dump 补字段后反转——日程 repeatRule 序列化格式
 * 桌面不写[在手机改]、单日例外 excludedDates 同）；附件不摆（文件本体在手机 filesDir，
 * 导了路径也是死链）；打卡监督开关未接编辑器（字段已进 dump，面板已消费，编辑后续批）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlanEditorBoard(
    kind: String,
    rec: JSONObject,
    isNew: Boolean,
    /** 已有地点分类（kind=1）：name to (lat, lng)——地点下拉候选（第二十四批 Top9）。 */
    placeOptions: List<Triple<String, Double, Double>> = emptyList(),
    onClose: () -> Unit,
    onDelete: () -> Unit,
    onSave: (String, PlanFields) -> Unit,
) {
    val isTodo = kind == "todo"
    val startIso = rec.optString("startIso")
    val initDate = if (isTodo) rec.optString("date") else startIso.take(10)
    val fields = remember(rec.optString("id"), rec.optLong("updatedAt")) {
        PlanFields(
            title = rec.optString("title"),
            date = initDate.ifBlank { LocalDate.now().toString() },
            start = if (startIso.length >= 16) startIso.drop(11).take(5) else "09:00",
            end = rec.optString("endIso").drop(11).take(5).ifBlank { "10:00" },
            // 空=无时间待办（手机 noTime=true 时 due=0，时间轴不排它）
            time = rec.optString("time"),
            status = rec.optString("status").ifBlank { "open" },
            note = rec.optString("note"),
            importance = if (rec.has("priority") && !rec.isNull("priority")) {
                PlanPriority.importanceOf(rec.optInt("priority"))
            } else -1,
            place = rec.optString("place"),
            placeLat = rec.optDouble("lat", 0.0),
            placeLng = rec.optDouble("lng", 0.0),
            labels = rec.optString("labels"),
        )
    }
    var title by remember(fields) { mutableStateOf(fields.title) }
    var date by remember(fields) { mutableStateOf(fields.date) }
    var start by remember(fields) { mutableStateOf(fields.start) }
    var end by remember(fields) { mutableStateOf(fields.end) }
    var time by remember(fields) { mutableStateOf(fields.time) }
    var status by remember(fields) { mutableStateOf(fields.status) }
    var note by remember(fields) { mutableStateOf(fields.note) }
    var importance by remember(fields) { mutableIntStateOf(fields.importance) }
    var place by remember(fields) { mutableStateOf(fields.place) }
    var placeLat by remember(fields) { mutableDoubleStateOf(fields.placeLat) }
    var placeLng by remember(fields) { mutableDoubleStateOf(fields.placeLng) }
    var labels by remember(fields) { mutableStateOf(fields.labels) }
    // 第二十六批：重复/提醒/百分比（dump 已同步的字段）
    var repeatType by remember(fields) { mutableStateOf(if (isTodo) rec.optString("repeatType").ifBlank { "none" } else "none") }
    var intervalDays by remember(fields) { mutableIntStateOf(rec.optInt("repeatInterval", 2).coerceAtLeast(1)) }
    var repeatEnd by remember(fields) { mutableLongStateOf(rec.optLong("repeatEnd", 0L)) }
    var remindMin by remember(fields) { mutableIntStateOf(rec.optInt("remindMin", 15)) }
    var percentOn by remember(fields) { mutableStateOf(rec.optInt("percentDone", -1) >= 0) }
    var percentVal by remember(fields) { mutableIntStateOf(rec.optInt("percentDone", 0).coerceIn(0, 100)) }
    var noTime by remember(fields) { mutableStateOf(fields.time.isBlank()) }
    var confirmDelete by remember { mutableStateOf(false) }
    var pickDate by remember { mutableStateOf(false) }
    var pickRepeatEnd by remember { mutableStateOf(false) }
    // 时段选择两段式（手机 TimeRangePicker 一次拖出一段；桌面 TimePickerDialog 先始后终）
    var pickTime by remember { mutableStateOf<String?>(null) }

    fun snapshot() = PlanFields(
        title, date, start, end, if (noTime) "" else time, status, note, importance,
        place, placeLat, placeLng, labels,
        repeatType = repeatType, intervalDays = intervalDays, repeatEnd = repeatEnd,
        remindMin = remindMin, percentOn = percentOn, percentVal = percentVal,
    )

    val endBeforeStart = !isTodo && parseHm(end) != null && parseHm(start) != null && parseHm(end)!! < parseHm(start)!!
    val bad = title.isBlank() || parseLooseDate(date) == null ||
        (isTodo && !noTime && parseHm(time) == null) ||
        (!isTodo && (parseHm(start) == null || parseHm(end) == null || endBeforeStart))

    Column(Modifier.fillMaxSize()) {
        // ---------- 板内头（手机 EditorScaffold embedded：52dp + 分隔线）----------
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().height(52.dp).padding(start = 4.dp, end = 8.dp),
        ) {
            IconButton(onClick = onClose, modifier = Modifier.pressScale()) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回")
            }
            Text(
                if (isNew) (if (isTodo) "新建待办" else "新建日程")
                else (if (isTodo) "编辑待办" else "编辑日程"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            // 手机 v56.2：保存从正文底部移到标题栏右侧，且标题空/时间非法时禁用
            TextButton(onClick = { onSave(kind, snapshot()); onClose() }, enabled = !bad) {
                Text("保存", style = MaterialTheme.typography.labelLarge)
            }
            if (!isNew) {
                IconButton(onClick = { confirmDelete = true }, modifier = Modifier.pressScale()) {
                    Icon(Icons.Rounded.Delete, "删除", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        androidx.compose.material3.HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        val bodyModifier = Modifier.fillMaxWidth().weight(1f)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp)
        Column(
            // 真窗口：手机同款 8dp 错峰进场。无头出图时钟不推进 → alpha 停在 0 正文全空
            // （同第六批 AnimatedContent 弹簧坑），出图钩子命中时跳过进场，保证截图能验收结构。
            if (System.getenv("TABLETSHOT_OPEN_EDITOR") != null) bodyModifier
            else bodyModifier.editorContentEnter(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 标题仍是唯一描边输入框（手机同款）
            OutlinedTextField(
                value = title, onValueChange = { title = it },
                label = { Text("标题") }, modifier = Modifier.fillMaxWidth(), singleLine = true,
            )

            SectionLabel(if (isTodo) "日期与时间段" else "时间")
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                DateTimePill(editorDateLabel(date)) { pickDate = true }
                if (isTodo) {
                    AppIconFilterChip(
                        selected = !noTime,
                        onClick = { noTime = !noTime },
                        label = if (noTime) "无时间" else "有时间",
                        icon = Icons.Rounded.AccessTime,
                    )
                    if (!noTime) DateTimePill(time) { pickTime = "start" }
                } else {
                    DateTimePill("$start – $end") { pickTime = "start" }
                }
            }
            if (endBeforeStart) {
                Text("结束时间不能早于开始时间", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }

            // LevelSlider 自带 label 行（手机同款），不再叠一个 SectionLabel——
            // 桌面旧版这里两条「重要性」挨着，实拍抓到
            LevelSlider("重要性", importance) { importance = it }

            if (isTodo) {
                SectionLabel("状态")
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppFilterChip(selected = status == "open", onClick = { status = "open" }, label = "进行中")
                    // 待办完成翻转 = 全页语义最强的状态翻转（手机 TodoStatusPill 同语义）
                    AppFilterChip(
                        selected = status == "done", onClick = { status = "done" }, label = "完成",
                        modifier = Modifier.wobbleOn(trigger = status == "done", scaleTo = 1.08f),
                    )
                }
            }

            SectionLabel("地点与标签")
            OutlinedTextField(
                value = place, onValueChange = { place = it; placeLat = 0.0; placeLng = 0.0 },
                label = { Text("地点（可选）") },
                placeholder = { Text("在哪") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (placeOptions.isNotEmpty()) {
                // 从已有地点分类选：填名称+带出坐标（手机选点面板的桌面诚实子集——地图选点在手机端）
                app.ui.common.SelectDropdownChip(
                    summary = if (placeLat != 0.0 || placeLng != 0.0) "已绑坐标地点 ▾" else "从已有地点选 ▾",
                    options = listOf("手输（不带坐标）") + placeOptions.map { it.first },
                    selectedIndex = if (placeLat != 0.0 || placeLng != 0.0) 0 else -1,
                    onSelect = { idx ->
                        if (idx >= 1) {
                            val p = placeOptions[idx - 1]
                            place = p.first; placeLat = p.second; placeLng = p.third
                        } else {
                            placeLat = 0.0; placeLng = 0.0
                        }
                    },
                )
            }
            OutlinedTextField(
                value = labels, onValueChange = { labels = it },
                label = { Text("标签（可选）") },
                placeholder = { Text("逗号分隔，如 重要,校园") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            // ---------- 第二十六批：重复与结束（仅待办；日程 repeatRule 序列化格式桌面不写） ----------
            if (isTodo) {
                SectionLabel("重复与结束")
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        "none" to "不重复", "daily" to "每天", "weekly" to "每周",
                        "monthly" to "每月", "interval" to "每N天",
                    ).forEach { (k, label) ->
                        AppFilterChip(selected = repeatType == k, onClick = { repeatType = k }, label = label)
                    }
                }
                if (repeatType == "interval") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("每隔", style = MaterialTheme.typography.bodyMedium)
                        OutlinedTextField(
                            value = intervalDays.toString(),
                            onValueChange = { s ->
                                s.filter { it.isDigit() }.toIntOrNull()?.let { n -> intervalDays = n.coerceIn(1, 365) }
                            },
                            singleLine = true,
                            modifier = Modifier.width(72.dp),
                        )
                        Text("天", style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (repeatType != "none") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        AppFilterChip(
                            selected = repeatEnd == 0L,
                            onClick = { repeatEnd = 0L },
                            label = "无截止（常驻）",
                        )
                        AppFilterChip(
                            selected = repeatEnd > 0L,
                            onClick = {
                                if (repeatEnd == 0L) {
                                    repeatEnd = (parseLooseDate(date) ?: LocalDate.now())
                                        .atStartOfDay(java.time.ZoneId.systemDefault())
                                        .toInstant().toEpochMilli()
                                }
                            },
                            label = if (repeatEnd > 0L) {
                                java.time.Instant.ofEpochMilli(repeatEnd)
                                    .atZone(java.time.ZoneId.systemDefault()).toLocalDate()
                                    .let { "截止 ${it.year}-${it.monthValue}-${it.dayOfMonth}" }
                            } else "设截止日期",
                        )
                        if (repeatEnd > 0L) TextButton(onClick = { pickRepeatEnd = true }) { Text("改") }
                    }
                }
                Text(
                    "单日例外（跳过某天）在手机端管理；桌面只设整体规则。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // ---------- 提醒（桌面无通知引擎：值同步给手机，提醒在手机端响） ----------
            SectionLabel("提醒")
            // FlowRow（手机 RemindChipRow 同款）：6 档单行 Row 在窄右板会把「提前1小时」裁半
            @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(
                    -1 to "不提醒", 0 to "准时", 5 to "提前5分",
                    15 to "提前15分", 30 to "提前30分", 60 to "提前1小时",
                ).forEach { (v, label) ->
                    AppFilterChip(selected = remindMin == v, onClick = { remindMin = v }, label = label)
                }
            }
            Text(
                "提醒在手机端响（桌面无通知引擎）；此处保存的是同步给手机的设置。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // ---------- 百分比进度（仅待办；手机 TodoProgress 同语义 -1=关） ----------
            if (isTodo) {
                SectionLabel("百分比进度")
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AppFilterChip(
                        selected = percentOn,
                        onClick = { percentOn = !percentOn },
                        label = if (percentOn) "已开启" else "关闭",
                    )
                    if (percentOn) {
                        OutlinedTextField(
                            value = percentVal.toString(),
                            onValueChange = { s ->
                                s.filter { it.isDigit() }.toIntOrNull()?.let { n -> percentVal = n.coerceIn(0, 100) }
                            },
                            singleLine = true,
                            modifier = Modifier.width(72.dp),
                        )
                        Text("%", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }

            SectionLabel("备注")
            OutlinedTextField(
                value = note, onValueChange = { note = it },
                placeholder = { Text("补充说明（可选）") },
                modifier = Modifier.fillMaxWidth(), minLines = 2,
            )
            Spacer(Modifier.height(24.dp))
        }
    }

    // ---------- 删除确认（手机 EditorScaffold ConfirmDialog 同文案）----------
    if (confirmDelete) {
        AlertDialog(modifier = Modifier.motionEnter(),
            onDismissRequest = { confirmDelete = false },
            title = { Text("删除") },
            text = { Text("确定删除「${title.trim().ifBlank { "该日程" }}」吗？删除后可在回收站恢复。") },
            confirmButton = {
                TextButton(onClick = { confirmDelete = false; onDelete() }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } },
        )
    }

    // ---------- 日期选择器（M3 DatePickerDialog；UTC 毫秒 ↔ 本地 LocalDate）----------
    if (pickDate) {
        val dateState = rememberDatePickerState(
            initialSelectedDateMillis = parseLooseDate(date)?.atStartOfDay()?.toInstant(ZoneOffset.UTC)?.toEpochMilli(),
        )
        DatePickerDialog(
            onDismissRequest = { pickDate = false },
            confirmButton = {
                TextButton(onClick = {
                    dateState.selectedDateMillis?.let { ms ->
                        date = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate().toString()
                    }
                    pickDate = false
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { pickDate = false }) { Text("取消") } },
        ) { DatePicker(state = dateState) }
    }

    // ---------- 重复截止日期（第二十六批；repeatEnd=当日 0 点毫秒 dayKey，与手机同口径） ----------
    if (pickRepeatEnd) {
        val endState = rememberDatePickerState(
            initialSelectedDateMillis = repeatEnd.takeIf { it > 0L }
                ?: (parseLooseDate(date) ?: LocalDate.now()).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
        )
        DatePickerDialog(
            onDismissRequest = { pickRepeatEnd = false },
            confirmButton = {
                TextButton(onClick = {
                    endState.selectedDateMillis?.let { ms ->
                        repeatEnd = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate()
                            .atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                    }
                    pickRepeatEnd = false
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { pickRepeatEnd = false }) { Text("取消") } },
        ) { DatePicker(state = endState) }
    }

    // ---------- 时间选择器（start → end 两段；桌面无手机时间轴拖拽，用 M3 TimePickerDialog）----------
    pickTime?.let { stage ->
        val mins = parseHm(if (stage == "end") end else if (isTodo) time else start) ?: 540
        val timeState = rememberTimePickerState(
            initialHour = mins / 60, initialMinute = mins % 60, is24Hour = true,
        )
        TimePickerDialog(
            title = { Text("选择时间") },
            onDismissRequest = { pickTime = null },
            confirmButton = {
                TextButton(onClick = {
                    val hm = "%02d:%02d".format(timeState.hour, timeState.minute)
                    if (isTodo) {
                        time = hm; pickTime = null
                    } else if (stage == "start") {
                        start = hm; pickTime = "end"   // 一次选完一段：接着选结束
                    } else {
                        end = hm; pickTime = null
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { pickTime = null }) { Text("取消") } },
        ) { TimePicker(state = timeState) }
    }
}

/** 编辑器分区标题（手机 Editors.SectionLabel 直译）。 */
@Composable
private fun SectionLabel(text: String) {
    Text(
        text, style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold,
    )
}

/** 日期/时间药丸（手机 Editors.DateTimePill 直译：32dp 描边胶囊）。 */
@Composable
private fun DateTimePill(text: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
        modifier = Modifier.height(32.dp).pressScale(),
    ) {
        Text(text, maxLines = 1, softWrap = false)
    }
}

/** 五档重要度滑块（手机 Editors.LevelSlider 直译：-1=未设置，停在中档但文案写「未设置」）。 */
@Composable
private fun LevelSlider(label: String, value: Int, onChange: (Int) -> Unit) {
    val dark = LocalThemeDark.current
    val unset = value < 0
    val shown = if (unset) 2 else value
    fun colorOf(level: Int): Color = when (PlanPriority.priorityOf(level)) {
        0 -> SeedColors.priorityHigh(dark)
        2 -> SeedColors.priorityLow(dark)
        else -> SeedColors.priorityMid(dark)
    }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.weight(1f))
            Text(
                if (unset) "未设置" else PlanPriority.labelOf(value),
                style = MaterialTheme.typography.labelMedium,
                color = if (unset) MaterialTheme.colorScheme.outline else colorOf(value),
            )
        }
        val levelColor = if (unset) MaterialTheme.colorScheme.outline else colorOf(value)
        Slider(
            value = shown.toFloat().coerceIn(0f, 4f),
            onValueChange = { v ->
                val level = v.roundToInt().coerceIn(0, 4)
                if (unset || level != value) onChange(level)
            },
            valueRange = 0f..4f, steps = 3,
            // inactive 轨道也必须显式给：CMP 桌面默认是 primaryContainer（粉红），
            // 与手机 M3 的中性轨道两段色，实拍抓到「灰+粉两条轨」
            colors = SliderDefaults.colors(
                thumbColor = levelColor,
                activeTrackColor = levelColor,
                inactiveTrackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
            ),
        )
    }
}

private fun editorDateLabel(raw: String): String {
    val d = parseLooseDate(raw) ?: return raw
    return "${d.monthValue}月${d.dayOfMonth}日"
}
