package app.ui.focus

import app.ui.common.motionEnter

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ui.common.AppFilterChip
import app.ui.common.BoardDivider
import app.ui.common.BoardHeader
import app.ui.common.BoardLayout
import app.ui.common.BoardRowDivider
import app.ui.common.BoardSectionTitle
import app.ui.common.PaneSectionBlock
import app.ui.common.PaneStatRow
import app.ui.common.PaneTitleRow
import app.ui.common.SplitBoards
import app.ui.common.WinSize
import app.ui.common.boardFrameViewport
import app.ui.common.canSplit
import app.ui.common.pressScale
import app.ui.common.wobbleOn
import app.ui.common.winSizeOf
import io.github.m0use001.planability.desktop.core.DesktopPaths
import io.github.m0use001.planability.desktop.core.store.JsonStore
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * P2 专注页 —— 桌面版主从两板（Electron `pages/Focus.tsx` + `index.ts:978` 对齐）。
 *
 * ## 与 Electron 双向互通（同一份 focus.json，不是另起存储）
 * Electron 主进程把专注流水写在 `dataDir/focus.json`：`[{at: epochMilli, seconds: n}]`、
 * 保留最近 500 条。桌面版读写**同一文件同形状**——两端各自 log 都进同一份账本，
 * 「今日专注/近 7 天」天然同源（P2 首页/计划页同思路：数据同源无需同步）。
 *
 * ## 口径（Electron/手机端拍板直译）
 * - 4 档预设 15/25/45/60；完成一段 = 记 `minutes*60` 秒并进下一轮（第 1..4 轮点）；
 * - 重置：进行中 ≥30 秒先问「记录这段吗」（Electron window.confirm → 桌面 AlertDialog）；
 * - 右板四节：今日专注卡（目标 120 分钟）/近 7 天柱图/本周四格/接下来要做（今日日程+待办）；
 * - 宽屏 SplitBoards 两板、窄窗单列（Expanded≥840 才分栏）。
 *
 * 悬浮胶囊：[FocusCapsule] 进程级状态单例供 `app.ui.CapsuleWindow` 渲染真实时间
 * （P0 的静态样胶囊退役）。
 */

const val FOCUS_TARGET_MIN = 120
val FOCUS_PRESETS = listOf(15, 25, 45, 60)

/** 进程级专注状态（胶囊窗口与专注页共享；桌面无跨窗口 CompositionLocal，单例最直给）。 */
object FocusCapsule {
    var timeText by mutableStateOf("25:00")
    var subText by mutableStateOf("选择时长开始专注")
    var visible by mutableStateOf(false)
}

/** focus.json 读写（Electron index.ts:978 同契约：[{at,seconds}]，保留最近 500 条）。 */
class FocusLedger(dataDir: File) {
    private val file = File(dataDir, "focus.json")
    private val entries = mutableStateListOf<Pair<Long, Int>>()  // at, seconds

    init { reload() }

    fun reload() {
        entries.clear()
        runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                entries.add(o.optLong("at") to o.optInt("seconds"))
            }
        }
    }

    fun log(seconds: Int) {
        val s = maxOf(1, seconds)
        entries.add(System.currentTimeMillis() to s)
        persist()
    }

    private fun persist() {
        runCatching {
            file.parentFile?.mkdirs()
            val arr = JSONArray()
            entries.takeLast(500).forEach { (at, sec) ->
                arr.put(org.json.JSONObject().put("at", at).put("seconds", sec))
            }
            file.writeText(arr.toString(), Charsets.UTF_8)
        }
    }

    /** 当日专注秒数（Electron focusToday 同口径：本地零点起）。 */
    fun todaySeconds(): Int {
        val dayStart = LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        return entries.filter { it.first >= dayStart }.sumOf { it.second }
    }

    /** 全部流水（at, seconds）——「专注统计」页自己聚合，不再另立口径。 */
    fun all(): List<Pair<Long, Int>> = entries.toList()

    /** 累计专注分钟（「我的」页概览「数据一览」用）。 */
    fun totalMinutes(): Int = entries.sumOf { it.second } / 60

    /** 近 7 天逐日分钟（oldest first；day=日号、label=M/D——Electron focusWeek 同形状）。 */
    fun week(): List<Triple<Int, String, Int>> {
        val out = mutableListOf<Triple<Int, String, Int>>()
        val today = LocalDate.now()
        for (i in 6 downTo 0) {
            val d = today.minusDays(i.toLong())
            val start = d.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            val end = d.plusDays(1).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            val sec = entries.filter { it.first >= start && it.first < end }.sumOf { it.second }
            out.add(Triple(d.dayOfMonth, "${d.monthValue}/${d.dayOfMonth}", sec / 60))
        }
        return out
    }
}

