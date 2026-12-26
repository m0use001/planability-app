package app.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 逐页构成守卫（phone-c，2026-12-19 第二批）：把「平板模式真源」里每页最容易回退的几点钉住。
 * 全部是源码断言（不依赖渲染），每条都做过植入故障验证（见 ◆/phone-c.md 同日记录）。
 * 参照图：`D:\◆\ws-ref-shots\tablet-truth-20261219\`。
 */
class PageParityGuardTest {

    private fun src(rel: String): String {
        val a = File("src/main/kotlin/app/$rel")
        val f = if (a.isFile) a else File("desktop-app/src/main/kotlin/app/$rel")
        assertTrue(f.isFile, "源码不在了：$rel（候选：${a.path}）")
        return f.readText(Charsets.UTF_8).replace("\r\n", "\n")
    }

    /** 筛选胶囊只有一个来源（Chips.kt 里的 AppFilterChip）；页面裸用 FilterChip = 选中态会掉回紫红。 */
    @Test
    fun `no page uses raw FilterChip`() {
        val root = File("src/main/kotlin/app").let { if (it.isDirectory) it else File("desktop-app/src/main/kotlin/app") }
        val offenders = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { !it.path.replace('\\', '/').endsWith("ui/common/Chips.kt") }
            .filter { Regex("""(?<!App)\bFilterChip\(""").containsMatchIn(it.readText(Charsets.UTF_8)) }
            .map { it.name }
            .toList()
        assertTrue(offenders.isEmpty(), "这些页面还在裸用 FilterChip（选中态会掉回 secondaryContainer 紫红）：$offenders")
    }

    @Test
    fun `plan page has connected segments four ranges and board fab`() {
        val s = src("ui/plan/PlanPane.kt")
        for (mark in listOf(
            "AppButtonGroup(", "\"近7天\"", "\"近30天\"", "\"已归档\"", "过期 \$overdueCount",
            // 第七批：FAB 换手机同款 MediumFab（圆形 primaryContainer，贴板右下角）
            "MediumFab(", "PaneStatRow(", "PaneSectionBlock(", "PaneChip(", "ProjectTag(",
        )) {
            assertTrue(mark in s, "计划页缺：$mark")
        }
        // 新建入口是板内 FAB，不是板头文字钮
        assertTrue("Text(\"新建\")" !in s, "计划页板头不该再有「新建」文字钮（手机是板内 FAB）")
    }

    @Test
    fun `plan editor mirrors phone editor scaffold (2026-12-20 batch 8)`() {
        val s = src("ui/plan/PlanPane.kt")
        // 手机 EditorScaffold embedded：52dp 板内头 + 返回 / 标题 / 保存 TextButton / 中性垃圾桶 + 确认框
        assertTrue("height(52.dp)" in s, "编辑器板头必须 52dp（手机 EditorScaffold embedded）")
        assertTrue("Text(\"保存\", style = MaterialTheme.typography.labelLarge)" in s,
            "保存必须在板头右侧（手机 v56.2），不是正文底部大按钮")
        assertTrue("Icons.Rounded.Delete" in s && "删除后可在回收站恢复" in s,
            "删除必须中性垃圾桶 + 确认框（旧版红色文字钮回来了）")
        // 旧版 5 个描边输入框全部回归红
        assertTrue("label = { Text(\"日期（yyyy-MM-dd）\") }" !in s, "日期手打输入框回来了（手机是日期药丸）")
        assertTrue("label = { Text(\"开始（HH:mm）\") }" !in s, "开始时间手打输入框回来了（手机是时间段药丸）")
        assertTrue("DateTimePill(" in s, "日期/时间必须走药丸（手机 Editors.DateTimePill）")
        assertTrue("LevelSlider(\"重要性\"" in s, "五档重要度滑块缺失（手机 LevelSlider）")
        assertTrue("inactiveTrackColor" in s, "滑块 inactive 轨道必须显式中性色（CMP 默认粉红，实拍抓到）")
        assertTrue("AppIconFilterChip(" in s, "有时间/无时间必须带图标胶囊（手机 FilterChip）")
        assertTrue("editorContentEnter()" in s, "编辑器内容错峰进场缺失（手机 editorContentEnter）")
        assertTrue("PlanPriority" in s && "priorityOf(fields.importance)" in s,
            "重要度→priority 契约缺失（手机 PriorityMap 同口径）")
        // 手机真源挂账：重复/地点/标签/提醒/附件无数据链，不许摆假控件
        // 钉「构造函数调用」而不是中文词——注释里写「挂账：重复/地点/标签/提醒」也会被朴素包含命中
        for (fake in listOf("RemindChipRow(", "NoteMapPicker(", "LabelEditorRow(", "AttachmentSection(")) {
            assertTrue(fake !in s, "桌面无数据链的「$fake」控件不许摆（假旋钮纪律）")
        }
    }

    @Test
    fun `focus page has big centered ring dropdown duration and pill button`() {
        val s = src("ui/focus/FocusPane.kt")
        for (mark in listOf(
            "size(400.dp)", "heightIn(min = maxHeight - 24.dp)", "detectTapGestures(onDoubleTap",
            "分钟 ▾", "Icons.Rounded.PlayArrow", "PaneSectionBlock(", "PaneStatRow(", "PaneTitleRow(", "去计划页 ›",
        )) {
            assertTrue(mark in s, "专注页缺：$mark")
        }
        // 手机宽屏没有独立「重置」小钮（双击环重置），四个时长 chip 也收成一枚下拉胶囊
        assertTrue("TextButton(onClick = ::abandon)" !in s, "专注页不该再摆「重置」文字钮（改环上双击）")
        assertTrue("FOCUS_PRESETS.forEach { m ->\n                    FilterChip" !in s, "时长档必须是一枚下拉胶囊")
    }

    @Test
    fun `notes page keeps recent pane in secondary frame and body field`() {
        val s = src("ui/notes/NotesPane.kt")
        // 第七批起初值带出图钩子（TABLETSHOT_OPEN_NOTE 直开编辑器）——正常态仍须从 1 起
        assertTrue("mutableIntStateOf(if (shotOpenNote) 3 else if (shotOpenBook) 2 else 1)" in s, "笔记页起始 level=1（pane 0 是最近笔记副框）")
        // 第十七批 pane 0 注释改为搜索切换块说明（搜索板/最近笔记二选一），顺序语义不变
        val iRecent = s.indexOf("pane 0：")
        val iGrid = s.indexOf("pane 1：笔记本网格")
        assertTrue(iRecent in 0 until iGrid, "panes 顺序必须是 [搜索切换/最近笔记, 网格, 列表, 编辑器]")
        // 第七批：笔记 FAB 同样换 MediumFab（圆形，板底居中）
        for (mark in listOf("RecentNotesPane(", "MediumFab(", "PaneEmptyBlock(", "篇 · ", "\"笔记\"")) {
            assertTrue(mark in s, "笔记页缺：$mark")
        }
        // 正字段 = Electron 库的 body（此前误读写 content → 打开已有笔记是空的）；
        // 第七批编辑器翻正后编辑态只有一个 TextFieldValue（editMd），标题由首行派生
        assertTrue("rec.put(\"body\", editMd.text)" in s, "笔记正文必须写回 body 字段")
        assertTrue("put(\"content\", editMd.text)" !in s, "不许再写平行字段 content")
    }

    @Test
    fun `info tab puts content left and workbench tree right`() {
        val s = src("ui/ChatPane.kt")
        // 用户 11-21 拍板：内容板左、树板右（与其他页「列表左详情右」相反，勿纠正）
        assertTrue("fixedFirst = true" !in s, "信息页不能再把会话列表钉在左边（结构反了）")
        val iPrimary = s.indexOf("primary = {")
        val iSecondary = s.indexOf("secondary = {")
        assertTrue(iPrimary in 0 until iSecondary, "primary 在前")
        assertTrue(s.indexOf("ChatLandingPane(") in iPrimary until iSecondary, "左板必须是落地页/对话")
        assertTrue(s.indexOf("WorkbenchTreePane(") > iSecondary, "右板必须是工作台树板")
        assertTrue("BoardLayout.DetailWidth" in s, "右板定宽 380（与其它页同口径，不是 300）")
    }

    @Test
    fun `trash screen exists because delete copy promises it (batch 10)`() {
        // 删除确认文案一直写着「可在回收站恢复」，此前桌面却没有回收站页——文案承诺了做不到的事。
        val trash = src("ui/profile/TrashPane.kt")
        for (mark in listOf(
            "回收站是空的", "恢复", "彻底删除", "AppButtonGroup(",
            "store.restore(", "store.purge(", "store.load(",
        )) {
            assertTrue(mark in trash, "回收站缺：$mark")
        }
        // 三个集合与删除入口 softDelete 的集合同名（写死别的名字就恢复不到刚删的那条）
        for (c in listOf("\"schedules\"", "\"todos\"", "\"notes\"")) {
            assertTrue(c in trash, "回收站必须覆盖集合 $c")
        }
        // 墓碑判据：只显示带 deletedAt 的行（用 live() 会一条都看不到）
        assertTrue("deletedAt" in trash, "必须按 deletedAt 墓碑筛，用 live() 会显示不出任何东西")
        // 接进 ProfileSubPage（枚举 Trash 不许再落 PendingNote）
        val profile = src("ui/profile/ProfilePane.kt")
        assertTrue("ProfileSub.Trash -> TrashPane(" in profile, "回收站没接进我的页二级分发")
        assertTrue("ProfileSub.Trash -> SubScroll" !in profile, "回收站又落回 PendingNote 占位了")
        // JsonStore 三方法在（行为门在 desktop-core JsonStoreTest）。
        // 测试 cwd = desktop-app 模块目录 → 跨模块要 ../ 候选（双候选防假绿）。
        val storeFile = listOf(
            "src/main/kotlin/io/github/m0use001/planability/desktop/core/store/JsonStore.kt",
            "desktop-core/src/main/kotlin/io/github/m0use001/planability/desktop/core/store/JsonStore.kt",
            "../desktop-core/src/main/kotlin/io/github/m0use001/planability/desktop/core/store/JsonStore.kt",
        ).map { File(it) }.firstOrNull { it.isFile }
        assertTrue(storeFile != null, "JsonStore 源码不在了（三个候选都没命中）")
        val store = storeFile!!.readText(Charsets.UTF_8)
        for (m in listOf("fun restore(", "fun purge(", "fun emptyTrash(")) {
            assertTrue(m in store, "JsonStore 缺 $m（回收站恢复/彻底删除/清空）")
        }
    }

    @Test
    fun `home calendar card opens full month view (batch 19)`() {
        val main = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/kotlin/app/Main.kt"))
        val home = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/kotlin/app/ui/home/HomePane.kt"))
        // 首页「日历」快捷卡从「跳计划 tab」改为开全屏月历（第二十三批数据链通后副标题
        // 改回手机原文案「月视图 · 倒数日」——HomeCards.kt 同款）
        assertTrue("onOpenCalendar = { calendarOpen = true }" in main, "首页日历卡未接 calendarOpen")
        assertTrue("onClick = onOpenCalendar" in home && "月视图 · 倒数日" in home,
            "日历卡未接 onOpenCalendar 或副标题未与手机真源一致（月视图 · 倒数日）")
        assertTrue("app.ui.home.CalendarPane(wiring.store" in main, "MainPage 未渲染 CalendarPane")
        // 第二十三批：dump 契约补导 countdowns → 月历角标+Flag 入口+倒数日列表页全部接真数据
        val cal = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/kotlin/app/ui/home/CalendarPane.kt"))
        assertTrue("live(\"countdown" in cal, "月历未读 countdowns 集合")
        assertTrue("CountdownCore.marks(" in cal, "月历未接倒数日角标聚合")
        assertTrue("hasCountdown" in cal, "DayCell 缺角标绘制")
        assertTrue("showCountdowns" in cal && "CountdownPane(store" in cal, "Flag 入口未接倒数日列表页")
        assertTrue("Icons.Rounded.Flag" in cal, "缺手机同位的倒数日 Flag 入口")
        val pane = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/kotlin/app/ui/home/CountdownPane.kt"))
        assertTrue("store.upsert(" in pane && "\"countdowns\"" in pane, "倒数日页缺保存（假页面纪律）")
        assertTrue("store.purge(" in pane, "倒数日页缺删除")
        assertTrue("MonthAgg.completion(" in cal && "MonthAgg.dayItems(" in cal, "月历缺完成度环/当日事项聚合")
    }

    /** 第二十四批 Top9：编辑器地点/标签 + 分类管理页（dump 补字段后反转挂账）。 */
    @Test
    fun `plan editor place and labels wired with category manager (batch 24)`() {
        val plan = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/kotlin/app/ui/plan/PlanPane.kt"))
        // 编辑器：字段读写 + 表单输入 + 保存写回——**两路保存点（宽屏/窄窗）都必须接**
        // （批24 replace_all 只匹配到宽屏一路，窄窗漏到批26 才被植入脚本 count==2 抓出）
        assertTrue("place = rec.optString(\"place\")" in plan, "编辑器未读 place 字段")
        assertTrue("labels = rec.optString(\"labels\")" in plan, "编辑器未读 labels 字段")
        assertTrue(
            plan.split("out.put(\"labels\", fields.labels)").size - 1 == 2,
            "labels 写回必须宽屏/窄窗两路都接（实际 ${plan.split("out.put(\"labels\", fields.labels)").size - 1} 处）",
        )
        assertTrue(
            plan.split("out.put(\"repeatType\", fields.repeatType)").size - 1 == 2,
            "repeatType 写回必须两路都接",
        )
        assertTrue("from已有地点选" in plan || "从已有地点选" in plan, "缺地点下拉候选")
        // 挂账注释随批次进化（批24「地点/标签已接」→ 批26「重复/提醒/百分比已接」）：
        // 钉「注释如实反映已接/未接」的结构——已接清单必须出现、附件死链必须注明
        assertTrue(
            "地点/标签" in plan && "重复/提醒/百分比已接" in plan && "附件不摆" in plan,
            "编辑器 KDoc 未如实反映各字段接线状态（已接清单/附件死链）",
        )
        // ⋮ 入口 + 整板切换
        assertTrue("Text(\"分类管理\")" in plan, "计划页 ⋮ 缺分类管理入口")
        assertTrue("CategoryPane(store = store" in plan, "未接分类管理整板")
        // 分类管理页：真读写
        val cat = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/kotlin/app/ui/plan/CategoryPane.kt"))
        assertTrue("store.upsert(\"categories\"" in cat, "地点保存必须走 upsert 真写")
        assertTrue("store.purge(\"categories\"" in cat, "地点删除必须走 purge 真删")
        assertTrue("renameLabelEverywhere" in cat && "deleteLabelEverywhere" in cat, "标签改名/删除必须扫全库")
        // 钉调用形态而非单词：KDoc 里解释「为何没有地图」会提到 MapPicker，单词判据会假红
        assertTrue(
            "MapPickerSheet(" !in cat && "地图选点在手机端" in cat,
            "桌面无地图 SDK——不摆地图选点假入口，且必须写明在手机端",
        )
    }

    /** 第二十五批 Top10：打卡面板（只读诚实子集——动作/完成率都在手机端）。 */
    @Test
    fun `checkin board wired read-only with honest boundary (batch 25)`() {
        val plan = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/kotlin/app/ui/plan/PlanPane.kt"))
        assertTrue("Text(\"打卡面板\")" in plan, "计划页 ⋮ 缺打卡面板入口")
        assertTrue("CheckinPane(store = store" in plan, "未接打卡面板整板")
        val pane = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/kotlin/app/ui/plan/CheckinPane.kt"))
        assertTrue("upsert" !in pane && "purge" !in pane, "只读面板不许写库（无回流通道，写了会被同步覆盖）")
        assertTrue("打卡动作在手机端" in pane, "必须写明打卡动作在手机端")
        assertTrue("CheckinCore.candidates" in pane && "CheckinCore.streak" in pane, "统计必须走纯函数")
        // dump 数据链：todos 的监督/数据记录配置必须已进契约（双候选防 cwd 假绿）
        val contract = listOf(
            "../shared/src/jvmShared/kotlin/io/github/m0use001/planability/shared/DumpContract.kt",
            "shared/src/jvmShared/kotlin/io/github/m0use001/planability/shared/DumpContract.kt",
        ).mapNotNull { p ->
            runCatching { java.nio.file.Files.readString(java.nio.file.Path.of(p)) }.getOrNull()
        }.firstOrNull { "supervisionEnabled" in it }
        assertTrue(contract != null, "dump 契约缺监督/数据记录字段（或找不到 DumpContract.kt）")
    }

    /** 第二十六批：重复/提醒/百分比三节进编辑器（dump 补字段后反转最后一批可翻挂账）。 */
    @Test
    fun `editor repeat remind percent wired (batch 26)`() {
        val plan = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/kotlin/app/ui/plan/PlanPane.kt"))
        // 三节 UI
        assertTrue("SectionLabel(\"重复与结束\")" in plan, "缺重复与结束节")
        assertTrue("SectionLabel(\"提醒\")" in plan, "缺提醒节")
        assertTrue("SectionLabel(\"百分比进度\")" in plan, "缺百分比进度节")
        // 档位与手机同枚举
        assertTrue("\"interval\" to \"每N天\"" in plan && "\"daily\" to \"每天\"" in plan, "重复档位与手机 Recurrence 枚举不对齐")
        assertTrue("提前1小时" in plan, "提醒档位缺手机同款「提前1小时」")
        // 保存写回
        assertTrue("out.put(\"repeatType\", fields.repeatType)" in plan, "保存未写 repeatType")
        assertTrue("out.put(\"remindMin\", fields.remindMin)" in plan, "保存未写 remindMin")
        assertTrue("out.put(\"percentDone\"" in plan, "保存未写 percentDone")
        assertTrue("permanent" in plan, "重复且无截止=常驻 语义缺失")
        // 诚实边界：日程 repeatRule 不写（序列化格式风险）+ 提醒在手机响 + 单日例外在手机
        assertTrue("repeatRule 序列化格式桌面不写" in plan, "必须写明日程重复在手机改")
        assertTrue("提醒在手机端响" in plan, "必须写明桌面无通知引擎")
        // dump 契约侧
        val contract = listOf(
            "../shared/src/jvmShared/kotlin/io/github/m0use001/planability/shared/DumpContract.kt",
            "shared/src/jvmShared/kotlin/io/github/m0use001/planability/shared/DumpContract.kt",
        ).mapNotNull { p ->
            runCatching { java.nio.file.Files.readString(java.nio.file.Path.of(p)) }.getOrNull()
        }.firstOrNull { "repeatType" in it && "percentDone" in it && "repeatRule" in it }
        assertTrue(contract != null, "dump 契约缺重复/百分比字段")
    }
}
