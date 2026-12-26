package io.github.m0use001.planability.app

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.MenuBook
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.github.m0use001.planability.core.AppTime
import io.github.m0use001.planability.core.formatMonthDay
import io.github.m0use001.planability.core.toLocalDate
import io.github.m0use001.planability.core.HapticEngine
import io.github.m0use001.planability.core.LocalHaptics
import io.github.m0use001.planability.core.LockShellChrome
import io.github.m0use001.planability.core.ShellChrome
import io.github.m0use001.planability.core.WindowSizeClass
import io.github.m0use001.planability.core.rememberShellRailForm
import io.github.m0use001.planability.core.rememberWindowSizeClass
import io.github.m0use001.planability.data.DEFAULT_TABS
import io.github.m0use001.planability.data.Graph
import io.github.m0use001.planability.ui.common.boardFrameViewport
import io.github.m0use001.planability.ui.focus.FocusScreen
import io.github.m0use001.planability.ui.home.HomeScreen
import io.github.m0use001.planability.ui.info.InfoCenterScreen
import io.github.m0use001.planability.ui.notes.NotesScreen
import io.github.m0use001.planability.ui.plan.PlanScreen
import io.github.m0use001.planability.ui.profile.ProfileScreen
import kotlinx.coroutines.launch
import kotlin.math.abs

fun tabSpecs(): Map<String, TabSpec> = mapOf(
    "home" to TabSpec("home", "首页", Icons.Rounded.Home),
    "plan" to TabSpec("plan", "计划", Icons.Rounded.CalendarMonth),
    "focus" to TabSpec("focus", "专注", Icons.Rounded.Timer),
    "notes" to TabSpec("notes", "笔记", Icons.Rounded.MenuBook),
    "info" to TabSpec("info", "信息", Icons.Rounded.Info),
    "profile" to TabSpec("profile", "我的", Icons.Rounded.Person)
)

/**
 * 壳层导航的跨文件共享状态 —— 只放「页面自己看不见、但必须知道」的两件事。
 *
 * 背景：NavShell 用 `beyondViewportPageCount = tabs.size` 让 7 个 tab 页**常驻组合**，
 * 切 tab 只是把 pager 翻过去，离开的页并不销毁。于是：
 *  ① 页内子页（首页日历 / 倒数日管理 / 评分详情）在别的 tab 上仍然挂着：lockCount
 *     不归零（新 tab 上底栏不出现），它的 BackHandler 也还活着 —— 按返回先被这个
 *     看不见的层白吃一次，用户以为没反应；
 *  ② `Router.openXxx()` 的形状是「先切目标 tab，再由目标页开子页」，子页返回后落在
 *     目标 tab 根，发起跳转的那一层（我的 / 首页）被整层跳过。
 * 这两件事页面自己都判断不了，只能由壳层告诉它。
 */
object ShellNav {
    /**
     * 当前停在哪个一级页（tab id）。
     *
     * 只在**切页入口**写（Router 深链 / 底栏点按与拖动吸附 / 全局返回兜底），
     * 刻意不读 pagerState.currentPage —— 翻页动画期间 currentPage 会一路跳过中间页，
     * 拿过路值当"当前"会让留在原页的子页在动画途中被误关（日历刚被小组件打开就被关掉）。
     */
    var currentTab: String
        get() = tabState.value
        set(value) {
            tabState.value = value
            // 后台冻结：切页即记（UiFreeze.save 内部判开关；appScope 保证落库不随组合取消）
            if (value.isNotEmpty()) UiFreeze.save(UiFreeze.KEY_TAB, value)
            // v69b：框显隐按 tab 记账后，切页不再需要全局复位（首页多形态只写 home 自己的账）。
        }

    /** [currentTab] 的快照态本体；set 走上面的自定义 setter 顺带写冻结 KV */
    private val tabState = mutableStateOf("")

    /**
     * 跨 tab 打开子页时记下的**来源 tab**（返回不跳级用）。
     * 发起方在调 Router 之前置入，目标页在子页 onDone 里调 [returnToSourceTab] 消费；
     * 底栏手动切页时作废 —— 人已经自己换了页，"从哪来"不再有意义，留着只会误导后续返回。
     */
    var returnTab: String? = null

    /**
     * 子页关闭时调用：返回**先回来源 tab**，不落在目标 tab 根。
     * 没记过来源、或来源就是自己这一层时什么都不做。
     *
     * @param self 子页所在的 tab id（信息页子页传 "info"）
     */
    fun returnToSourceTab(self: String) {
        val src = returnTab ?: return
        returnTab = null
        if (src != self) Router.targetTab = src
    }
}

