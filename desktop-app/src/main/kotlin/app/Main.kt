package app

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MenuBook
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import app.shell.AppLockGate
import app.shell.HotkeyManager
import app.shell.InstanceLock
import app.shell.SubprocessRunner
import app.shell.TrayController
import app.ai.ShellWiring
import app.ui.AppTheme
import app.ui.CapsuleWindow
import app.ui.ChatPane
import app.ui.common.Motion
import io.github.m0use001.planability.desktop.core.DesktopPaths
import io.github.m0use001.planability.desktop.core.agents.ToolLoop
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.system.exitProcess

/**
 * P0 壳主入口（接 :desktop-core 真内核）。
 *
 * 启动顺序（每步都是验收门观测点，别调换）：
 *  1. 实例互斥（文件锁毫秒级先行 + 旧壳探测异步）
 *  2. 托盘
 *  3. 全局热键（失败降级到托盘菜单）
 *  4. 主窗（读真实数据）+ 胶囊窗
 *
 * `-Dapp.selftest=1`：只跑自检打印后退出（CI/验收用）。
 */
private val T0 = System.nanoTime()

fun main(args: Array<String>) {
    // ---- 1. 实例互斥 ----
    val lock = InstanceLock.tryAcquireAt(DesktopPaths.instanceLockFile(), checkElectron = false)
    when (lock) {
        is InstanceLock.Result.Acquired -> {}
        InstanceLock.Result.AlreadyRunning -> {
            System.err.println("ALREADY_RUNNING: 本壳已有实例在运行（数据目录单写者契约）")
            exitProcess(2)
        }
        is InstanceLock.Result.ElectronRunning -> {
            System.err.println("ELECTRON_RUNNING: ${lock.processName} 正在运行。两壳同时写库会损坏数据，请先关闭它。")
            exitProcess(3)
        }
        is InstanceLock.Result.Failed -> {
            System.err.println("LOCK_FAILED: ${lock.reason}")
            exitProcess(4)
        }
    }
    Runtime.getRuntime().addShutdownHook(Thread {
        runCatching { lock.lock.release(); lock.channel.close() }
    })
    InstanceLock.probeElectronAsync { r ->
        if (r != null) {
            System.err.println("ELECTRON_RUNNING_LATE: $r 在运行，本壳退出（尚未触碰数据文件）")
            exitProcess(3)
        }
    }

    if (System.getProperty("app.selftest") == "1") {
        runSelfTest()
        exitProcess(0)
    }
    if (System.getProperty("app.e2e") == "1") {
        runE2e()
        exitProcess(0)
    }
    if (System.getProperty("app.memE2e") == "1") {
        runMemE2e()
        exitProcess(0)
    }

    // M1：全链接线（JsonStore + ai.db 认领 + 40 工具 + 审批 + 模型槽 + ToolLoop + AgentManager）
    val wiring = runBlocking { ShellWiring.create() }
    Runtime.getRuntime().addShutdownHook(Thread { wiring.close() })
    // 外观偏好（明暗/拼色方案）：开窗前读好，AppTheme 读快照、改完即生效
    app.ui.theme.ThemePrefs.load()
    // 屏幕时间采集（首页评分的屏幕项数据源；5s 一次只读前台窗口查询）
    app.shell.ScreenTimeTracker.start()

    // 应用锁（第二十二批，手机 MainActivity 同语义）：启动读 config.json lockEnabled/lockPin，
    // 锁着就先过 PIN 门再进 MainPage。设置页改锁 = 下次启动生效（手机同为重启后才锁）。
    // 出图（TabletShot）/自检走独立入口直渲 MainPage，不经本门。
    val lockCfg = runCatching {
        org.json.JSONObject(java.io.File(DesktopPaths.appRoot(), "config.json").readText(Charsets.UTF_8))
    }.getOrDefault(org.json.JSONObject())
    val lockPin = lockCfg.optString("lockPin", "")
    val needLock = lockCfg.optBoolean("lockEnabled", false) && lockPin.isNotEmpty()

    val hotkeys = HotkeyManager()
    var showCapsule by mutableStateOf(false)
    var mainVisible by mutableStateOf(true)

    val tray = TrayController(
        onShowMain = { mainVisible = true },
        onQuit = { trayRef?.uninstall(); exitProcess(0) },
    )
    trayRef = tray
    val trayOk = tray.install()

    val showCapsuleAction = { showCapsule = true; Unit }
    val showMainAction = { mainVisible = true; Unit }
    val hk1 = hotkeys.register("唤起主窗", HotkeyManager.MOD_CTRL_SHIFT, HotkeyManager.VK_F9, showMainAction)
    val hk2 = hotkeys.register("唤起胶囊", HotkeyManager.MOD_CTRL_SHIFT, HotkeyManager.VK_F10, showCapsuleAction)
    hotkeys.startMessageLoop()
    println("HOTKEY_RESULT ctrl+shift+F9=$hk1 ctrl+shift+F10=$hk2")
    if (hk1 !is HotkeyManager.Outcome.Ok || hk2 !is HotkeyManager.Outcome.Ok) {
        println("HOTKEY_DEGRADED: 未抢到的键已降级到托盘菜单/窗口内入口（不崩溃、不静默）")
    }

    application {
        // 会话级一次解锁（手机 MainActivity 同语义）：锁着时隐藏窗口再唤起仍要输 PIN，
        // 解锁后本进程内不再问。状态放 application 直下——不随 Window 子树销毁。
        var unlocked by remember { mutableStateOf(!needLock) }
        if (mainVisible) {
            // 窗口长宽比自由（2026-12-19 用户拍板）：不锁比例，只设下限 640×480dp
            //（再小 Rail 80dp + 板缝画不下）；尺寸/位置持久化到 compose-window.properties，
            // 用户拖出来的比重启后保留。APP_WIN_W/H 诊断通道仍优先（出图/测试用）。
            val geomFile = File(DesktopPaths.appRoot(), "compose-window.properties")
            val savedGeom = remember { app.shell.WindowGeomStore.load(geomFile) }
            val savedDpi = remember { java.awt.Toolkit.getDefaultToolkit().screenResolution }
            val startW = System.getenv("APP_WIN_W")?.toIntOrNull()
                ?: savedGeom?.let { (it.widthPx * 96 / savedDpi).coerceAtLeast(app.shell.WindowGeomStore.MIN_PX) }
                ?: 1000
            val startH = System.getenv("APP_WIN_H")?.toIntOrNull()
                ?: savedGeom?.let { (it.heightPx * 96 / savedDpi).coerceAtLeast(app.shell.WindowGeomStore.MIN_H_PX) }
                ?: 700
            val winState = rememberWindowState(
                width = startW.dp,
                height = startH.dp,
                position = savedGeom?.let {
                    androidx.compose.ui.window.WindowPosition.Absolute(it.x.dp, it.y.dp)
                } ?: androidx.compose.ui.window.WindowPosition.PlatformDefault,
            )
            Window(
                onCloseRequest = { mainVisible = false },
                state = winState,
                // 窗口/任务栏图标 = 应用正式图标（与打包 exe 图标 desktop/resources/icon.png 同源；
                // 此前没设 icon → 标题栏是 Compose 默认小鸟图标，用户点名「图标要统一」，第十四批）
                icon = androidx.compose.ui.res.painterResource("icon.png"),
                title = "Planability",
            ) {
                AppTheme {
                    val awtWindow = window
                    LaunchedEffect(Unit) {
                        withFrameNanos { }
                        // 自由长宽比下限（AWT 层）：拖不过 640×480dp 对应像素
                        awtWindow.minimumSize = java.awt.Dimension(
                            app.shell.WindowGeomStore.MIN_PX * savedDpi / 96,
                            app.shell.WindowGeomStore.MIN_H_PX * savedDpi / 96,
                        )
                        // 顶部深色标题栏（用户 12-19「顶部突兀」）：白色系统标题条盖深色内容=突兀白带
                        app.shell.DarkTitleBar.apply(awtWindow)
                        println("FIRST_FRAME_MS=" + (System.nanoTime() - T0) / 1_000_000)
                    }
                    // 几何落盘：尺寸/位置变化防抖 800ms 写一次（拖拽过程不狂写盘）。
                    // 启动时不写（首个发射值=启动状态，与磁盘一致，写了也是白写）。
                    LaunchedEffect(winState) {
                        var first = true
                        snapshotFlow {
                            Triple(winState.size.width, winState.size.height, winState.position)
                        }.collect {
                            if (first) { first = false; return@collect }
                            kotlinx.coroutines.delay(800)
                            val p = awtWindow
                            if (p.isVisible && p.extendedState != java.awt.Frame.ICONIFIED) {
                                val loc = p.locationOnScreen
                                app.shell.WindowGeomStore.save(
                                    geomFile,
                                    app.shell.WindowGeom(
                                        widthPx = (winState.size.width.value * savedDpi / 96).toInt(),
                                        heightPx = (winState.size.height.value * savedDpi / 96).toInt(),
                                        x = loc.x, y = loc.y,
                                    ),
                                )
                            }
                        }
                    }
                    if (unlocked) MainPage(wiring = wiring)
                    else AppLockGate(pin = lockPin) { unlocked = true }
                }
            }
        }
        if (showCapsule) {
            AppTheme {
                // 锁着时胶囊同样过门（胶囊显示专注计时 = 信息面，手机锁着整个 app 都不露出）
                if (unlocked) {
                    CapsuleWindow(
                        onClose = { showCapsule = false },
                        persistFile = File(DesktopPaths.appRoot(), "compose-capsule.properties"),
                    )
                } else {
                    AppLockGate(pin = lockPin) { unlocked = true }
                }
            }
        }
    }

    hotkeys.stop()
    tray.uninstall()
}