@Composable
fun FocusPane(store: JsonStore, modifier: Modifier = Modifier, onOpenPlan: () -> Unit = {}) {
    val scope = rememberCoroutineScope()
    val ledger = remember { FocusLedger(DesktopPaths.dataDir()) }

    // 计时状态（Electron Focus.tsx 同名语义）
    var minutes by remember { mutableIntStateOf(25) }
    var left by remember { mutableIntStateOf(25 * 60) }
    var running by remember { mutableStateOf(false) }
    var doneCount by remember { mutableIntStateOf(0) }
    var todaySec by remember { mutableIntStateOf(0) }
    var weekData by remember { mutableStateOf(ledger.week()) }
    // 待记录确认（重置/退出时进行中 ≥30 秒）
    var askLogSeconds by remember { mutableStateOf<Int?>(null) }
    // 板内钻入（手机 v77：专注统计是钻入页，不是弹窗）
    var sub by remember { mutableStateOf<String?>(null) }

    fun refreshToday() {
        todaySec = ledger.todaySeconds()
        weekData = ledger.week()
        FocusCapsule.subText = if (running) "$minutes 分钟模式" else "选择时长开始专注"
    }

    fun pick(m: Int) { minutes = m; left = m * 60; running = false; FocusCapsule.timeText = fmt(m * 60) }

    fun commitLog(seconds: Int) {
        ledger.log(seconds)
        refreshToday()
    }

    fun abandon() {
        if (running) {
            val spent = minutes * 60 - left
            if (spent >= 30) {
                askLogSeconds = spent
                running = false
                return
            }
        }
        running = false
        left = minutes * 60
        FocusCapsule.timeText = fmt(left)
        refreshToday()
    }

    // 秒针：running 时每秒减一；到 0 = 完成一段（记 minutes*60，轮次+1，回到满）
    // 完成态布尔（手机 v57 同款）：进完成态整环 wobble 一次——全页最值得被看见的状态翻转。
    // 不挂 running（暂停/继续太频繁，每次都抖就成噪声）。
    var finished by remember { mutableStateOf(false) }
    LaunchedEffect(running, minutes) {
        if (!running) return@LaunchedEffect
        while (true) {
            kotlinx.coroutines.delay(1_000)
            left -= 1
            FocusCapsule.timeText = fmt(left)
            if (left <= 0) {
                running = false
                finished = true
                doneCount += 1
                commitLog(minutes * 60)
                left = minutes * 60
                FocusCapsule.timeText = fmt(left)
                break
            }
        }
    }
    LaunchedEffect(Unit) { refreshToday() }

    val progress = if (minutes == 0) 0f else 1f - left.toFloat() / (minutes * 60)
    val todayMin = todaySec / 60

    val askSeconds = askLogSeconds
    if (askSeconds != null) {
        AlertDialog(modifier = Modifier.motionEnter(),
            onDismissRequest = { askLogSeconds = null; left = minutes * 60 },
            title = { Text("记录这段专注？") },
            text = { Text("已专注 ${fmt(askSeconds)}，不记录就会丢掉。") },
            confirmButton = {
                TextButton(onClick = {
                    commitLog(askSeconds)
                    askLogSeconds = null
                    left = minutes * 60
                }) { Text("记录") }
            },
            dismissButton = {
                TextButton(onClick = {
                    askLogSeconds = null
                    left = minutes * 60
                }) { Text("丢弃") }
            },
        )
    }

    // 桌面无 LocalConfiguration，宽窄必须 BoxWithConstraints 实测（宽屏件铁律）
    androidx.compose.foundation.layout.BoxWithConstraints(modifier.fillMaxSize()) {
    val size = winSizeOf(maxWidth)

    // ---- 计时舞台本体（宽窄共用；手机 v77 口径：**环放大 + 整块垂直居中**，
    //      重置收进「环上双击」，宽屏不再摆小重置钮）----
    @Composable
    fun Stage() {
        val ringTone = MaterialTheme.colorScheme.primary
        val ringTrack = MaterialTheme.colorScheme.surfaceContainerHigh
        val roundDone = doneCount % 4
        // 垂直居中铁律：verticalScroll 里 arrangement 是空操作，必须 padding + heightIn(min=面板高−24)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight - 24.dp)
                .padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Spacer(Modifier.height(12.dp))
            // 进度环（手机平板实测环直径 ≈438dp 占板高一半以上；桌面按窗口高收成 400dp）
            Box(
                Modifier.size(400.dp)
                    // 一个番茄跑完整环抖一下（手机 v57 同款，只挂完成布尔）
                    .wobbleOn(trigger = finished, scaleTo = 1.03f)
                    .pointerInput(Unit) { detectTapGestures(onDoubleTap = { abandon() }) },
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    val stroke = 18.dp.toPx()
                    val inset = stroke / 2 + 2.dp.toPx()
                    // drawContext.size 显式取 DrawScope 画布尺寸（避免与 Modifier.size 链混淆）
                    val w = drawContext.size.width - inset * 2
                    val h = drawContext.size.height - inset * 2
                    drawArc(
                        ringTrack,
                        0f, 360f, false,
                        Offset(inset, inset),
                        Size(w, h),
                        style = Stroke(stroke, cap = StrokeCap.Round),
                    )
                    drawArc(
                        ringTone,
                        -90f, 360f * progress.coerceIn(0f, 1f), false,
                        Offset(inset, inset),
                        Size(w, h),
                        style = Stroke(stroke, cap = StrokeCap.Round),
                    )
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        fmt(left), style = MaterialTheme.typography.displaySmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        if (running) "$minutes 分钟模式" else "选择时长开始专注",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            // 轮次点（手机 v79：当前轮大实心、已完成小实心、未到空心）
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(4) { i ->
                    val dot = if (i == roundDone) 12.dp else 8.dp
                    Box(
                        Modifier.size(dot).clip(CircleShape).background(
                            when {
                                i < roundDone && doneCount > 0 -> MaterialTheme.colorScheme.primary
                                i == roundDone -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.surfaceContainerHigh
                            }
                        )
                    )
                }
                Spacer(Modifier.width(4.dp))
                Text(
                    "第 ${roundDone + 1} / 4 轮",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(10.dp))
            // 时长档：手机平板是**一枚下拉胶囊**「25 分钟 ▾」（展开=预设档），不铺四颗 chip
            Box {
                var open by remember { mutableStateOf(false) }
                AppFilterChip(
                    selected = true,
                    onClick = { open = true },
                    label = "$minutes 分钟 ▾",
                )
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    FOCUS_PRESETS.forEach { m ->
                        DropdownMenuItem(
                            text = { Text("$m 分钟") },
                            onClick = { open = false; pick(m) },
                        )
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            // 主按钮：大号主色胶囊 + 播放图标（重置在环上双击，桌面另给一条文字提示）
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .pressScale()
                    .clip(CircleShape)
                    .background(ringTone)
                    .clickable {
                        running = !running
                        FocusCapsule.subText = if (running) "$minutes 分钟模式" else "已暂停"
                    }
                    .padding(horizontal = 28.dp, vertical = 14.dp),
            ) {
                Icon(
                    if (running) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    null, tint = MaterialTheme.colorScheme.onPrimary,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    if (running) "暂停" else "开始专注",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                "双击环可重置",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(14.dp))
            Text(
                "今日专注 $todayMin 分 · 本次会话完成 $doneCount 个",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (doneCount > 0) {
                Text(
                    "本轮已完成，休息一下吧",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    if (size.canSplit()) {
        SplitBoards(
            twoPane = true,
            modifier = Modifier.fillMaxSize().boardFrameViewport(),
            primary = {
                Column(Modifier.fillMaxSize()) {
                    // 板头 actions = 图标钮（手机同款位置）：开始/暂停、悬浮胶囊开关。
                    // 手机第三颗是「专注统计」（钻入页），桌面没有统计页 → 不摆假入口。
                    BoardHeader(title = "专注", actions = {
                        IconButton(onClick = {
                            running = !running
                            FocusCapsule.subText = if (running) "$minutes 分钟模式" else "已暂停"
                        }, modifier = Modifier.pressScale()) {
                            Icon(
                                if (running) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                if (running) "暂停" else "开始",
                            )
                        }
                        IconButton(onClick = { FocusCapsule.visible = !FocusCapsule.visible }, modifier = Modifier.pressScale()) {
                            Icon(Icons.Rounded.Tune, "悬浮胶囊")
                        }
                        // 第三颗 = 专注统计（手机 v76 起是钻入页；数据来自 FocusLedger 真流水）
                        IconButton(onClick = { sub = "stats" }, modifier = Modifier.pressScale()) {
                            Icon(Icons.Rounded.BarChart, "专注统计")
                        }
                    })
                    // 专注统计钻入动画（手机 v77 钻入页的桌面等价，第十四批补齐）
                    AnimatedContent(
                        targetState = sub,
                        transitionSpec = { app.ui.common.subPageTransitionSpec(targetState != null) },
                        label = "focus-sub-push",
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    ) { s ->
                        if (s == "stats") {
                            FocusStatsBoard(ledger = ledger, onBack = { sub = null })
                        } else {
                            Stage()
                        }
                    }
                }
            },
            secondary = {
                FocusOverviewBoard(
                    store = store, ledger = ledger, todayMin = todayMin, doneCount = doneCount,
                    onOpenPlan = onOpenPlan,
                )
            },
        )
    } else {
        Surface(
            modifier = Modifier.fillMaxSize().padding(start = 8.dp, end = 8.dp, top = 4.dp),
            shape = RoundedCornerShape(BoardLayout.Shape),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column(Modifier.fillMaxSize()) {
                BoardHeader(title = "专注", actions = {
                    IconButton(onClick = { FocusCapsule.visible = !FocusCapsule.visible }, modifier = Modifier.pressScale()) {
                        Icon(Icons.Rounded.Tune, "悬浮胶囊")
                    }
                })
                Stage()
            }
        }
    }
    }
}

private fun fmt(total: Int): String {
    val m = total / 60
    val s = total % 60
    return "%02d:%02d".format(m, s)
}

// ---------------------------------------------------------------------------
// 右板：概览四节（对齐 Electron Focus.tsx secondary：今日专注卡/近7天柱图/本周四格/接下来要做）
// ---------------------------------------------------------------------------

@Composable
private fun FocusOverviewBoard(
    store: JsonStore,
    ledger: FocusLedger,
    todayMin: Int,
    doneCount: Int,
    onOpenPlan: () -> Unit = {},
) {
    // 今日日程+待办（「接下来要做」节；JsonStore 直读，PlanPane 同形状）
    var schedules by remember { mutableStateOf(listOf<org.json.JSONObject>()) }
    var todos by remember { mutableStateOf(listOf<org.json.JSONObject>()) }
    LaunchedEffect(Unit) {
        fun reload() {
            schedules = store.live("schedules")
            todos = store.live("todos")
        }
        reload()
        store.observe.collect { reload() }
    }
    val today = LocalDate.now()
    val todayKey = today.toString()
    val todaySched = schedules
        .filter { (it.optString("startIso").take(10)) == todayKey }
        .sortedBy { it.optString("startIso") }
    val todayTodos = todos.filter { it.optString("date") == todayKey }

    val weekData = remember(ledger) { ledger.week() }
    val weekTotal = weekData.sumOf { it.third }
    val weekMax = maxOf(10, weekData.maxOfOrNull { it.third } ?: 10)
    val weekAvg = weekTotal / 7
    var streak = 0
    for (i in weekData.indices.reversed()) {
        if (weekData[i].third > 0) streak++ else break
    }
    val todayPct = if (FOCUS_TARGET_MIN == 0) 0 else ((todayMin * 100) / FOCUS_TARGET_MIN).coerceAtMost(100)
    val hasWeek = weekTotal > 0

    Column(Modifier.fillMaxSize()) {
        BoardHeader(title = "概览")
        // 手机 v77：右板一屏收纳（节块走 PaneBlocks 词汇——标题在矩形外、一格一矩形、
        // 四格并进同一个矩形），不再用绿色 titleSmall 分节 + 四个独立小方块
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                .padding(horizontal = BoardLayout.Padding, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            PaneSectionBlock("今日专注") {
                Text("完成 $doneCount 个番茄", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(2.dp))
                Text("$todayMin 分钟", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Box(
                    Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Box(
                        Modifier.fillMaxWidth(todayPct / 100f).height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(MaterialTheme.colorScheme.primary)
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "目标 $FOCUS_TARGET_MIN 分钟 · 已完成 $todayPct%",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            PaneSectionBlock("近 7 天") {
                Row(Modifier.fillMaxWidth().height(96.dp), verticalAlignment = Alignment.Bottom) {
                    weekData.forEach { (day, _, minutes) ->
                        Column(
                            Modifier.weight(1f).fillMaxHeight(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Bottom,
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth(0.5f)
                                    .height((96 * minutes / weekMax).dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(MaterialTheme.colorScheme.primary)
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "$day", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (!hasWeek) {
                    Text(
                        "近 7 天还没有专注记录",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }

            // 一格一标题 + **同一个**矩形里四格并排（细竖线分隔）
            PaneTitleRow("本周概览")
            PaneStatRow(
                listOf(
                    "$weekTotal" to "分钟合计",
                    "$weekAvg" to "日均",
                    "$doneCount" to "番茄",
                    "$streak" to "连续天",
                )
            )

            PaneSectionBlock(
                "接下来要做",
                titleTrailing = {
                    Text(
                        "去计划页 ›", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable(onClick = onOpenPlan),
                    )
                },
            ) {
                Text("今日", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(4.dp))
                if (todaySched.isEmpty() && todayTodos.isEmpty()) {
                    Text(
                        "今天没有待办或日程",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
                todaySched.forEach { e ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                        val iso = e.optString("startIso")
                        Text(
                            if (iso.length >= 16) iso.drop(11).take(5) else "全天",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.width(46.dp),
                        )
                        Text(
                            e.optString("title"), style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                todayTodos.forEach { e ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.size(8.dp).clip(CircleShape).background(
                                if (e.optString("status") == "done") MaterialTheme.colorScheme.outlineVariant
                                else MaterialTheme.colorScheme.primary
                            )
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            e.optString("title"), style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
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
