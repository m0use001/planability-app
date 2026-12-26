package app.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 动效移植守卫（phone-c，2026-12-19 夜「动画也要完全移植」批）：把壳层切页、
 * 按压缩放、状态翻转抖动、子页钻入、窗口长宽比这五类最容易回退的点钉住。
 * 全部源码断言；每条都做过植入故障验证（见 ◆/phone-c.md 同日记录）。
 */
class MotionParityGuardTest {

    private fun src(rel: String): String {
        val a = File("src/main/kotlin/app/$rel")
        val f = if (a.isFile) a else File("desktop-app/src/main/kotlin/app/$rel")
        assertTrue(f.isFile, "源码不在了：$rel（候选：${a.path}）")
        return f.readText(Charsets.UTF_8).replace("\r\n", "\n")
    }

    private fun root(): File =
        File("src/main/kotlin/app").let { if (it.isDirectory) it else File("desktop-app/src/main/kotlin/app") }

    private fun allSources(): List<File> = root().walkTopDown()
        .filter { it.isFile && it.extension == "kt" }.toList()

    // ---- 1. 壳层切页：VerticalPager + 相邻弹簧/跨页自驱 + 跨 tab fade ----

    @Test
    fun `main shell pages slide in a vertical pager`() {
        val s = src("Main.kt")
        for (mark in listOf(
            "rememberPagerState(", "VerticalPager(", "userScrollEnabled = false",
            "beyondViewportPageCount = RAIL_TABS.size",
            "Motion.pageSlide()", "Motion.emphasizedEasing", "Motion.quickEffects()",
            "pageAlpha.animateTo(0f", "scrollToPage(idx)",
        )) {
            assertTrue(mark in s, "壳层切页缺：$mark")
        }
        // 跨多页不许走 animateScrollToPage（它会先瞬移到相邻页再慢滑——手机 2026-11-25 实测）：
        // 只有相邻（dist <= 1）才许 animateScrollToPage，跨页走 pagerState.scroll 逐帧。
        val adjacent = Regex("""if \(dist <= 1 \|\| pagePx <= 0\) \{\s*\n\s*pagerState\.animateScrollToPage""")
        assertTrue(adjacent.containsMatchIn(s), "相邻页判定（dist <= 1 → animateScrollToPage）没了")
        assertTrue("pagerState.scroll {" in s, "跨多页的逐帧自驱滚动（pagerState.scroll）没了")
    }

    // ---- 2. pressScale 铺开：可点元素挂按压反馈（手机 59 文件使用，桌面不许只剩 TimelineGrid） ----

    @Test
    fun `pressScale is spread across pages not just timeline`() {
        val files = allSources().filter {
            it.readText(Charsets.UTF_8).contains("pressScale(") &&
                !it.name.endsWith("Motion.kt")
        }.map { it.name }
        // 底线：除 Motion 定义处外至少 6 个文件在用（Chips/PaneBlocks/六页可点元素）
        assertTrue(files.size >= 6, "pressScale 覆盖面太窄（只有 $files）——手机端 59 个文件在用")
        // 逐页点名：这些页面的可点元素必须有按压反馈
        for (rel in listOf(
            "ui/common/Chips.kt", "ui/common/PaneBlocks.kt",
            "ui/profile/ProfilePane.kt", "ui/plan/PlanPane.kt", "ui/focus/FocusPane.kt",
            "ui/notes/NotesPane.kt", "ui/ChatPane.kt", "ui/home/HomePane.kt",
        )) {
            assertTrue("pressScale(" in src(rel), "$rel 缺 pressScale")
        }
    }

    @Test
    fun `pressScale sits before clip on pill-like elements`() {
        // 摆放铁律（手机 Motion.kt 实测）：graphicsLayer 挂卡片链必须在 clip 之前。
        // 抽查两个最常错的点：评分胶囊与树板行。
        // 第十四批：评分胶囊对齐手机改为 RoundedCornerShape(percent = 50) 全圆药丸（仍须 pressScale 在 clip 前）
        val home = src("ui/home/HomePane.kt")
        assertTrue(
            Regex("""pressScale\(\)\s*\n\s*\.clip\(RoundedCornerShape\(percent = 50\)\)""").containsMatchIn(home),
            "评分胶囊的 pressScale 必须在 clip 之前（摆后面只缩得到文字）"
        )
        val chat = src("ui/ChatPane.kt")
        assertTrue(
            Regex("""pressScale\(\)\s*\n\s*\.clip\(RoundedCornerShape\(12\.dp\)\)""").containsMatchIn(chat),
            "树板行 TreeRow 的 pressScale 必须在 clip 之前"
        )
    }

    // ---- 3. wobbleOn：一次性状态翻转（三处，红线=一个触发时刻只配一次、页级不给） ----