private var trayRef: TrayController? = null

/** 一级页签（对齐手机端平板形态：同 6 tab、同图标、同选中语义 = primaryContainer 指示）。 */
private val RAIL_TABS = listOf(
    Triple("home", "首页", Icons.Rounded.Home),
    Triple("plan", "计划", Icons.Rounded.CalendarMonth),
    Triple("focus", "专注", Icons.Rounded.Timer),
    Triple("notes", "笔记", Icons.Rounded.MenuBook),
    Triple("info", "信息", Icons.Rounded.Info),
    Triple("profile", "我的", Icons.Rounded.Person),
)

@Composable
internal fun MainPage(
    wiring: app.ai.ShellWiring,
    initialPage: String? = null,
    initialInfoSub: String? = null,
    initialProfileSub: app.ui.profile.ProfileSub? = null,
) {
    // 2026-12-19 对齐手机端平板形态：左 NavigationRail（6 tab，图标+标签）+ 信息 tab 内抽屉子页。
    // 原验收骨架卡片（壳层/数据层/工具对账）全下——用户点名「这不像能用的软件」。
    // [initialPage]/[initialInfoSub]：离屏出图（app.tools.TabletShot）逐页渲染用；null = 读 APP_PAGE 诊断通道。
    //
    // 切页动效（2026-12-19 夜 phone-c，逐行移植手机 `app/NavShell.kt` v68/v71 语义）：
    //  - 六个一级页常驻在 VerticalPager 里（beyondViewportPageCount = 页数）——「框不动、内容动」，
    //    切页 = 纵向抽纸条，途经页真实渲染；离开的页不销毁（页内子页/滚动位置都活着）；
    //  - Rail 点按 = `slideSwitchTo`：相邻页走 `Motion.pageSlide()` 弹簧（临界阻尼零过冲）；
    //    跨多页走**自驱匀速滚动**（emphasizedEasing=(0.2,0,0,1)、180+90×跨页数 封顶 560ms）——
    //    不用 `animateScrollToPage` 跨多页（它会先瞬移到相邻页再慢滑，手机 2026-11-25 实测定位）；
    //  - 内容里的跨 tab 跳转（首页快捷/搜索、搜索命中笔记）= `fadeSwitchTo`（quickEffects 整层淡出→瞬移→淡入）；
    //  - `userScrollEnabled = false`（手机十三期：一级界面不做手势滑动切换）。
    val envPage = initialPage ?: System.getProperty("app.page") ?: System.getenv("APP_PAGE") ?: "info"
    val infoSubKeys = app.ui.info.INFO_SUB_KEYS
    val startKey = if (envPage in infoSubKeys || initialInfoSub != null) "info" else envPage
    val startIdx = RAIL_TABS.indexOfFirst { it.first == startKey }.let { if (it < 0) 0 else it }
    var infoSub by remember { mutableStateOf(initialInfoSub ?: if (envPage in infoSubKeys) envPage else "chat") }
    var selectedTab by remember { mutableIntStateOf(startIdx) }
    // 全屏日历（第十九批）：首页「日历」快捷卡打开，覆盖在 pager 之上，返回键收起
    var calendarOpen by remember { mutableStateOf(System.getenv("TABLETSHOT_OPEN_CALENDAR") == "1") }

    val scope = rememberCoroutineScope()
    val pagerState = androidx.compose.foundation.pager.rememberPagerState(
        initialPage = startIdx, pageCount = { RAIL_TABS.size },
    )
    val pageAlpha = remember { Animatable(1f) }
    var pagePx by remember { mutableIntStateOf(0) }
    var slideJob by remember { mutableStateOf<Job?>(null) }
    var fadeJob by remember { mutableStateOf<Job?>(null) }

    fun fadeSwitchTo(idx: Int) {
        if (idx !in RAIL_TABS.indices) return
        selectedTab = idx
        fadeJob?.cancel(); slideJob?.cancel()
        fadeJob = scope.launch {
            pageAlpha.animateTo(0f, Motion.quickEffects())
            pagerState.scrollToPage(idx)
            pageAlpha.animateTo(1f, Motion.quickEffects())
        }
    }

    fun slideSwitchTo(idx: Int) {
        if (idx !in RAIL_TABS.indices) return
        selectedTab = idx
        slideJob?.cancel(); fadeJob?.cancel()
        slideJob = scope.launch {
            // 上一次 fade 若停在半透明，先归位，别让滑动过程整层发灰
            if (pageAlpha.value < 1f) pageAlpha.animateTo(1f, Motion.quickEffects())
            val dist = kotlin.math.abs(idx - pagerState.currentPage)
            if (dist <= 1 || pagePx <= 0) {
                pagerState.animateScrollToPage(idx, animationSpec = Motion.pageSlide())
            } else {
                val startPages = pagerState.currentPage + pagerState.currentPageOffsetFraction
                val distPages = idx - startPages
                val durationMs = (180 + 90 * dist).coerceAtMost(560)
                val px = pagePx.toFloat()
                val easing = Motion.emphasizedEasing
                pagerState.scroll {
                    var last = 0f
                    val t0 = withFrameNanos { it }
                    while (true) {
                        val t = withFrameNanos { it }
                        val p = ((t - t0) / (durationMs * 1_000_000f)).coerceIn(0f, 1f)
                        val pos = distPages * easing.transform(p)
                        scrollBy((pos - last) * px)
                        last = pos
                        if (p >= 1f) break
                    }
                }
            }
        }
    }

    fun goTab(key: String) = fadeSwitchTo(RAIL_TABS.indexOfFirst { it.first == key }.coerceAtLeast(0))

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Row(Modifier.fillMaxSize()) {
            androidx.compose.material3.NavigationRail(
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ) {
                RAIL_TABS.forEachIndexed { idx, (key, label, icon) ->
                    androidx.compose.material3.NavigationRailItem(
                        selected = selectedTab == idx,
                        onClick = { slideSwitchTo(idx) },
                        icon = { androidx.compose.material3.Icon(icon, contentDescription = label) },
                        label = { Text(label) },
                        colors = androidx.compose.material3.NavigationRailItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            selectedTextColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                    )
                }
            }
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .graphicsLayer { alpha = pageAlpha.value }
                    .onSizeChanged { pagePx = it.height },
            ) {
                androidx.compose.foundation.pager.VerticalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                    userScrollEnabled = false,
                    beyondViewportPageCount = RAIL_TABS.size,
                ) { idx ->                    when (RAIL_TABS[idx].first) {
                        "home" -> app.ui.home.HomePane(
                            wiring.store, Modifier.fillMaxSize(),
                            // 右板「快捷」两行 = 内容里的跨 tab 跳转（手机同语义：走 quick fade，不是抽纸条）
                            onOpenFocus = { goTab("focus") }, onOpenPlan = { goTab("plan") },
                            // 「日历」快捷卡 = 打开全屏月历（第十九批，此前只跳计划 tab 名不副实）
                            onOpenCalendar = { calendarOpen = true },
                            // 板头搜索钮 = 手机同款（跳信息 tab 的搜索页）
                            onOpenSearch = { infoSub = "search"; goTab("info") },
                        )
                        "plan" -> app.ui.plan.PlanPane(wiring.store, Modifier.fillMaxSize())
                        "focus" -> app.ui.focus.FocusPane(wiring.store, Modifier.fillMaxSize(), onOpenPlan = { goTab("plan") })
                        "notes" -> app.ui.notes.NotesPane(
                            wiring.store, Modifier.fillMaxSize(),
                            // 语义路（第十七批：问笔记第三路；null = 纯词面，板内如实标注）
                            semantic = wiring.semanticKb,
                        )
                        "profile" -> app.ui.profile.ProfilePane(wiring, Modifier.fillMaxSize(), initialSub = initialProfileSub)
                        else -> app.ui.info.InfoTabPane(
                            wiring, initialSub = infoSub, modifier = Modifier.fillMaxSize(),
                            onOpenTab = { goTab(it) },
                        )
                    }
                }
                // 全屏日历覆盖层（第十九批）：AnimatedContent 从右推入，返回键/返回钮收起
                androidx.compose.animation.AnimatedContent(
                    targetState = calendarOpen,
                    transitionSpec = { app.ui.common.subPageTransitionSpec(targetState) },
                    label = "calendar-overlay",
                    modifier = Modifier.fillMaxSize(),
                ) { open ->
                    if (open) {
                        app.ui.home.CalendarPane(wiring.store, Modifier.fillMaxSize(), onBack = { calendarOpen = false })
                    }
                }
            }
        }
    }
}