@Composable
fun AppShell() {
    val settings by Graph.settings.snapshot.collectAsState()
    val visible = settings.visibleTabs.ifEmpty { DEFAULT_TABS }
    val specs = tabSpecs()
    // 文件页签撤除（2026-10-24 用户拍板）：文件功能并入信息页文件库（InfoCenter 的
    // showFileLibrary），同步中心入口移信息首页胶囊；tabSpecs 已无 "files"，存量设置里的
    // files 由 mapNotNull 自然丢弃，排序屏宇宙同步收窄。FilesScreen 源码暂留未删（B 线属地）。
    // 笔记若被排序屏隐藏仍常驻 pager：深链/小组件的 "notes" 目标不死。
    val tabs = visible.mapNotNull { specs[it] } +
        listOf("notes").filter { it !in visible }.mapNotNull { specs[it] }
    val barTabs = visible.mapNotNull { specs[it] }
    val scope = rememberCoroutineScope()
    val pagerState = rememberPagerState(pageCount = { tabs.size })
    var baseTab by remember { mutableStateOf(0) }
    // v16.2 底栏滑切吸附式跟手：记录拖动中已翻到的页与其滑动动画，跨按钮边界时带动画翻页
    var dragPage by remember { mutableIntStateOf(-1) }
    var dragAnimJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    // 切页动效现状（2026-11-21 v68「纸条导航」用户拍板，覆盖 2026-10-29 的横滑拍板）：
    // - **底栏/Rail 点按 = 纵向滑动跨越中间页**（slideSwitchTo）——壳层是「相框」，
    //   七个一级页是压在框下的长纸条，切页 = 抽纸条上下动：Rail 上方的 tab 内容向下让位，
    //   下方的向上让位（VerticalPager 的语义天然如此）；
    // - **深链 / 返回兜底 / 内容里的跨 tab 跳转 = top-level quick fade**（fadeSwitchTo）：
    //   这些不是用户手动抽纸条，纵滑会让"跳转"看起来像翻书；
    // - **「按住拖动切页」手势**（用户 2026-10-23 定制）保留，路径仍走 pager 跟手 + 吸附
    //   （v68 起拖动方向随 pager 变为纵向）。
    // pager 本体不动（7 页常驻的状态保持机制不变），fade 只作用在包裹层 alpha 上。
    val pageAlpha = remember { Animatable(1f) }
    var fadeJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    fun fadeSwitchTo(pagerIdx: Int) {
        fadeJob?.cancel()
        fadeJob = scope.launch {
            pageAlpha.animateTo(0f, io.github.m0use001.planability.ui.common.Motion.quickEffects())
            pagerState.scrollToPage(pagerIdx)
            pageAlpha.animateTo(1f, io.github.m0use001.planability.ui.common.Motion.quickEffects())
        }
    }

    /**
     * 底栏/Rail 点按切页 = **纵向滑动跨越中间页**（v68「纸条导航」，2026-11-21 用户拍板，
     * 覆盖 2026-10-29 的横滑要求）："框不动、内容动"——壳层是相框，tab 页是压在框下的
     * 长纸条，切页抽纸条上下动；跨过的中间页真实渲染（七页常驻），长距离抽动不空白。
     *
     * 实现就是 pager 自己的 `animateScrollToPage` —— 7 页常驻组合（beyondViewportPageCount），
     * 途经的每一页都真实渲染，手指看到的确实是中间界面而不是空白。
     *
     * ## 非线性（2026-10-29 用户第二条：「切换动画改成非线性动画」；2026-11-08 拍板 tween→弹簧）
     * 最早一版是"每跨一页固定 +180ms"：时长与距离成正比 = 全程**匀速**，像被平推过去。
     * 二版改 tween+emphasized 曲线（起手快收尾长减速）+ 分段加时。**三版（现状）= 弹簧**
     * （[Motion.pageSlide]，临界阻尼零过冲）：
     * - 弹簧按物理积分，天然满足"长距离靠初速快解决、不靠拉长时间"——分段加时公式退役；
     * - 刚度与 standard 档同源（380），短距离沉降 ≈200ms、与 tween 版量级一致；
     * - **临界阻尼（零过冲）是页级专属**：过冲意味着先滑过头、露出隔壁页边缘再弹回来，
     *   整屏切换会显得不稳——与元素级（胶囊/行）的轻过冲刻意不同。
     *
     * 与 fadeSwitchTo 并存：深链/返回兜底仍是 quick fade（那两处不是用户手动横移，
     * 且深链常从冷启动来，横滑会让"跳转"看起来像翻书）。
     */
    var slideJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // 跨页自驱匀速滚动用的「一页 = 多少 px」（pager onSizeChanged 现场量，见 pagerFadeModifier）
    var pagerPagePx by remember { mutableStateOf(0) }
    fun slideSwitchTo(pagerIdx: Int) {
        slideJob?.cancel()
        fadeJob?.cancel()
        slideJob = scope.launch {
            // 上一次 fade 若停在半透明，先归位，别让滑动过程整层发灰
            if (pageAlpha.value < 1f) pageAlpha.animateTo(1f, io.github.m0use001.planability.ui.common.Motion.quickEffects())
            // v71（2026-11-21 用户「跨大幅度页面跳转也要做好动画，中间所有跳过的界面都要画出来」）：
            // 相邻页 = 弹簧（pageSlide，落位手感不变）；跨多页 = **自驱匀速滚动**（见下）。
            //
            // 2026-11-25 真凶定位 + 终态：跨多页**不许走 animateScrollToPage**——
            // Pager 的该 API 在 |距离|>1 时会**先把视口瞬移到相邻页**再对剩余距离跑
            // animationSpec，用户实测（五轮参数怎么调都一样）「点击底部菜单栏，立马跳到
            // 前一个页面，然后超慢速滑动到目标页面」——这个「立马跳一页」就是预瞬移，
            // 与缓动/时长无关。修=自己在 pagerState.scroll{} 里按帧驱动**全距离**滚动
            // （emphasized 缓动曲线、时长 180ms+90ms/跨页封顶 560ms）：起点即当前位置、
            // 无任何瞬移。**M3E 曲线**（[Motion.emphasizedEasing] = (0.2,0,0,1)）：起手猛、
            // 收尾长减速——既满足「非线性」又符合 10-29「长距离靠初速快解决」拍板，
            // 替代线性（线性只配进度条/加载条，位移类动画 M3E 明确禁止）。
            // 中途再点别的页签 → slideJob.cancel() 打断，新滑动从当前位置续起
            // （startPages 每次现算，天然支持）。相邻页仍走 animateScrollToPage + pageSlide
            // 弹簧（距离 1 无预瞬移问题）。
            val dist = kotlin.math.abs(pagerIdx - pagerState.currentPage)
            if (dist <= 1 || pagerPagePx <= 0) {
                pagerState.animateScrollToPage(pagerIdx, animationSpec = io.github.m0use001.planability.ui.common.Motion.pageSlide())
            } else {
                val startPages = pagerState.currentPage + pagerState.currentPageOffsetFraction
                val distPages = pagerIdx - startPages
                val durationMs = (180 + 90 * dist).coerceAtMost(560)
                val pagePx = pagerPagePx.toFloat()
                val easing = io.github.m0use001.planability.ui.common.Motion.emphasizedEasing
                pagerState.scroll {
                    var last = 0f
                    val t0 = androidx.compose.runtime.withFrameNanos { it }
                    while (true) {
                        val t = androidx.compose.runtime.withFrameNanos { it }
                        val p = ((t - t0) / (durationMs * 1_000_000f)).coerceIn(0f, 1f)
                        val eased = easing.transform(p)
                        val pos = distPages * eased
                        scrollBy((pos - last) * pagePx)
                        last = pos
                        if (p >= 1f) break
                    }
                }
            }
        }
    }

    // v57 平板适配：宽屏走左侧 NavigationRail，窄屏走药丸底栏。
    // v64 根修（2026-11-20）：宽度改**实测**（LocalWindowInfo.containerSize）。
    // 原来读 `LocalConfiguration.screenWidthDp`——分屏 / 自由窗口 / 虚拟屏里它报的是
    // **显示器**宽，一个 452dp 的窗口被当成 1600dp 宽屏，Rail + 340dp 侧栏挤得内容
    // 只剩一条缝。并且宽屏形态只在实测 ≥840dp 出现（用户拍板）：600–840dp 的
    // 小平板 / 分屏退回手机形态（药丸底栏 + 右划抽屉），屏上不再同时有两套导航。
    val wide = rememberShellRailForm()

    /**
     * 切页的统一入口（底栏点按与 Rail 点按共用）。再点当前页 = 回顶（iOS/微信手感）。
     * 抽出来是为了底栏与 Rail 不各写一份——onDragProgress（拖动吸附）仍是底栏专属。
     */
    fun selectTab(barIdx: Int) {
        baseTab = barIdx
        dragPage = -1
        // 手动切页：来源记录作废（人已经自己换了页，"从哪来"不再有意义）
        ShellNav.returnTab = null
        val tabId = barTabs.getOrNull(barIdx)?.id
        val pagerIdx = tabs.indexOfFirst { it.id == tabId }.coerceAtLeast(0)
        val currentId =
            tabs.getOrNull(pagerState.settledPage.coerceIn(0, tabs.size - 1))?.id
        if (tabId != null && tabId == currentId) {
            TopScroll.request(tabId)
        }
        ShellNav.currentTab = tabId ?: ShellNav.currentTab
        dragAnimJob?.cancel()
        slideSwitchTo(pagerIdx)
    }

    // 首帧记一次当前页；之后只在切页入口更新（理由见 ShellNav.currentTab 的注释）。
    // 必须排在下面 Router 收集器**之前**：AppShell 组合前 targetTab 可能已被
    // MainActivity 的深链置上，先启动的这个先把 currentTab 定成当前页，
    // 再由收集器改成目标页；顺序反过来会被这里覆盖回旧页。
    //
    // 后台冻结（2026-10-30 用户需求）：装填开关 + 冷启动恢复上次页签。恢复必须
    // 在 Router 收集器之前、且深链在场时让位（小组件点进来应该去它点的页，
    // 不是回到"上次"）；scrollToPage 是瞬时定位，冷启动第一帧仍显示首页，
    // 但开屏动画盖住了这一帧。pagerState 自带的 saveable 只在"带实例状态重建"
    // （最近任务）路径生效，启动器冷启动（ColorOS 杀后台后的重进）拿不到。
    LaunchedEffect(Unit) {
        UiFreeze.load()
        if (UiFreeze.enabled && Router.targetTab == null) {
            val frozen = Graph.settings.kvGet(UiFreeze.KEY_TAB)
            val idx = tabs.indexOfFirst { it.id == frozen }
            if (frozen != null && idx >= 0 && idx != pagerState.currentPage) {
                pagerState.scrollToPage(idx)
            }
        }
        ShellNav.currentTab = tabs.getOrNull(pagerState.currentPage)?.id ?: ShellNav.currentTab
    }

    // Router 请求切换 tab
    LaunchedEffect(Unit) {
        snapshotFlow { Router.targetTab }.collect { target ->
            if (target != null) {
                val idx = tabs.indexOfFirst { it.id == target }
                if (idx >= 0) {
                    // 先记目标页再翻页：留在原页的子页要立刻知道外壳已经切走了
                    //（它据此收掉自己的覆盖层，见 ui/home/HomeScreen.kt）
                    ShellNav.currentTab = target
                    // v70f（2026-11-21 用户「跨页跳转按钮也要接入上下切换的页面动画」）：
                    // 动效按跳转来源分——UI 里的跨页跳转按钮（含二级界面里的，如
                    // 我的→手机操控区域）= 纵滑抽纸条，与 Rail/底栏点按同款
                    //（Router.pendingJumpSlide 默认 true）；系统深链（小组件/分享/通知）
                    // 置 false 仍走 quick fade（v68 拍板保留）。consumeTab 读后归位。
                    val slide = Router.pendingJumpSlide
                    if (slide) slideSwitchTo(idx) else fadeSwitchTo(idx)
                }
                Router.consumeTab()
            }
        }
    }

    // v12：全局返回兜底——非首页一级界面右滑/返回回首页，杜绝未覆盖状态手势直接退出 app
    // 修「跳级」：首页索引不能写死 0 —— 底栏顺序与显隐是可配的（我的 → 底栏排序），
    // home 可以被挪到别的位置、也可以被隐藏，第 0 页未必是首页，写死 0 会把返回送到错的页。
    // home 被隐藏时退回第一个可见页：仍不越过一级页直接退 app，只是回"最前面那一页"。
    val homeIndex = tabs.indexOfFirst { it.id == "home" }.coerceAtLeast(0)
    androidx.activity.compose.BackHandler(
        // v68：锁按 tab 记账——别的 tab 的页内子页不得挡住全局返回兜底。
        enabled = pagerState.currentPage != homeIndex &&
            ShellChrome.effectiveLock(ShellNav.currentTab) == 0
    ) {
        ShellNav.currentTab = tabs.getOrNull(homeIndex)?.id ?: ShellNav.currentTab
        fadeSwitchTo(homeIndex)
    }

    // v12 批F：全局搜索改信息页同款右滑抽屉（壳包裹全部一级页）；
    // 信息页让位给页内工作台抽屉（两套缘边手势在同一 Initial pass 同阈值，会一次右滑双开）
    // v19.7：再加两条闸门——① lockCount>0（页内二级视图如笔记详情/文件子目录）不响应，
    // 全局搜索只在「一级界面」生效；② 日历模式（首页第二形态）同样让位给月历的横向滑动
    val pageId = tabs[pagerState.currentPage.coerceIn(0, tabs.size - 1)].id
    // 当前页在底栏/Rail 宇宙里的高亮下标（笔记/文件从抽屉进入时 = -1，如实表达「不在任何目的地」）
    val currentBarIdx = barTabs.indexOfFirst {
        it.id == tabs.getOrNull(pagerState.currentPage.coerceIn(0, tabs.size - 1))?.id
    }
    // 一级界面本体（pager + 底栏）：底栏只在 Compact 出现，宽屏走 Rail（见下方 Row 分叉）。
    // v67 起搜索抽屉宿主统一包在 fork 外层（整窗级），Rail 在抽屉遮罩之下不再中途退场。
    // v67（2026-11-21 用户三条拍板）：搜索抽屉**上提到整窗层**（见下方 fork 处统一包），
    // 宽屏 sheet 从真正屏幕左缘滑出、遮罩罩住 Rail——不再因 LockShellChrome 收 Rail
    // 造成「容器中途变宽」的弹出缝隙。这里 shellBody 只剩页面本体。
    // 抽屉开着时不再让边缘开手势重复触发（原来靠 LockShellChrome 抬 lockCount 间接挡）。
    val searchEdgeEnabled = settings.searchEdgeEnabled && pageId != "info" &&
        ShellChrome.effectiveLock(pageId) == 0 && ShellChrome.homeImmersive.not() &&
        ShellChrome.searchOpen.not()
    val shellBody: @Composable () -> Unit = {
        Box(Modifier.fillMaxSize()) {
            // v69「框不动」（2026-11-21 用户修正：v68 的整页滚动把两块板的框边也带动了，
            // 切页中途框在跳）：宽屏时两块圆角板的**相框钉在壳层**（恒定不动），页面内容
            // 作为「纸条」画在框上、在框区裁剪盒里纵向滑动。框只在两板形态显示
            // （首页日历的 3 天/周/年视图是单列 → ShellChrome.boardFrames=false 时框与
            // 裁剪盒都退回整页区）。框的几何直接复用 SplitBoards 空内容版本——与页面
            // 透明板逐像素同源，永远不会错位。
            // v69b：框显隐**按 tab 记账**——首页日历单列形态只影响 home，不污染其余 tab
            val homeBoardFrames = ShellChrome.boardFramesFor(ShellNav.currentTab)
            if (wide && homeBoardFrames) {
                io.github.m0use001.planability.ui.common.SplitBoards(twoPane = true, primary = {}, secondary = {})
            }
            // 内容裁剪盒：框显 = 框区（外距/inset 公式与框同源，见 boardFrameViewport），
            // 纸条滑出框缘即被裁——「相框压住纸条」的物理含义。
            Box(
                Modifier
                    .fillMaxSize()
                    .then(
                        if (wide && homeBoardFrames) {
                            Modifier.boardFrameViewport()
                        } else {
                            Modifier
                        }
                    )
            ) {
                // v68：HorizontalPager → VerticalPager（纸条上下抽）。pager API 轴无关：
                // slideSwitchTo/fadeSwitchTo/底栏拖动吸附/beyondViewportPageCount 七页常驻全不动，
                // 只有方向变了——「点 Rail 上方的 tab，内容向下让位」由 VerticalPager 天然给出。
                // v70j（2026-11-21 用户「手机模式下页面切换应该保留左右切换设定」）：
                // 纸条导航的纵向抽只属于宽屏「框不动」物理（相框 + 上下墙）；手机没有相框，
                // 保留 10-29 拍板的**左右横切**。pagerState 轴无关——slideSwitchTo/fade/
                // 底栏拖动吸附/七页常驻全不动，只有抽动轴向按形态分（宽=Vertical 纸条上下抽，
                // 手机=Horizontal 左右翻页）。
                val pageContent: @Composable androidx.compose.foundation.pager.PagerScope.(Int) -> Unit = { page: Int ->
                    // v68「纸条导航」需求 3：给每页提供自己的 tab 身份与「是否当前页」。
                    // 页内层（PredictiveBackOverlay / LockShellChrome）靠 LocalTabId 把锁记到
                    // 自己那一页名下（「我的」开着子页切去「专注」，专注页的底栏/Rail 照常工作）；
                    // 页内 BackHandler / 预测返回靠 LocalTabActive 门控（七页常驻组合，别的 tab
                    // 上的返回层不得替当前页吃系统返回）。
                    val pageTabId = tabs[page].id
                    androidx.compose.runtime.CompositionLocalProvider(
                        io.github.m0use001.planability.core.LocalTabId provides pageTabId,
                        io.github.m0use001.planability.core.LocalTabActive provides (ShellNav.currentTab == pageTabId)
                    ) {
                    // v11：裁剪页内越界绘制——M3 抽屉 sheet 收起时停在相邻页（笔记）的绘制区，会"盖住"笔记页
                    Box(Modifier.fillMaxSize().clipToBounds()) {
                        when (tabs[page].id) {
                            "home" -> HomeScreen(
                                onSelectTab = { id ->
                                    val idx = tabs.indexOfFirst { it.id == id }.coerceAtLeast(0)
                                    ShellNav.currentTab = tabs.getOrNull(idx)?.id ?: ShellNav.currentTab
                                    // v71：首页内容里的跨 tab 跳转（今日概览→专注等）也走**抽纸条**——
                                    // 原来这里是 quick fade（跳切），与 Rail/底栏同一条动线不一致。
                                    slideSwitchTo(idx)
                                }
                            )
                            "plan" -> PlanScreen()
                            "focus" -> FocusScreen()
                            "notes" -> NotesScreen()
                            "info" -> InfoCenterScreen()
                            "profile" -> ProfileScreen()
                        }
                    }
                    }
                }
                // P1-1(1a)：top-level quick fade 的包裹层——点按/深链切页时整层先淡出再淡入；
                // 抽纸条时 alpha 恒为 1（fadeJob 不在跑），pager 滑动不受影响。
                // v69：fade 只作用在框内内容——相框不参与淡出。
                // v70j：轴向按形态分（见上）。
                val pagerFadeModifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = pageAlpha.value }
                    .onSizeChanged {
                        // 跨页自驱匀速滚动要用「一页 = 多少 px」：pager 每页 fillMaxSize，
                        // 页宽/页高（按形态轴）就是整个 pager 的宽/高。
                        pagerPagePx = if (wide) it.height else it.width
                    }
                if (wide) {
                    VerticalPager(
                        state = pagerState,
                        modifier = pagerFadeModifier,
                        userScrollEnabled = false, // 十三期：彻底删除一级界面滑动切换，只走底栏/路由切页
                        beyondViewportPageCount = tabs.size,
                        pageContent = pageContent
                    )
                } else {
                    HorizontalPager(
                        state = pagerState,
                        modifier = pagerFadeModifier,
                        userScrollEnabled = false,
                        beyondViewportPageCount = tabs.size,
                        pageContent = pageContent
                    )
                }
            }
            // 宽屏走 Rail，底栏不组合（连 AnimatedVisibility 都不进，省一层）。
                if (!wide) {
                    // 2026-10-24 M3E 审计：裸默认 enter/exit（fade+expand 双轴、非 expressive 弹簧）→
                    // 单轴竖直滑入/滑出（规范：底栏显隐按一个轴动），弹簧走 standardSpatial/quick 档
                    AnimatedVisibility(
                        // v68：锁按 tab 记账——本页（当前 tab）有页内子页开着才藏底栏；
                        // 别的 tab 的子页锁不影响这里（纸条切页从任何深度都可用）。
                        visible = ShellChrome.effectiveLock(ShellNav.currentTab) == 0,
                        enter = slideInVertically(io.github.m0use001.planability.ui.common.Motion.standardSpatial()) { it },
                        exit = slideOutVertically(io.github.m0use001.planability.ui.common.Motion.standardSpatial()) { it },
                        modifier = Modifier.align(Alignment.BottomCenter)
                    ) {
                        PillNavBar(
                            tabs = barTabs,
                            current = currentBarIdx,
                            onSelect = { barIdx -> selectTab(barIdx) },
                            onDragProgress = { fraction ->
                                // v16.2 吸附式跟手+滑动动画：手指跨过按钮边界的那一刻，候选框跳到候选页、
                                // 页面带左右滑动动画滑到该页停整（不会停留在页间叠加）；快速连续跨页时
                                // 取消上一个动画直接改道新目标。下标换算走底栏宇宙（B1 收敛后 ≠ pager 下标）
                                val barPage = (fraction * barTabs.size).toInt().coerceIn(0, barTabs.size - 1)
                                if (barPage != dragPage) {
                                    dragPage = barPage
                                    val pagerIdx = tabs
                                        .indexOfFirst { it.id == barTabs.getOrNull(barPage)?.id }
                                        .coerceAtLeast(0)
                                    dragAnimJob?.cancel()
                                    // 2026-10-24 M3E 审计：吸附落页挂 expressive 弹簧（原为 androidx 裸默认弹簧）
                                    dragAnimJob = scope.launch {
                                        pagerState.animateScrollToPage(
                                            pagerIdx,
                                            animationSpec = io.github.m0use001.planability.ui.common.Motion.standardSpatial<Float>()
                                        )
                                    }
                                }
                            }
                        )
                    }
                }
            }
            // v70g（2026-11-21 用户「认真检查所有地方…又出现了从框上方飞出的问题」）：
            // 墙带遮罩——纵向切页动画进行中，给框顶上方/框底下方的两条墙盖回底色。
            // 纸条带着两块板的圆角从墙区穿过时被盖住，看起来从相框**后面**穿行
            // （BoardDrill 缝带遮片同一物理语义的纵向版）。只在滑动瞬间显形：静止时
            // 页面与框逐像素对位、墙区本来就是背景，遮罩恒不可见；宽屏页内整页层
            // （PredictiveBackOverlay 的居中 modal 卡/全屏层）静止时铺满整页区，
            // 动画瞬间被墙带压住上缘属过渡态，落定即恢复。
            if (wide &&
                ShellChrome.boardFramesFor(ShellNav.currentTab) &&
                pagerState.isScrollInProgress
            ) {
                val wallColor = MaterialTheme.colorScheme.background
                val frameTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() +
                    io.github.m0use001.planability.ui.common.BoardLayout.Gap - 4.dp
                val frameBottom = io.github.m0use001.planability.app.navAvoidPadding().calculateBottomPadding()
                Column(Modifier.fillMaxSize()) {
                    Spacer(Modifier.fillMaxWidth().height(frameTop).background(wallColor))
                    Spacer(Modifier.weight(1f))
                    Spacer(Modifier.fillMaxWidth().height(frameBottom).background(wallColor))
                }
            }
    }
    // v67：搜索抽屉上提到整窗层——宽屏 sheet 从真正屏幕左缘滑出、遮罩罩住 Rail，
    // 弹出动画不再出现「Rail 中途退场 → 容器变宽」的缝隙；窄屏本来就整窗，行为不变。
    SearchDrawerHost(edgeSwipeEnabled = searchEdgeEnabled) {
        if (wide) {
        // v57 宽屏：左侧 Rail + 右侧一级界面本体。Rail 随 lockCount 显隐。
        //
        // v59 修正（2026-11-18 用户「工作台右滑菜单的位置不对，应该是从屏幕左边出来」）：
        // 原来 Rail 用 AnimatedVisibility 带**退场动画**，锁壳时它虽然隐形但**宽度还占着**，
        // 页面于是仍从 x=80dp 开始 —— 而工作台抽屉/全局搜索抽屉都是「页面内的
        // ModalNavigationDrawer」，被裁在页面矩形里，只能从 Rail 右缘滑出（用户截图实锤）。
        // 现在锁壳时 Rail **立刻退出布局**（exit = None），页面拿到整屏宽度，
        // 抽屉就从真正的屏幕左缘出来；进场仍保留滑入动画。
        Row(Modifier.fillMaxSize()) {
            AnimatedVisibility(
                // v68：锁按 tab 记账（底栏同款）——只有当前 tab 自己的页内锁会收 Rail。
                visible = ShellChrome.effectiveLock(ShellNav.currentTab) == 0,
                enter = androidx.compose.animation.slideInHorizontally(
                    io.github.m0use001.planability.ui.common.Motion.standardSpatial()
                ) { -it },
                // 退场不做动画：动画期间宽度继续占位，抽屉就还是从 Rail 右缘出来。
                // 锁壳那一刻页面已被抽屉遮罩/子页盖住，这个瞬变看不见。
                exit = androidx.compose.animation.ExitTransition.None
            ) {
                NavRailPane(
                    tabs = barTabs,
                    current = currentBarIdx,
                    onSelect = { barIdx -> selectTab(barIdx) },
                )
            }
            Box(Modifier.weight(1f).fillMaxHeight()) {
                shellBody()
            }
        }
        } else {
            shellBody()
        }
    }
}