    @Test
    fun `wobbleOn covers the three one-shot state flips`() {
        // 待办状态胶囊（时间轴块内，三态翻转）
        val tg = src("ui/home/TimelineGrid.kt")
        assertTrue("wobbleOn(trigger = if (showCheck) 2 else if (percentDone > 0) 1 else 0, scaleTo = 1.12f)" in tg,
            "待办状态胶囊缺 wobbleOn（三态翻转值得被看见）")
        // 专注环（一个番茄跑完）
        val fp = src("ui/focus/FocusPane.kt")
        assertTrue("wobbleOn(trigger = finished, scaleTo = 1.03f)" in fp, "专注环缺完成态 wobbleOn")
        // 计划页待办「完成」胶囊
        val pp = src("ui/plan/PlanPane.kt")
        assertTrue("wobbleOn(trigger = status == \"done\", scaleTo = 1.08f)" in pp, "待办完成胶囊缺 wobbleOn")
    }

    // ---- 4. 子页钻入：三处 AnimatedContent + 过渡口径唯一来源 ----

    @Test
    fun `sub page drill-in uses animated content with single transition source`() {
        val push = src("ui/common/SubPagePush.kt")
        assertTrue("slideInHorizontally(Motion.standardSpatial())" in push, "子页过渡缺 standard 档横向滑入")
        assertTrue("Motion.quickEffects()" in push, "子页过渡淡入淡出必须走 effects 档")
        for ((rel, label) in listOf(
            "ui/info/InfoTabPane.kt" to "info-sub-push",
            "ui/profile/ProfilePane.kt" to "profile-sub-push",
            "ui/ChatPane.kt" to "chat-pane-push",
        )) {
            val s = src(rel)
            assertTrue("AnimatedContent(" in s, "$rel 缺 AnimatedContent")
            assertTrue("\"$label\"" in s, "$rel 缺 label=$label")
            assertTrue("subPageTransitionSpec(" in s, "$rel 没用唯一过渡口径 subPageTransitionSpec")
        }
        // transitionSpec 不是 @Composable：不许在 transitionSpec lambda 里调 composable 函数
        for (rel in listOf("ui/info/InfoTabPane.kt", "ui/profile/ProfilePane.kt", "ui/ChatPane.kt")) {
            val s = src(rel)
            val block = Regex("""transitionSpec = \{.*?\}""", RegexOption.DOT_MATCHES_ALL).findAll(s)
                .map { it.value }.toList()
            for (b in block) {
                assertTrue("remember(" !in b && "LaunchedEffect(" !in b,
                    "$rel 的 transitionSpec 里不许调 composable 函数：$b")
            }
        }
    }

    // ---- 5. 窗口长宽比自由：不锁比例、有下限、尺寸位置持久化 ----

    @Test
    fun `main window is freely resizable with persisted geometry`() {
        val s = src("Main.kt")
        assertTrue("WindowGeomStore.load(geomFile)" in s, "主窗启动没读 compose-window.properties")
        assertTrue("WindowGeomStore.save(" in s, "主窗几何没落盘")
        assertTrue("minimumSize = java.awt.Dimension(" in s, "主窗没设最小尺寸")
        // 自由长宽比 = 不锁：主窗 Window 不许 resizable = false（胶囊窗仍锁，别误伤）。
        // 截取从主窗 Window( 到 content lambda 开头 `) {` 为止（非贪婪，不吃进胶囊窗）。
        val mainWin = Regex("""Window\(\s*\n\s*onCloseRequest = \{ mainVisible = false \}[\s\S]*?title = "Planability",\s*\n\s*\) \{""")
            .find(s)
        assertTrue(mainWin != null, "主窗 Window(...) 结构变了，守卫要跟着更新")
        assertTrue("resizable" !in mainWin!!.value, "主窗不该锁 resizable（用户要自由拖长宽比）")
        val geom = src("shell/WindowGeom.kt")
        assertTrue("MIN_PX = 640" in geom && "MIN_H_PX = 480" in geom, "窗口下限不是 640×480")
    }

    // ---- 6. 第八批：编辑器进场/弹窗进场/分段指示滑动/置顶 wobble ----