/** 自检：不开 GUI，验壳层机制 + 内核数据层（真实数据目录只读）。 */
private fun runSelfTest() {    println("SELFTEST_BEGIN")
    println("DATA_DIR=" + DesktopPaths.dataDir().absolutePath)
    println("AI_DB=" + DesktopPaths.aiDbFile().absolutePath)

    // 数据层：走内核 JsonStore（不是自己实现的读取器）
    runCatching {
        val store = io.github.m0use001.planability.desktop.core.store.JsonStore(DesktopPaths.dataDir())
        var total = 0
        listOf(
            "schedules", "todos", "notes", "notebooks", "memories",
            "projects", "assistants", "memory_scenes", "persona", "evidence", "plans",
        ).forEach { c ->
            val n = runCatching { store.live(c).size }.getOrDefault(0)
            total += n
            println("JSONSTORE_COUNT_${c.uppercase()}=$n")
        }
        println("JSONSTORE_TOTAL=$total")
    }.onFailure { println("JSONSTORE_FAILED=${it.message}") }

    // ai.db：走内核认领入口（suspend + 幂等）
    runCatching {
        runBlocking {
            val db = io.github.m0use001.planability.desktop.core.db.AiDbFactory.openAdopted(DesktopPaths.aiDbFile().toPath())
            println("AIDB_OPENED=true")
            db.close()
        }
    }.onFailure { println("AIDB_FAILED=${it.message}") }

    val hotkeys = HotkeyManager()
    println("HOTKEY_A=${hotkeys.register("selftest-a", HotkeyManager.MOD_CTRL_SHIFT, HotkeyManager.VK_F9) {}}")
    println("HOTKEY_B=${hotkeys.register("selftest-b", HotkeyManager.MOD_CTRL_SHIFT, HotkeyManager.VK_F10) {}}")
    hotkeys.stop()

    val runner = SubprocessRunner()
    println("WHERE_CMD=${runner.locate("cmd.exe") ?: "none"}")
    println("UPDATER_NEWER=" + app.shell.SelfUpdateManager.isNewer("1.2.0", "1.1.9"))
    println("SELFTEST_END")
}