/** v12 批F：全局搜索右滑抽屉壳——信息页工作台同款 ModalNavigationDrawer 手势（左缘拖动跟随） */
@Composable
fun SearchDrawerHost(
    edgeSwipeEnabled: Boolean,
    content: @Composable () -> Unit
) {
    val scope = rememberCoroutineScope()
    val drawerState = androidx.compose.material3.rememberDrawerState(
        androidx.compose.material3.DrawerValue.Closed
    )
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    // ShellChrome.searchOpen（图标/路由入口）→ 抽屉开合
    LaunchedEffect(ShellChrome.searchOpen) {
        if (ShellChrome.searchOpen) drawerState.open() else drawerState.close()
    }
    // 手势开合 → 标志位（结果行点击与关闭逻辑都吃这个标志）
    LaunchedEffect(Unit) {
        snapshotFlow { drawerState.currentValue }.collect { v ->
            val open = v == androidx.compose.material3.DrawerValue.Open
            if (ShellChrome.searchOpen != open) ShellChrome.searchOpen = open
        }
    }
    // v67（2026-11-21 用户拍板「取消右划菜单弹出时自动收起左侧菜单栏」）：宽屏 Rail 不再
    // 因搜索抽屉收起——抽屉已上提到整窗层，遮罩罩住 Rail 即可（v59 的「抽屉从屏幕左缘
    // 出」由上提实现，不再靠收 Rail）。窄屏保留药丸底栏随抽屉隐去的原行为
    // （lockCount 同时挡着底栏显隐）。
    val wideShell = io.github.m0use001.planability.core.rememberShellRailForm()
    // v68 修（2026-11-21，v67 引入的窄屏回归，装机实拍抓到）：这里写成了
    // `if (!wideShell) LockShellChrome()` —— 窄屏**无条件**锁壳，lockCount 恒 ≥1，
    // 药丸底栏（visible = effectiveLock == 0）永远隐藏，手机档失去唯一导航。
    // v67 的意图是「窄屏保留底栏随抽屉隐去的原行为」——**开抽屉才锁**（v66 原条件）；
    // 宽屏 Rail 在遮罩之下不再收起（v67 拍板），不锁。
    if (!wideShell && (drawerState.isOpen ||
            (drawerState.isAnimationRunning &&
                drawerState.targetValue == androidx.compose.material3.DrawerValue.Open))
    ) {
        LockShellChrome()
    }
    // back 键关抽屉（信息页工作台抽屉同款兜底）
    androidx.activity.compose.BackHandler(enabled = drawerState.isOpen) {
        scope.launch { drawerState.close() }
    }
    // 2026-11-19 用户「全局搜索右划菜单不要自动弹键盘」：抽屉一开就把焦点从搜索框摘掉、
    // 把 IME 收起来——搜索框是抽屉里第一个可聚焦控件，某些 ROM/Compose 组合会顺手给它焦点，
    // 结果右划唤出菜单的同时键盘就弹上来了（用户没打算搜索，键盘先占半屏）。
    // 关闭时同样收一遍：不然关掉抽屉后焦点仍留在搜索框上，下次右划唤出键盘又自动弹。
    val drawerOpenish = drawerState.isOpen ||
        (drawerState.isAnimationRunning && drawerState.targetValue == androidx.compose.material3.DrawerValue.Open)
    LaunchedEffect(drawerOpenish) {
        focusManager.clearFocus()
        keyboard?.hide()
    }
    androidx.compose.material3.ModalNavigationDrawer(
        drawerState = drawerState,
        // v67：开着的抽屉放开 M3 内置手势——遮罩**点按**关闭 + 遮罩区**拖拽**收回走原生实现。
        // 旧约束「gesturesEnabled 必须恒关」防的是开侧抢页面横向滚动（拖拽期间持有
        // anchoredDrag 互斥锁会饿死程序化 close()）；只放开「开着」这一态，抽屉关着时
        // 页面滚动照旧。sheet 上的 drawerSwipeToClose 仍在，双保险。
        gesturesEnabled = drawerOpenish,
        drawerContent = {
            // v73 P2：宽屏不用 M3 的 ModalDrawerSheet——它内部把宽度钉在
            // MaximumDrawerWidth(360dp)，Modifier.width(600.dp) 被约束吃掉（模拟器实测：
            // 平板 2560×1600 下抽屉仍是 360dp，双栏永远不触发）。这里直接画一个
            // M3 规格的抽屉面板：圆角只在右侧两角、surfaceContainerLow 底色、
            // 无 top/bottom inset 裁切，宽度自己说了算。
            if (wideShell) {
                androidx.compose.material3.Surface(
                    color = androidx.compose.material3.DrawerDefaults.containerColor,
                    shape = RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp),
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(640.dp)
                ) {
                    Box(Modifier.drawerSwipeToClose(drawerState)) {
                        GlobalSearchContent(
                            wide = true,
                            onClose = {
                                ShellChrome.searchOpen = false
                                scope.launch { drawerState.close() }
                            }
                        )
                    }
                }
            } else {
            androidx.compose.material3.ModalDrawerSheet {
                Box(Modifier.drawerSwipeToClose(drawerState)) {
                    // 2026-11-19 用户「点日历有几率右划菜单不收回」：原来 onClose 只把
                    // ShellChrome.searchOpen 置 false，等 shell 里那条 LaunchedEffect 去关抽屉；
                    // 而**右划打开**时抽屉的 currentValue 要等开合动画结束才变成 Open，
                    // 此刻 searchOpen 还是 false —— 用户在动画没走完时点「日历」，
                    // onClose 把 false 又写成 false，状态没变化 → 那条 effect 不触发 → 抽屉不收。
                    // 现在 onClose **直接关抽屉**（顺带同步标志位），与标志位解耦，race 消失。
                    GlobalSearchContent(
                        // v73：纯搜索页——评分卡/日历入口移出（首页副框与首页本就有同源入口），
                        // 宽屏与手机共用同一布局，不再有 !wide 分支。
                        wide = false,
                        onClose = {
                            ShellChrome.searchOpen = false
                            scope.launch { drawerState.close() }
                        }
                    )
                }
            }
            }
        }
    ) {
        Box(Modifier.edgeSwipeDrawerOpen(drawerState, edgeSwipeEnabled)) {
            content()
        }
    }
}