    @Test
    fun `editor entrance dialog motion and sliding segment indicator ported`() {
        val motion = src("ui/common/Motion.kt")
        assertTrue("fun Modifier.editorContentEnter()" in motion && "translationY = 8.dp.toPx() * rise.value" in motion,
            "编辑器内容错峰进场（8dp 上滑+快淡入）缺失——手机 M3ETitleBar 同款")
        // 手机 29 个文件给 AlertDialog 挂 motionEnter；桌面必须零裸用
        val root = java.io.File("src/main/kotlin/app").let {
            if (it.isDirectory) it else java.io.File("desktop-app/src/main/kotlin/app")
        }
        val offenders = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { Regex("""(?<!androidx\.compose\.material3\.)\bAlertDialog\(""").containsMatchIn(it.readText(Charsets.UTF_8)) }
            .filter { !it.readText(Charsets.UTF_8).contains("motionEnter") }
            .map { it.name }
            .toList()
        assertTrue(offenders.isEmpty(), "这些页的 AlertDialog 缺 motionEnter 进场：$offenders")
        val chips = src("ui/common/Chips.kt")
        assertTrue("segIndicatorIndex" in chips && "animateColorAsState" in chips,
            "AppButtonGroup 必须是滑动指示胶囊+内容色渐变（手机 v53.2 同款，不是瞬时切底色）")
        val notes = src("ui/notes/NotesPane.kt")
        assertTrue("wobbleOn(trigger = note.optBoolean(\"pinned\")" in notes,
            "笔记置顶翻转缺 wobbleOn（手机 NotesScreen 同语义）")
    }

    // ---- 7. 第十四批：钻入/子页切换全部接入唯一过渡口径 + 评分胶囊对齐手机现版 ----

    @Test
    fun `page transitions wired into drill-in pages and score pill matches phone (batch 14)`() {
        // 用户 2026-12-20 截图点名「很多地方还是没有接入页面动画」：逐页把裸 if/else 切整页
        // 的地方接上 AnimatedContent + subPageTransitionSpec（手机 BoardDrill / PredictiveBackOverlay 等价）。
        val cases = listOf(
            Triple("ui/home/HomePane.kt", listOf("home-sub-push", "home-sub-push-narrow"), "subPageTransitionSpec(targetState != null)"),
            Triple("ui/focus/FocusPane.kt", listOf("focus-sub-push"), "subPageTransitionSpec(targetState != null)"),
            Triple("ui/plan/PlanPane.kt", listOf("plan-editor-push", "plan-editor-push-narrow"), "subPageTransitionSpec(targetState.isNotBlank())"),
            Triple("ui/notes/NotesPane.kt", listOf("notes-book-edit-push", "notes-level-push"), "subPageTransitionSpec(targetState > initialState)"),
            Triple("ui/ChatPane.kt", listOf("chat-right-push"), "subPageTransitionSpec(targetState != \"\")"),
            Triple("ui/files/FilesPane.kt", listOf("files-viewer-push"), "subPageTransitionSpec(targetState != null)"),
            Triple("ui/memories/MemoriesPane.kt", listOf("memories-detail-push"), "subPageTransitionSpec(targetState != null)"),
            Triple("ui/automation/AutomationsPane.kt", listOf("autos-detail-push"), "subPageTransitionSpec(targetState != null)"),
        )
        for ((rel, labels, spec) in cases) {
            val s = src(rel)
            assertTrue("AnimatedContent(" in s, "$rel 缺 AnimatedContent（页面切换又裸切了）")
            for (label in labels) assertTrue("\"$label\"" in s, "$rel 缺 transition label=$label")
            assertTrue(spec in s, "$rel 没用唯一过渡口径 $spec（别自己写 transitionSpec）")
        }
        // 旧裸切残留检查：HomePane 的评分详情不许再是裸 if/else（宽窄两处都包了 → 至少 2 个 AnimatedContent）
        val home = src("ui/home/HomePane.kt")
        assertTrue(Regex("""AnimatedContent\(""").findAll(home).count() >= 2, "HomePane 宽/窄两处评分详情都要包 AnimatedContent")
        // 评分胶囊对齐手机 HomeCards.ScorePill 现版：评分+完成标签(0.75)+大数字(titleMedium Bold)+
        // 数字滚动 animateFloatAsState(Motion.quick)+基线对齐+全圆药丸+语义 contentDescription
        assertTrue("\"评分\"" in home && "\"完成\"" in home, "评分胶囊缺「评分/完成」标签（旧版只写「评分 N │ ◔ P%」）")
        assertTrue("◔" !in home, "旧的 ◔ 字符版评分胶囊回来了")
        assertTrue("animateFloatAsState(score.score.toFloat()" in home && "animateFloatAsState(pct.toFloat()" in home,
            "评分/完成率数字必须 animateFloatAsState 滚动过渡（手机 v47 同款，不再跳变）")
        assertTrue("alignByBaseline()" in home, "评分胶囊四段必须基线对齐（手机 2026-10-25 定案）")
        assertTrue("RoundedCornerShape(percent = 50)" in home, "评分胶囊必须全圆药丸")
        assertTrue("查看评分详情" in home, "评分胶囊缺语义 contentDescription（手机同款）")
        assertTrue("tertiaryContainer" in home, "评分胶囊是状态展示，用第三色容器（手机同款）")
    }
}