/**
 * M1 无头全链验收（`-Dapp.e2e=1`）：真模型（8081 本地槽）走与 UI 完全相同的
 * AgentManager.submitPrimary 路径，两句话——
 * ①「现在几点」触发 now 工具（AUTO 免审批）；②「记一条待办」触发 todo_create（CONFIRM，
 * e2e 里自动 ALLOW_ONCE）。打印流事件 + 落库结果 = 「问数据→看结果→审批→落库」证据。
 */
private fun runE2e() {
    runBlocking {
        // 数据重定向到临时目录：全链验收不污染真实业务库（AGENTS §4 纪律）
        val tmp = java.nio.file.Files.createTempDirectory("m1e2e").toFile()
        val dbPath = tmp.resolve("ai.db").toPath()
        java.nio.file.Files.createFile(dbPath)
        // 先 open() + 真跑 query 触发 Room 建表，再走 create() 的认领路径
        // （build() 惰性：不 query 不建表；0 字节直接 adopt → no such table: agents）
        run {
            val d = io.github.m0use001.planability.desktop.core.db.AiDbFactory.open(dbPath)
            runBlocking { d.agents().all() }
            d.close()
        }
        val w = ShellWiring.create(dataDir = tmp, aiDbPath = dbPath)
        println("E2E_MODE=${if (w.localMode) "local" else "remote"} DATA_DIR=$tmp")
        val agent = w.ensureDefaultAgent()
        val sessionId = "sess_e2e_" + System.currentTimeMillis()

        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
        launch {
            w.manager.observe.collect { ev ->
                if (ev is io.github.m0use001.planability.desktop.core.agents.AgentEvent.RunDone) {
                    println("E2E_RUNDONE ok=${ev.ok} ms=${ev.ms} error=${ev.error ?: "-"} result=${ev.result?.take(200) ?: "-"}")
                    done.complete(Unit)
                }
            }
        }
        launch {
            w.turnEvents.collect { ev ->
                when (ev) {
                    is ToolLoop.TurnEvent.Text -> print(ev.value)
                    is ToolLoop.TurnEvent.ToolStarted -> println("E2E_TOOL ${ev.name} args=${ev.argsJson.take(120)}")
                    is ToolLoop.TurnEvent.ToolFinished -> println(" E2E_TOOLDONE ${ev.name} ok=${ev.ok}")
                    is ToolLoop.TurnEvent.Done -> println("\nE2E_TURN_DONE text=[${ev.finalText.take(120)}]")
                    is ToolLoop.TurnEvent.Reasoning -> println("E2E_EV Reasoning len=${ev.value.length}")
                    is ToolLoop.TurnEvent.Context -> println("E2E_CONTEXT total=${ev.manifest.total} rows=${ev.manifest.rows.size} tier=${ev.manifest.tier}")
                    is ToolLoop.TurnEvent.Compacted -> println("E2E_EV Compacted ${ev.tier}")
                    is ToolLoop.TurnEvent.Aborted -> println("E2E_EV Aborted ${ev.reason}")
                }
            }
        }

        // 诊断：直连本地通道（绕过 ToolLoop，逐事件打印）
        run {
            val localUrl = app.ai.ShellWiring.resolveLocalUrl()
            if (localUrl != null) {
                val mc = app.ai.LocalInferenceClient(localUrl, System.getenv("PLANABILITY_LOCAL_MODEL_KEY") ?: "sk-local")
                val body = org.json.JSONObject()
                    .put("model", "lfm25")
                    .put("stream", true)
                    .put("max_tokens", 20)
                    .put("messages", org.json.JSONArray().put(
                        org.json.JSONObject().put("role", "user").put("content", "say hi in three words")))
                val raw = mutableListOf<String>()
                mc.stream(body).collect { raw += it.toString().take(80) }
                println("E2E_RAW_STREAM=${raw.size} first=${raw.take(6)}")
                // 带 tools 的版本（复现 loop 的请求形状）
                val tools = org.json.JSONArray().put(org.json.JSONObject()
                    .put("type", "function")
                    .put("function", org.json.JSONObject()
                        .put("name", "now").put("description", "get current time")
                        .put("parameters", org.json.JSONObject().put("type", "object").put("properties", org.json.JSONObject()))))
                val body2 = org.json.JSONObject()
                    .put("model", "lfm25")
                    .put("stream", true)
                    .put("max_tokens", 40)
                    .put("tools", tools)
                    .put("messages", org.json.JSONArray()
                        .put(org.json.JSONObject().put("role", "system").put("content", "你是助手，可以调用工具。"))
                        .put(org.json.JSONObject().put("role", "user").put("content", "what time is it now")))
                val raw2 = mutableListOf<String>()
                mc.stream(body2).collect { raw2 += it.toString().take(80) }
                println("E2E_RAW_STREAM_TOOLS=${raw2.size} evs=${raw2.take(8)}")

                // 复刻 loop 的 body（ToolCatalog 真 schema，13 个 Core 工具）→ 客户端层事件
                val cat = io.github.m0use001.planability.desktop.core.tools.ToolCatalog.all()
                val coreNames = setOf(
                    "now", "schedule_query", "schedule_create", "schedule_delete",
                    "todo_query", "todo_create", "todo_edit", "todo_complete", "todo_delete",
                    "note_create", "memory_search", "memory_add", "data_history")
                val tools3 = org.json.JSONArray()
                cat.filter { it.name in coreNames }.forEach { d ->
                    tools3.put(org.json.JSONObject(d.toJsonSchema().toString()))
                }
                val body3 = org.json.JSONObject()
                    .put("messages", org.json.JSONArray()
                        .put(org.json.JSONObject().put("role", "system").put("content", "你是助手，可以调用工具。"))
                        .put(org.json.JSONObject().put("role", "user").put("content", "现在几点了")))
                    .put("tools", tools3)
                println("E2E_BODY3_LEN=${body3.toString().length} tools=${tools3.length()}")
                println("E2E_SCHEMA_SAMPLE=${tools3.getJSONObject(0)}")
                val raw3 = mutableListOf<String>()
                mc.stream(body3).collect { raw3 += it.toString().take(80) }
                println("E2E_RAW_STREAM_CAT=${raw3.size} evs=${raw3.take(8)}")

                // 对照：同 13 工具，description 截到第一句（「。适用场景：」前）——
                // 验证「真 schema 长描述让 3B 摆烂」假设（2026-12-09 e2e 实锤链）。
                val tools4 = org.json.JSONArray()
                for (i in 0 until tools3.length()) {
                    val t = org.json.JSONObject(tools3.getJSONObject(i).toString())
                    val f = t.optJSONObject("function")
                    if (f != null) {
                        f.put("description", f.optString("description").split("。适用场景").first())
                        f.put("parameters", compactParamDesc(f.optJSONObject("parameters")))
                    }
                    tools4.put(t)
                }
                val body4 = org.json.JSONObject(body3.toString())
                    .put("tools", tools4)
                println("E2E_BODY4_LEN=${body4.toString().length}")
                val raw4 = mutableListOf<String>()
                mc.stream(body4).collect { raw4 += it.toString().take(80) }
                println("E2E_RAW_STREAM_COMPACT=${raw4.size} evs=${raw4.take(8)}")

                // 消融：1 个真 schema / 5 个真 schema（数量 vs 内容二分）
                val body5 = org.json.JSONObject(body3.toString())
                    .put("tools", org.json.JSONArray().put(tools3.getJSONObject(0)))
                val raw5 = mutableListOf<String>()
                mc.stream(body5).collect { raw5 += it.toString().take(80) }
                println("E2E_REAL1=${raw5.size} evs=${raw5.take(6)}")
                val tools6 = org.json.JSONArray()
                for (i in 0 until minOf(5, tools3.length())) tools6.put(tools3.getJSONObject(i))
                val body6 = org.json.JSONObject(body3.toString()).put("tools", tools6)
                val raw6 = mutableListOf<String>()
                mc.stream(body6).collect { raw6 += it.toString().take(80) }
                println("E2E_REAL5=${raw6.size} evs=${raw6.take(6)}")
            }
        }

        // 诊断 2：ToolLoop 直调（绕 AgentManager，看 loop 层每个事件）
        run {
            val agent0 = w.ensureDefaultAgent()
            val seen = mutableListOf<String>()
            w.loop.run(agent0, "sess_diag", "say hi in three words").collect { ev ->
                seen += ev.toString().take(100)
            }
            println("E2E_LOOP_EVENTS=${seen.size} ${seen.take(8)}")
        }

        // 诊断 3：loop + 13 工具（CoreTools 家族）→ 证明 loop 链路本身通（107 全集是模型能力问题）
        run {
            val agent0 = w.ensureDefaultAgent()
            val ex2 = io.github.m0use001.planability.desktop.core.tools.ToolExecutor(
                w.store, io.github.m0use001.planability.desktop.core.tools.ApprovalPolicy("confirm"))
            io.github.m0use001.planability.desktop.core.tools.CoreTools(w.store).registerAll(ex2)
            ex2.setApprovalHandler { io.github.m0use001.planability.desktop.core.tools.ToolExecutor.Decision.ALLOW_ONCE }
            val loop2 = ToolLoop(w.provider, ex2)
            val seen2 = mutableListOf<String>()
            loop2.run(agent0, "sess_diag2", "what time is it now").collect { ev ->
                seen2 += ev.toString().take(110)
            }
            println("E2E_LOOP13_EVENTS=${seen2.size} ${seen2.take(10)}")
        }

        // ① 读链路（now 免审批）
        println("E2E_Q1=现在几点？")
        w.manager.submitPrimary(agent.id, sessionId, "现在几点？")
        kotlinx.coroutines.withTimeoutOrNull(90_000) { done.await() }
        println("E2E_TODOS_AFTER_Q1=${w.store.live("todos").size}")

        // ② 写链路（todo_create 弹审批 → e2e 自动放行）
        val done2 = kotlinx.coroutines.CompletableDeferred<Unit>()
        launch {
            w.manager.observe.collect { ev ->
                if (ev is io.github.m0use001.planability.desktop.core.agents.AgentEvent.RunDone) done2.complete(Unit)
            }
        }
        w.executor.setApprovalHandler { req ->
            println("E2E_APPROVAL tool=${req.tool} title=${req.title} danger=${req.danger} -> ALLOW_ONCE")
            io.github.m0use001.planability.desktop.core.tools.ToolExecutor.Decision.ALLOW_ONCE
        }
        println("E2E_Q2=帮我记一条待办：明天 18:00 验收 M1 全链")
        w.manager.submitPrimary(agent.id, sessionId, "帮我记一条待办：明天 18:00 验收 M1 全链")
        kotlinx.coroutines.withTimeoutOrNull(90_000) { done2.await() }
        println("E2E_TODOS_AFTER_Q2=${w.store.live("todos").size}")
        println("E2E_END")
        w.close()
    }
}