/**
 * 抽屉收回手势（叠在抽屉 sheet 内容上）：左滑（相对屏幕）累计超过 48dp 即带动画收抽屉并消费后续事件。
 * M3 内置拖拽的回收阈值是「半屏距离或 400dp/s 甩动」，轻扫常两条都不达 → 弹回原位，体感"要滑两次"；
 * 抽屉关着时内置手势仍恒关（防抢页面横向滚动），sheet 上的本手势是轻扫收回主通道
 * （抽屉开着时内置手势已放开，遮罩区另有原生点按/拖拽收回，双保险）。不消费 down：不影响 sheet 内点击与滚动。
 */
fun Modifier.drawerSwipeToClose(
    drawerState: androidx.compose.material3.DrawerState
): Modifier = composed {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val haptics = LocalHaptics.current
    remember(drawerState) {
        Modifier.pointerInput(drawerState) {
            val trigger = with(density) { 48.dp.toPx() }
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
                var startX = down.position.x
                var startY = down.position.y
                var triggered = false
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    val change = event.changes.firstOrNull() ?: break
                    // v70i 修（用户「手机模式下右划菜单无法左划返回」）：按**手指净位移**判触发，
                    // 不再减 sheetShift（sheet 自身跟手移动的量）。原来两者相减：M3 内置拖拽
                    // （gesturesEnabled=drawerOpenish 开抽屉态放开）跟手拖 sheet 时
                    // sheetShift≈dxLocal，dx 被抵成 ~0，48dp 阈值永远到不了——轻划左移
                    // 半途被 M3 弹回，体感就是「左划没反应」。宽屏一直能用是靠遮罩点按兜底。
                    val dx = change.position.x - startX
                    val dy = change.position.y - startY
                    if (!triggered && dx < -trigger && abs(dx) > abs(dy) * 1.2f) {
                        triggered = true
                        android.util.Log.d("DrawerClose", "trigger dx=$dx dy=$dy")
                        haptics.perform(HapticEngine.Kind.Tap)
                        // 消费后续事件（含 up），由 close() 独占 anchoredDrag 锁做收回动画
                        event.changes.forEach { it.consume() }
                        scope.launch { drawerState.close() }
                    }
                    if (triggered) event.changes.forEach { it.consume() }
                    if (!change.pressed) break
                }
            }
        }
    }
}

/**
 * 抽屉打开手势：除底部导航条一整行（含胶囊与屏缘空位）外任意位置起手，向右横滑触发。
 * 右滑意图在位移刚过 slop 且水平领先垂直时锁定——带纵漂的斜向右滑也能开（不必绝对水平），
 * 锁定后事件整段消费，纵向滚动不再插手；纯纵向滚动（dx 始终落后 dy）不受影响。
 * 抽屉关闭手势仍走抽屉自身（scrim/按钮/drawerSwipeToClose）。
 */
fun Modifier.edgeSwipeDrawerOpen(
    drawerState: androidx.compose.material3.DrawerState,
    enabled: Boolean
): Modifier = composed {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val haptics = LocalHaptics.current
    remember(drawerState, enabled) {
        Modifier.pointerInput(drawerState, enabled) {
            if (!enabled) return@pointerInput
            // 触发区：除底部导航条一整行（含胶囊与屏缘空位）外的任意位置
            val stripPx = with(density) { 132.dp.toPx() }
            val openDistance = with(density) { 64.dp.toPx() }
            val slop = viewConfiguration.touchSlop
            awaitEachGesture {
                // Initial 通道：父级先于子级滚动看到事件——否则滚动子级先消费，手势永远失效
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (down.position.y > size.height - stripPx) return@awaitEachGesture
                // v19.7：按在横向滚动条上（chips / 模型选择条 / 月历周带 / 代码块 / 公式 / 图）时让位给它。
                // 2026-12-08 用户「复制可横滑组件会触发开抽屉」：原条件要求起点不在屏缘 28dp 内
                // 才让位——代码块贴左边，从屏缘起手横滑必然被当成「开抽屉」。改为**组件优先**：
                // 命中已登记的横滑组件即让位（屏缘豁免只在非组件区兜底，抽屉仍可从空白屏缘开出）。
                if (io.github.m0use001.planability.core.ShellChrome.inHScrollZone(down.position)) {
                    return@awaitEachGesture
                }
                var opened = false
                var locked = false
                var startX = down.position.x
                var startY = down.position.y
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull() ?: break
                    val dx = change.position.x - startX
                    val dy = change.position.y - startY
                    // 右滑意图锁定：水平位移刚过 slop 且领先垂直分量即判为右滑——此后纵漂/斜滑
                    // 不再影响判定（用户做不到绝对水平），事件整段消费，时间轴等纵向滚动不再插手；
                    // 纵向滚动的 dx 始终落后 dy，永远不会锁定
                    if (!locked && dx > slop && dx > abs(dy)) {
                        locked = true
                        haptics.perform(HapticEngine.Kind.ImpactLight)
                        event.changes.forEach { it.consume() }
                    }
                    if (!opened && locked && dx > openDistance) {
                        opened = true
                        // 达到展开距离：抽屉带动画展开
                        event.changes.forEach { it.consume() }
                        scope.launch { drawerState.open() }
                    }
                    if (locked) event.changes.forEach { it.consume() }
                    if (!change.pressed) break
                }
            }
        }
    }
}