/**
 * P3 记忆抽取真模型验收（`-Dapp.memE2e=1`）：真模型（worker 槽，本地 8084）走与 UI 完全相同的
 * ShellWiring RunDone → MemoryExtractor 路径——
 * ① 第一句塞一个可抽取的用户事实（作息偏好），等 RunDone 后**后台**抽取（与 UI 一致：主回合
 *    不阻塞、失败了也不回流水面）；轮询 memories.json 直到出现该事实或超时；
 * ② 第二句纯闲聊 + 60s 节流内，验证不会对闲聊反复抽取（空也是证据，但一轮只抽一次）。
 * 打印记忆条数 + 每条 name/type/originSession = 「模型真说了话 + 真落了库」的证据。
 */
private fun runMemE2e() {
    runBlocking {
        val tmp = java.nio.file.Files.createTempDirectory("meme2e").toFile()
        val dbPath = tmp.resolve("ai.db").toPath()
        java.nio.file.Files.createFile(dbPath)
        run {
            val d = io.github.m0use001.planability.desktop.core.db.AiDbFactory.open(dbPath)
            runBlocking { d.agents().all() }
            d.close()
        }
        val w = ShellWiring.create(dataDir = tmp, aiDbPath = dbPath)
        println("MEME2E_MODE=${if (w.localMode) "local" else "remote"} DATA_DIR=$tmp")
        val agent = w.ensureDefaultAgent()
        val sessionId = "sess_meme2e_" + System.currentTimeMillis()
        val memFile = tmp.resolve("memories.json")

        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
        launch {
            w.manager.observe.collect { ev ->
                if (ev is io.github.m0use001.planability.desktop.core.agents.AgentEvent.RunDone) {
                    println("MEME2E_RUNDONE ok=${ev.ok} text=[${(ev.result ?: "").take(100)}]")
                    done.complete(Unit)
                }
            }
        }
        launch {
            w.turnEvents.collect { ev ->
                when (ev) {
                    is ToolLoop.TurnEvent.Text -> print("MEME2E_TEXT[${ev.value}]")
                    is ToolLoop.TurnEvent.Reasoning -> println("MEME2E_EV Reasoning len=${ev.value.length}")
                    is ToolLoop.TurnEvent.ToolStarted -> println(" MEME2E_EV Tool ${ev.name}")
                    is ToolLoop.TurnEvent.Compacted -> println(" MEME2E_EV Compacted ${ev.tier}")
                    is ToolLoop.TurnEvent.Aborted -> println(" MEME2E_EV Aborted=${ev.reason}")
                    is ToolLoop.TurnEvent.Done -> println(" MEME2E_EV Done len=${ev.finalText.length}")
                    else -> Unit
                }
            }
        }

        // memory_add 是 CONFIRM 档（与 Electron 同口径）：e2e 无 UI，自动放行并打印
        w.executor.setApprovalHandler { req ->
            println("MEME2E_APPROVAL tool=${req.tool} danger=${req.danger} -> ALLOW_ONCE")
            io.github.m0use001.planability.desktop.core.tools.ToolExecutor.Decision.ALLOW_ONCE
        }

        // ① 可抽取事实（**陈述句**不触发 memory_add 工具——这条链路归 MemoryExtractor 抽取，
        //    不是 memory_add 主链直写；判据要求落库记录的 originSession == 本会话）
        println("MEME2E_Q1=闲聊：我平时都在早上六点半起床去跑步，周末会睡懒觉")
        w.manager.submitPrimary(agent.id, sessionId, "闲聊：我平时都在早上六点半起床去跑步，周末会睡懒觉")
        kotlinx.coroutines.withTimeoutOrNull(120_000) { done.await() }

        // 等后台抽取落库（UI 里用户是「过一会看到记忆」，这里轮询同样路径）
        var extracted = org.json.JSONArray()
        repeat(40) {
            if (memFile.exists()) {
                val live = org.json.JSONArray(memFile.readText()).let { arr ->
                    val out = org.json.JSONArray()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        if (o.optLong("deletedAt", 0L) == 0L && o.optString("type") != "handoff") out.put(o)
                    }
                    out
                }
                if (live.length() > 0) { extracted = live; return@repeat }
            }
            Thread.sleep(3_000)
        }
        println("MEME2E_MEMORIES_AFTER_Q1=${extracted.length()}")
        for (i in 0 until extracted.length()) {
            val m = extracted.optJSONObject(i) ?: continue
            println("MEME2E_MEM name=${m.optString("name")} type=${m.optString("type")} origin=${m.optString("originSession")} body=[${m.optString("body").take(80)}]")
        }
        // 根因判据：抽取真跑了且抽中了（originSession==本会话 = MemoryExtractor 写的，不是 memory_add 主链）
        val hit = (0 until extracted.length()).any {
            val m = extracted.optJSONObject(it)
            val b = m?.optString("body", "") ?: ""
            m?.optString("originSession") == sessionId &&
                (b.contains("跑") || b.contains("六点半") || b.contains("起床"))
        }
        println(if (hit) "MEME2E_VERDICT=PASS" else "MEME2E_VERDICT=FAIL（worker 跑了但抽取没落库或 originSession 不对——模型判空/输出不合规）")
        w.close()
    }
}

/** 参数 description 同样截到第一句（对照探针用）。 */
private fun compactParamDesc(params: org.json.JSONObject?): org.json.JSONObject {
    val out = params ?: return org.json.JSONObject()
    val props = out.optJSONObject("properties") ?: return out
    props.keys().forEach { k ->
        val p = props.optJSONObject(k) ?: return@forEach
        p.put("description", p.optString("description").split("。").first())
    }
    return out
}