/**
 * 对话页（独立 Dialog 窗口）里的右滑打开菜单手势。
 *
 * 为什么不能复用 [edgeSwipeDrawerOpen]：对话页是 `PredictiveBackOverlay` 的 Dialog 窗口，
 * 触摸事件到不了父窗口的 Box，父页那个手势永远收不到（2026-10-22 用户反馈"对话界面右滑菜单没反应"）。
 * 所以把同一套判定搬进对话窗口，目标从 DrawerState 换成回调——父页收到后关对话、再开抽屉。
 * 判定完全一致：右滑意图锁定（dx 过 slop 且领先 dy）、按在横向滚动条上让位、底部 132dp 不触发。
 */
fun Modifier.swipeRightToOpen(enabled: Boolean, onOpen: () -> Unit): Modifier = composed {
    val density = LocalDensity.current
    val haptics = LocalHaptics.current
    val currentOnOpen by androidx.compose.runtime.rememberUpdatedState(onOpen)
    remember(enabled) {
        Modifier.pointerInput(enabled) {
            if (!enabled) return@pointerInput
            val stripPx = with(density) { 132.dp.toPx() }
            val openDistance = with(density) { 64.dp.toPx() }
            val slop = viewConfiguration.touchSlop
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (down.position.y > size.height - stripPx) return@awaitEachGesture
                // 2026-12-08 用户实拍「代码块横滑直接触发开抽屉」：命中已登记的横滑组件
                // 一律让位（不再有屏缘豁免——代码块贴边起手，豁免等于每次横滑都开抽屉）。
                if (io.github.m0use001.planability.core.ShellChrome.inHScrollZone(down.position)) {
                    return@awaitEachGesture
                }
                var opened = false
                var locked = false
                val startX = down.position.x
                val startY = down.position.y
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull() ?: break
                    val dx = change.position.x - startX
                    val dy = change.position.y - startY
                    if (!locked && dx > slop && dx > abs(dy)) {
                        locked = true
                        haptics.perform(HapticEngine.Kind.ImpactLight)
                        event.changes.forEach { it.consume() }
                    }
                    if (!opened && locked && dx > openDistance) {
                        opened = true
                        event.changes.forEach { it.consume() }
                        currentOnOpen()
                    }
                    if (locked) event.changes.forEach { it.consume() }
                    if (!change.pressed) break
                }
            }
        }
    }
}

/** v10：悬浮底栏的底部避让 padding（栏高 88dp + 下边距 8dp + 间隙 10dp，叠加导航条 inset）。
 *
 * v57 平板适配：宽屏走左侧 Rail、没有悬浮底栏，底部避让只剩导航条 inset（+16dp 内容余量）；
 * 药丸底栏的 106dp 只在 Compact 形态下生效。这是全 app 各页 `contentPadding` 的单点开关。 */
@Composable
fun navAvoidPadding(): PaddingValues {
    val navInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    // v64：跟外壳同一个实测口径——宽屏形态（≥840dp）只留导航条 + 16dp 余量；
    // 600–840dp 退回手机形态，药丸底栏的 106dp 重新生效（原来被 screenWidthDp
    // 谎报成宽屏，106dp 被提前收掉，内容被底栏盖住）。
    val wide = io.github.m0use001.planability.core.rememberShellRailForm()
    return if (wide) {
        PaddingValues(bottom = navInset + 16.dp)
    } else {
        PaddingValues(bottom = navInset + 106.dp)
    }
}

private val SEARCH_RECENT_KEY = "search.recent"

/**
 * 全局搜索抽屉内容（2026-11-27 改版：v73「纯搜索页」）。
 *
 * 用户实报（截图，关键词「微积分」）：同名待办连着 4 条、已完成与待完成混排、副标题
 * 只有「已完成/待完成」、首屏还被今日评分卡吃掉一半 —— 搜索页当时是「评分卡 +
 * 日历入口 + 平铺结果」。改版后的结构：
 *
 * ```
 * 全局搜索                                   ✕
 * [ 🔍 搜索日程 / 待办 / 笔记        ✕ ]
 * [全部][待办][日程][笔记]   [已完成][更早]
 * ── 待办 (2) ──────────────
 * ✓ 补微积分笔记 ×3 ········· 待办 · 微积分 · 11-26 · 待完成
 * ── 日程 (1) ──────────────
 * ```
 *
 * - 评分卡与日历入口**移出**（首页副框/首页已有同源入口，v70i 的意图在手机档没兑现）；
 * - 结果按类型分组、同标题折叠（`×N`）、默认只给「未完成 + 近 90 天」，其余收进
 *   底部「更早 / 已完成 (n)」可展开区 —— 数据攒多了首屏也不会变成流水账；
 * - 空输入给最近搜索 chip，无结果给三个动作而不是一句死文字。
 *
 * 规则本身全在 `SearchLogic.kt`（纯函数 + 单测），这里只负责取值与绘制。
 */
@Composable
private fun GlobalSearchContent(
    onClose: () -> Unit,
    // v73：宽屏与手机共用纯搜索布局（评分卡不再占搜索页）。
    // 2026-11-27：wide 又要用回来了——**日历入口**只在窄屏标题行恢复（宽屏副框
    // HomeTodayPane 已有同源入口，不重复）。
    wide: Boolean,
) {
    var query by remember { mutableStateOf("") }
    var items by remember { mutableStateOf<List<SearchItem>>(emptyList()) }
    var recent by remember { mutableStateOf<List<String>>(emptyList()) }
    var kindFilter by remember { mutableStateOf<SearchKind?>(null) }
    var includeDone by remember { mutableStateOf(false) }
    var includeOld by remember { mutableStateOf(false) }
    // 分组内「还有 N 项」的展开态（按类型记）
    var expandedKinds by remember { mutableStateOf<Set<SearchKind>>(emptySet()) }
    var archivedExpanded by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val version by Graph.dataVersion.flow.collectAsState()
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    // 抽屉内条目/入口点击的中性反馈（与抽屉其它行同一档）
    val haptics = LocalHaptics.current
    // 2026-11-19 用户「右划菜单不要自动弹键盘」：抽屉内容组合时（= 右划唤出的那一刻）
    // 搜索框可能自动拿到焦点 → IME 直接弹上来。这里在内容组合的第一时间把焦点摘掉、
    // 键盘收掉；用户**主动点**搜索框仍然正常弹键盘（那之后不再有副作用）。
    LaunchedEffect(Unit) {
        focusManager.clearFocus()
        keyboard?.hide()
    }
    // 「没有用户点击就获得的焦点」一律撤销：抽屉里搜索框是第一个可聚焦控件，
    // 框自己拿到焦点（ROM/Compose 自动给、或上一次会话残留）就会把键盘顶上来。
    // userTappedField 只在**手指真实落在搜索框上**时置位（Initial 通道只看不消费，
    // 不影响输入框自己的点击/光标/选区），所以用户主动点搜索不受影响。
    var userTappedField by remember { mutableStateOf(false) }
    var fieldFocused by remember { mutableStateOf(false) }
    LaunchedEffect(fieldFocused, userTappedField) {
        if (fieldFocused && !userTappedField) {
            focusManager.clearFocus()
            keyboard?.hide()
        }
    }
    val fieldExtras = Modifier
        .onFocusChanged {
            fieldFocused = it.isFocused
            // 失焦即复位：抽屉关掉时宿主会 clearFocus，下次右划唤出重新从「没点过」算起
            if (!it.isFocused) userTappedField = false
        }
        .pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                userTappedField = true
            }
        }

    // 最近搜索：抽屉打开时读一次（settings KV，纯旁路配置，不进 SettingsSnapshot）
    LaunchedEffect(Unit) {
        recent = decodeRecent(runCatching { Graph.settings.raw(SEARCH_RECENT_KEY) }.getOrNull())
    }

    LaunchedEffect(query, version) {
        if (query.isBlank()) {
            items = emptyList()
        } else {
            val q = query.trim()
            // 待办：active() 已排除回收站；搜索范围放宽到「全部未删除」（含已完成），
            // 由 buildSearchView 按 includeDone 分窗——原来这里只给 activeTodos()，
            // 「已完成」开关就无从生效。
            val projectNames = runCatching { Graph.projects.all().associate { it.id to it.name } }
                .getOrDefault(emptyMap())
            fun dayText(millis: Long): String =
                if (millis <= 0) "" else {
                    val d = millis.toLocalDate().formatMonthDay()
                    // dayKey（当天 00:00 本地时区）= 只有日期；否则带 HH:mm。
                    // 注意不能用 millis % 86400000 判——UTC+8 的 dayKey 余数不是 0。
                    if (millis == AppTime.dayKeyOf(millis)) d else "$d ${AppTime.millisToTime(millis)}"
                }
            val todos = runCatching { Graph.db.todoDao().active() }.getOrDefault(emptyList())
                .filter { it.title.contains(q) }
                .map { t ->
                    val at = if (t.due > 0) t.due else t.date
                    SearchItem(
                        kind = SearchKind.TODO, id = t.id, title = t.title,
                        projectId = if (t.folderId > 0) t.folderId else t.projectId,
                        projectName = projectNames[if (t.folderId > 0) t.folderId else t.projectId].orEmpty(),
                        atMillis = at, done = t.done, whenText = dayText(at),
                        titleHit = true
                    )
                }
            // 日程：scheduleOccurrences 只覆盖 ±30/60 天窗口，会漏掉更早的重复日程实例。
            // 改用原始表 + 标题/地点匹配（同名实例折叠后正好合并成一行，不会爆量）。
            val schedules = runCatching { Graph.db.scheduleDao().all() }.getOrDefault(emptyList())
                .filter { !it.trashed && (it.title.contains(q) || it.place.contains(q)) }
                .sortedByDescending { it.start }
                .take(200)
                .map { s ->
                    SearchItem(
                        kind = SearchKind.SCHEDULE, id = s.id, title = s.title,
                        projectId = s.projectId, projectName = projectNames[s.projectId].orEmpty(),
                        atMillis = s.start, whenText = dayText(s.start),
                        snippet = s.place.takeIf { it.isNotBlank() }.orEmpty(),
                        titleHit = s.title.contains(q)
                    )
                }
            // 2026-11-07 P0-1：笔记路走 NoteSearch（双路 FTS + RRF + LIKE 兜底），不全量读正文
            val notes = runCatching {
                io.github.m0use001.planability.ai.rag.NoteSearch.search(q, topK = 20)
            }.getOrDefault(emptyList()).map { hit ->
                SearchItem(
                    kind = SearchKind.NOTE, id = hit.note.id, title = hit.note.title,
                    projectId = hit.note.projectId,
                    projectName = projectNames[hit.note.projectId].orEmpty(),
                    atMillis = hit.note.updatedAt,
                    whenText = dayText(hit.note.updatedAt),
                    snippet = hit.snippet.replace(Regex("\\s+"), " ").trim().take(40),
                    titleHit = hit.matchedBy.contains("title")
                )
            }
            items = todos + schedules + notes
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(16.dp)
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("全局搜索", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                // 2026-11-27 用户「日历入口没了」：v73 把窄屏唯一的跨 tab 日历入口移除了
                //（首页副框 HomeTodayPane 只存在宽屏——移除时误判「同源入口都有」）。
                // 恢复在标题行（与退出并列，不额外占行高）；宽屏走副框，不重复。
                if (!wide) {
                    IconButton(onClick = {
                        haptics.perform(HapticEngine.Kind.Tap)
                        focusManager.clearFocus()
                        onClose()
                        // 记来源页：从别的一级页打开日历，关闭时要回来源（否则跳过原页）
                        if (ShellNav.currentTab != "home") ShellNav.returnTab = ShellNav.currentTab
                        Router.openHomeCalendar()
                    }) {
                        Icon(
                            Icons.Rounded.CalendarMonth, contentDescription = "日历",
                            // R11：入口图标 → 中性
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
                // 退出 = 用户指定的「<」形图标（ArrowBackIosNew），不再是 ✕
                IconButton(onClick = { haptics.perform(HapticEngine.Kind.Tap); onClose() }) {
                    Icon(
                        Icons.Rounded.ChevronLeft, contentDescription = "退出",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            // M3 搜索容器：胶囊 + surfaceContainerHigh（替换原来的绿色粗描边 OutlinedTextField——
            // 搜索页的主色重描边在深色主题下像「输入错误态」，且和 M3 搜索容器规范不符）。
            // 高度钉 48dp（M3 搜索栏规格）：清除按钮 32dp 只在有文字时出现，不钉高度的话
            // 输入第一个字整条会跳高、清空又缩回（用户实报「输入框变大变小」）。
            Surface(
                shape = RoundedCornerShape(percent = 50),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth().then(fieldExtras)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 16.dp).height(48.dp)
                ) {
                    Icon(
                        Icons.Rounded.Search, contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(12.dp))
                    androidx.compose.foundation.text.BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            color = MaterialTheme.colorScheme.onSurface
                        ),
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = {
                            // 回车 = 提交一次搜索：记进最近搜索并收键盘（结果已经在实时更新）
                            if (query.isNotBlank()) {
                                recent = pushRecent(recent, query)
                                scope.launch {
                                    runCatching { Graph.settings.putRawValue(SEARCH_RECENT_KEY, encodeRecent(recent)) }
                                }
                            }
                            keyboard?.hide()
                        }),
                        decorationBox = { inner ->
                            if (query.isEmpty()) {
                                Text(
                                    "搜索日程 / 待办 / 笔记",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            inner()
                        }
                    )
                    if (query.isNotEmpty()) {
                        IconButton(
                            onClick = {
                                haptics.perform(HapticEngine.Kind.Tap)
                                query = ""
                            },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                Icons.Rounded.Close, contentDescription = "清除",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
            // 过滤行 + 结果区：v73 P2 起按实测宽度分两档——
            // 窄屏（手机/竖屏）一栏：chip 横滑 + 结果全宽；
            // 宽屏（平板抽屉 600dp）两栏：左 200dp 放过滤与最近搜索，右栏出结果。
            // 实测宽度（不是 screenWidthDp）——抽屉自己有多宽才是真口径。
            Spacer(Modifier.height(8.dp))
            val view = remember(items, kindFilter, includeDone, includeOld) {
                buildSearchView(items, System.currentTimeMillis(), kindFilter, includeDone, includeOld)
            }
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val twoPane = maxWidth >= 520.dp
                val filterBlock: @Composable () -> Unit = {
                    FilterBlock(
                        kindFilter = kindFilter,
                        onKind = { haptics.perform(HapticEngine.Kind.Select); kindFilter = it },
                        includeDone = includeDone,
                        includeOld = includeOld,
                        onToggleDone = { haptics.perform(HapticEngine.Kind.Select); includeDone = !includeDone },
                        onToggleOld = { haptics.perform(HapticEngine.Kind.Select); includeOld = !includeOld },
                        stacked = twoPane,
                        // 宽屏左栏把「最近搜索」也收进来（窄屏它在结果列表顶部）
                        recent = if (twoPane) recent else emptyList(),
                        onPickRecent = {
                            haptics.perform(HapticEngine.Kind.Select)
                            query = it
                        }
                    )
                }
                val resultBlock: @Composable () -> Unit = {
                    // Crossfade：空态 → 有结果 → 无结果切换时不硬闪一帧（M3 的 fadeThrough 手感）
                    Crossfade(targetState = view.isEmpty to query.isBlank(), label = "search") { (empty, blank) ->
                        LazyColumn(Modifier.fillMaxSize()) {
                            if (blank) {
                                if (!twoPane && recent.isNotEmpty()) {
                                    item { SectionHeader("最近搜索") }
                                    item {
                                        @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
                                        androidx.compose.foundation.layout.FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                                        ) {
                                            recent.forEach { term ->
                                                AssistChip(
                                                    onClick = {
                                                        haptics.perform(HapticEngine.Kind.Select)
                                                        query = term
                                                    },
                                                    label = {
                                                        Text(term, style = MaterialTheme.typography.labelMedium)
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }
                                item {
                                    Text(
                                        "输入关键词搜索日程、待办和笔记",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                return@LazyColumn
                            }
                            if (empty) {
                                item {
                                    Column(Modifier.fillMaxWidth().padding(vertical = 24.dp)) {
                                        Text(
                                            "没有匹配「${query.trim()}」的结果",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Spacer(Modifier.height(12.dp))
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            OutlinedButton(onClick = {
                                                haptics.perform(HapticEngine.Kind.Tap)
                                                includeOld = true
                                                includeDone = true
                                            }) { Text("搜索全部时间") }
                                            OutlinedButton(onClick = {
                                                haptics.perform(HapticEngine.Kind.Tap)
                                                query = ""
                                            }) { Text("清空关键词") }
                                        }
                                    }
                                }
                                return@LazyColumn
                            }
                            // ---------- 分组结果 ----------
                            view.sections.forEach { section ->
                                item(key = "hdr-${section.kind}") {
                                    SectionHeader("${section.kind.label} (${section.rows.size})")
                                }
                                val expanded = section.kind in expandedKinds
                                val shown =
                                    if (expanded) section.rows else section.rows.take(SECTION_PREVIEW_ROWS)
                                items(shown, key = { "row-${section.kind}-${it.items.first().id}" }) { row ->
                                    SearchResultRow(
                                        row = row,
                                        query = query,
                                        onClick = {
                                            haptics.perform(HapticEngine.Kind.Tap)
                                            focusManager.clearFocus()
                                            // 2026-12-11 用户「点击强制跳最早一条」根修：折叠行
                                            // 的 primary 是排序最前的（时间倒序=最新），但跳转
                                            // 走的是模板 id，编辑器显示模板自身的 start——重复
                                            // 日程看起来永远跳到最早一期。改跳**代表条**（最新）
                                            // 并把它的时间带过去（presetDate），编辑器显示的就是
                                            // 用户点的那一期。
                                            openSearchRow(row, onClose)
                                        }
                                    )
                                }
                                if (section.rows.size > SECTION_PREVIEW_ROWS) {
                                    item(key = "more-${section.kind}") {
                                        MoreRow(
                                            text = if (expanded) "收起"
                                            else "还有 ${section.rows.size - SECTION_PREVIEW_ROWS} 项",
                                            onClick = {
                                                haptics.perform(HapticEngine.Kind.Tap)
                                                expandedKinds = if (expanded) expandedKinds - section.kind
                                                else expandedKinds + section.kind
                                            }
                                        )
                                    }
                                }
                            }
                            // ---------- 历史 / 已完成（默认折叠） ----------
                            if (view.archived.isNotEmpty()) {
                                item(key = "hdr-archived") {
                                    SectionHeader("更早 / 已完成 (${view.archived.size})")
                                }
                                val archivedShown =
                                    if (archivedExpanded) view.archived else view.archived.take(2)
                                items(archivedShown, key = { "arch-${it.kind}-${it.items.first().id}" }) { row ->
                                    SearchResultRow(
                                        row = row,
                                        query = query,
                                        dimmed = true,
                                        onClick = {
                                            haptics.perform(HapticEngine.Kind.Tap)
                                            focusManager.clearFocus()
                                            openSearchRow(row, onClose)
                                        }
                                    )
                                }
                                if (view.archived.size > 2) {
                                    item(key = "more-archived") {
                                        MoreRow(
                                            text = if (archivedExpanded) "收起"
                                            else "展开全部 ${view.archived.size} 项",
                                            onClick = {
                                                haptics.perform(HapticEngine.Kind.Tap)
                                                archivedExpanded = !archivedExpanded
                                            }
                                        )
                                    }
                                }
                            }
                            item { Spacer(Modifier.height(24.dp)) }
                        }
                    }
                }
                if (twoPane) {
                    Row(Modifier.fillMaxSize()) {
                        // 左栏：过滤（竖排）+ 最近搜索。固定 200dp，右侧结果列吃剩余宽度。
                        Column(Modifier.width(200.dp).fillMaxHeight()) { filterBlock() }
                        Spacer(Modifier.width(16.dp))
                        Box(Modifier.weight(1f).fillMaxHeight()) { resultBlock() }
                    }
                } else {
                    Column(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxWidth()) { filterBlock() }
                        Spacer(Modifier.height(4.dp))
                        Box(Modifier.weight(1f)) { resultBlock() }
                    }
                }
            }
        }
    }
}

/**
 * 过滤区（v73 P2 抽出来给两档布局共用）。
 *
 * [stacked] = 宽屏左栏：chip 竖排换行 + 底部带最近搜索；窄屏则是一行横滑 chip。
 */
@Composable
private fun FilterBlock(
    kindFilter: SearchKind?,
    onKind: (SearchKind?) -> Unit,
    includeDone: Boolean,
    includeOld: Boolean,
    onToggleDone: () -> Unit,
    onToggleOld: () -> Unit,
    stacked: Boolean,
    recent: List<String>,
    onPickRecent: (String) -> Unit,
) {
    // 2026-11-27 用户「滑动选择框与右划菜单手势冲突」：窄屏原来给 chip 行配
    // horizontalScroll——水平位移被子组件消费的同时，sheet 根上的 drawerSwipeToClose
    // 仍按原始触摸位置算 dx，向左滑选 chip 会同时触发「收抽屉」。统一改 FlowRow 换行：
    // 6 个 chip 在抽屉内两行放得下、全部可见，且不再有水平子滚动源。
    @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
    androidx.compose.foundation.layout.FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        FilterChip(
            selected = kindFilter == null,
            onClick = { onKind(null) },
            label = { Text("全部") }
        )
        SearchKind.entries.forEach { kind ->
            FilterChip(
                selected = kindFilter == kind,
                onClick = { onKind(if (kindFilter == kind) null else kind) },
                label = { Text(kind.label) }
            )
        }
        FilterChip(
            selected = includeDone,
            onClick = onToggleDone,
            label = { Text("已完成") }
        )
        FilterChip(
            selected = includeOld,
            onClick = onToggleOld,
            label = { Text("更早") }
        )
    }
    if (stacked && recent.isNotEmpty()) {
        Spacer(Modifier.height(16.dp))
        SectionHeader("最近搜索")
        androidx.compose.foundation.layout.FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            recent.forEach { term ->
                AssistChip(
                    onClick = { onPickRecent(term) },
                    label = { Text(term, style = MaterialTheme.typography.labelMedium) }
                )
            }
        }
    }
}

/** 分组小标题（titleSmall + onSurfaceVariant，与结果行的层级拉开但不用主色）。 */
@Composable
private fun SectionHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 14.dp, bottom = 6.dp)
    )
}

/** 「还有 N 项 / 收起 / 展开全部」行——中性文字按钮，不做成卡片。 */
@Composable
private fun MoreRow(text: String, onClick: () -> Unit) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 10.dp)
    )
}

/**
 * 一条结果行：图标 + 标题（关键词高亮）+ 折叠计数 + 副标题（类型 · 项目 · 时间 · 状态）。
 * 不使用卡片包裹——列表靠留白与分组标题分隔，长列表才不会碎成一片块。
 */
@Composable
private fun SearchResultRow(
    row: SearchRowModel,
    query: String,
    dimmed: Boolean = false,
    onClick: () -> Unit,
) {
    val item = row.primary
    val titleColor = if (dimmed) MaterialTheme.colorScheme.onSurfaceVariant
    else MaterialTheme.colorScheme.onSurface
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 8.dp)
    ) {
        Icon(
            imageVector = when (item.kind) {
                SearchKind.SCHEDULE -> Icons.Rounded.CalendarMonth
                SearchKind.TODO -> Icons.Rounded.CheckCircle
                SearchKind.NOTE -> Icons.Rounded.MenuBook
            },
            contentDescription = null,
            // R11：搜索结果类型图标 → 中性
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    buildAnnotatedString {
                        highlightSpans(item.title, query).forEach { (piece, hit) ->
                            if (hit) withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)) {
                                append(piece)
                            } else append(piece)
                        }
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    color = titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (row.count > 1) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "×${row.count}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Text(
                // 2026-12-11 用户「同名信息粘成一条」：折叠行（count>1）副标题补
                // 「最新 ~ 最早」时间范围，粘住的几期至少看得清各在什么时候。
                if (row.count > 1) {
                    val times = row.items.mapNotNull { it.whenText.ifBlank { null } }
                    if (times.size >= 2) subtitleOf(item) + "（${times.first()} ~ ${times.last()}）"
                    else subtitleOf(item)
                } else subtitleOf(item),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** 打开一条结果：走 Router 跨页跳转（与抽屉其它行同一条路径）。
 *  2026-12-11：改收**折叠行**——重复日程跳模板编辑器时把代表条（最新一期）的日期
 *  preset 过去，否则编辑器显示模板自身的 start=系列最早一期（用户「点击强制跳最早一条」）。
 *  待办同理（presetDate 让编辑器定位到那一期而非锚点日）。
 */
private fun openSearchRow(row: SearchRowModel, onClose: () -> Unit) {
    val item = row.primary
    onClose()
    when (item.kind) {
        SearchKind.SCHEDULE -> Router.openSchedule("plan", item.id, presetDate = item.atMillis)
        SearchKind.TODO -> Router.openTodo("plan", item.id, presetDate = item.atMillis)
        SearchKind.NOTE -> Router.openNote(item.id)
    }
}
