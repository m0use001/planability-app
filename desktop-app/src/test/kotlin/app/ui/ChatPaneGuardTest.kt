package app.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * P2 门：Chat 最小版结构守卫（源码断言；每条都做过植入故障验证——
 * 把 appendHistory 挪出 RunDone / 删掉 880 限宽后对应断言 FAIL）。
 */
class ChatPaneGuardTest {

    private val chatSrc: String by lazy {
        java.nio.file.Files.readString(java.nio.file.Path.of("src/main/kotlin/app/ui/ChatPane.kt"))
    }
    private val ledgerSrc: String by lazy {
        java.nio.file.Files.readString(java.nio.file.Path.of("src/main/kotlin/app/ui/ChatSessionsLedger.kt"))
    }

    @Test
    fun `sessions ledger shares electron chat_sessions contract`() {
        assertTrue("\"chat_sessions.json\"" in ledgerSrc, "必须读写 dataDir/chat_sessions.json（与 Electron 互通）")
        // tool 轨道同形状：[tool results] 文本条目 + assistant tool_calls 数组
        assertTrue("\"[tool results]\\n\"" in chatSrc, "工具结果按 [tool results] 文本条目落账（Electron 同形状）")
        assertTrue("\"tool_calls\"" in chatSrc, "assistant 条目带 tool_calls 数组")
        assertTrue("createdAt" in ledgerSrc && "updatedAt" in ledgerSrc && "pinned" in ledgerSrc, "会话元数据字段齐全")
    }

    @Test
    fun `turn entries are appended only on run done`() {
        // 落账时机 = RunDone（流式中途不写盘，半截回合不进账本）
        val runDoneIdx = chatSrc.indexOf("is io.github.m0use001.planability.desktop.core.agents.AgentEvent.RunDone")
        val appendIdx = chatSrc.indexOf("ledger.appendHistory(sessionId, out)")
        assertTrue(runDoneIdx in 0 until appendIdx, "appendHistory 必须在 RunDone 分支内")
    }

    @Test
    fun `conversation column is capped at 880dp`() {
        assertTrue("880.dp" in chatSrc, "消息列表限宽 880dp（手机端聊天宽屏铁律）")
    }

    @Test
    fun `narrow window falls back to single column`() {
        assertTrue("canSplit()" in chatSrc, "窄窗单列回退")
        assertTrue("newSession" in chatSrc, "窄窗有新建会话入口")
    }

    @Test
    fun `session history reloads into lines on open`() {
        assertTrue("historyOf(id)" in chatSrc, "打开会话要回放 history")
        assertTrue("role == \"assistant\"" in chatSrc && "role == \"user\"" in chatSrc, "按 role 还原行")
    }

    @Test
    fun `ledger roundtrips entries`() {
        // 纯 JVM 行为测试：临时目录建会话 → 追加历史 → 重载读到（含 [tool results] 与 tool_calls）
        val dir = java.nio.file.Files.createTempDirectory("chat-ledger").toFile()
        val l = ChatSessionsLedger(dir)
        val id = l.create("测试会话")
        l.appendHistory(
            id, listOf(
                org.json.JSONObject().put("role", "user").put("content", "帮我记一条待办"),
                org.json.JSONObject().put("role", "assistant").put("content", "已记")
                    .put("tool_calls", org.json.JSONArray().put(org.json.JSONObject()
                        .put("id", "call_1").put("type", "function")
                        .put("function", org.json.JSONObject().put("name", "todo_add").put("arguments", "{}")))),
                org.json.JSONObject().put("role", "user").put("content", "[tool results]\n{\"ok\":true}"),
            )
        )
        val l2 = ChatSessionsLedger(dir)
        val meta = l2.list().first()
        assertEquals("测试会话", meta.title)
        // 可选 project 字段往返（右板「项目与会话」分组真源；旧账本无此键 = 空串）
        val pid = l2.create("挂项目会话", "p_1")
        val pidMeta = ChatSessionsLedger(dir).list().first { it.id == pid }
        assertEquals("p_1", pidMeta.project)
        assertEquals("", meta.project, "不传 project 的会话字段必须为空串（未归类）")
        val history = l2.historyOf(id)
        assertEquals(3, history.size)
        assertTrue(history[2].optString("content").startsWith("[tool results]"))
        assertEquals("todo_add", history[1].optJSONArray("tool_calls")!!.getJSONObject(0)
            .optJSONObject("function")!!.optString("name"))
        assertEquals("user", history[0].optString("role"))
    }

    @Test
    fun `ledger can replace history for rewind`() {
        // 检查点回滚的账本对齐：replaceHistory 整段替换（不是 append）
        val dir = java.nio.file.Files.createTempDirectory("chat-ledger-rw").toFile()
        val l = ChatSessionsLedger(dir)
        val id = l.create("回滚会话")
        l.appendHistory(id, listOf(
            org.json.JSONObject().put("role", "user").put("content", "第一条"),
            org.json.JSONObject().put("role", "assistant").put("content", "答"),
        ))
        l.replaceHistory(id, listOf(org.json.JSONObject().put("role", "user").put("content", "第一")))
        assertEquals(1, ChatSessionsLedger(dir).historyOf(id).size, "replaceHistory 必须整段替换而不是追加")
        assertTrue("fun replaceHistory" in ledgerSrc, "账本必须提供 replaceHistory（回滚对齐用）")
    }

    @Test
    fun `info tab mirrors phone composition (2026-12-20 device evidence)`() {
        // 对话板头：返回 + ⋮（手机 InfoCenterScreen 同构；旧桌面版对话板没有板头，
        // 用户截图里那块「空板」就是缺了它——见 ◆/phone-c.md 2026-12-20）
        assertTrue("Icons.Rounded.ArrowBack" in chatSrc, "对话板缺返回板头（手机同构）")
        assertTrue("Icons.Rounded.MoreVert" in chatSrc, "对话板头缺 ⋮ 菜单")
        // 对话输入卡 = 无边框圆卡（手机对话卡同构；无边框只许用在对话卡）
        assertTrue("FilledIconButton" in chatSrc, "输入卡缺圆形发送（手机同构）")
        assertTrue("borderlessFieldColors()" in chatSrc, "对话输入卡必须无边框")
        // 落地页：问候左对齐 + 问候语与手机 ChatComponents.greetingText 逐字同源
        val landing = chatSrc.substringAfter("private fun ChatLandingPane(")
        assertTrue("horizontalAlignment = Alignment.Start" in landing, "落地页问候必须左对齐（手机真机 2026-12-20）")
        assertTrue(
            "早上好，今天从哪开始？" in chatSrc && "下午好，继续推进" in chatSrc,
            "问候语必须与手机 greetingText 同源（2026-12-20 源码对账）",
        )
        assertTrue("早上好，新的一天" !in chatSrc, "旧桌面自造问候语回来了")
        // 落地输入域 = 描边 3 行起（手机 OutlinedTextField minLines 3 / 14dp 圆角）
        assertTrue("minLines = 3" in landing, "落地输入域必须 3 行起（手机同构）")
        assertTrue("向工作台提问" in landing, "落地页输入框占位符与手机同源")
        // 今日安排 = 手机宽屏首页**有**这一节（InfoHomePanels.InfoTodayPlanPanel 同构），读真库
        // （2026-12-20 凌晨上一批误信「手机没有」删掉，真机 + 源码双证翻正）
        assertTrue("\"今日安排\"" in landing, "落地页缺手机同构的今日安排卡")
        assertTrue(
            "store.live(\"schedules\")" in chatSrc && "store.live(\"todos\")" in chatSrc,
            "今日安排必须读真库 schedules/todos（不摆假行）",
        )
        // 右板：详细设置 = 下钻行（滚到底部入口组），不是就地折叠组（手机 WorkbenchDrawer 同语义）
        val tree = chatSrc.substringAfter("private fun WorkbenchTreePane(")
        assertTrue("\"详细设置\"" in tree, "右板缺详细设置下钻行")
        assertTrue("animateScrollTo" in tree, "详细设置必须滚到底部入口组（手机同语义）")
        assertTrue("settingsOpen" !in tree, "详细设置就地折叠组回来了（手机是下钻行）")
        // 第十三批：节标题按手机 WorkbenchDrawer 从 BoardSectionTitle 改为 labelMedium primary SemiBold
        assertTrue("\"项目与会话\"" in tree && "typography.labelMedium" in tree, "右板缺手机同构的项目与会话节标题")
        assertTrue("data.projects.filter { it.optString(\"name\") != \"信息提取\" }.forEach" in tree,
            "项目行必须按手机口径排除「信息提取」系统项目（WorkbenchDrawer 2026-11-15 定案）")
        assertTrue("管理全部会话" in tree, "右板缺管理全部会话入口（手机 TextButton 同构）")
        assertTrue("BoardSectionTitle(\"管理\")" !in tree, "手机右板没有「管理」节标题")
        // 启动停落地页（手机口径）：不许再自动打开最近会话（旧行为=用户看到空对话板）
        assertTrue(
            "if (first != null) openSession(first.id) else newSession()" !in chatSrc,
            "启动自动打开最近会话的回退写法回来了（手机停落地页）",
        )
        assertTrue("TABLETSHOT_OPEN_FIRST_SESSION" in chatSrc, "出图钩子没了（tabletshot 对话态截不了）")
    }

    @Test
    fun `checkpoint ui wired to session history core`() {
        // 入口常驻（板头「检查点」）+ 回滚后 transcript→账本对齐 + 旧会话回填 transcript
        assertTrue("showCheckpoints = true; refreshCheckpoints()" in chatSrc, "检查点面板入口必须常驻板头")
        assertTrue("wiring.sessionHistory.pushCheckpoint" in chatSrc, "打点走 core SessionHistory")
        assertTrue("wiring.sessionHistory.rewindTo" in chatSrc, "回滚走 core SessionHistory")
        assertTrue("ledger.replaceHistory(sessionId, msgs.map { transcriptToLedgerEntry(it) })" in chatSrc,
            "回滚后账本必须跟着 transcript 对齐（否则界面显示与模型记忆漂移）")
        assertTrue("wiring.sessionHistory.seedIfEmpty" in chatSrc, "旧会话打开时回填 transcript（模型看得见前文）")
        assertTrue("之后的对话都会被丢弃" in chatSrc, "回滚确认卡必须说明代价（danger 级语义）")
    }

    @Test
    fun `workbench tree mirrors phone drawer components (batch 13)`() {
        // 用户 2026-12-20 截图点名：项目胶囊没与手机同步（「这只是其中之一」）。
        // 逐构件对手机 WorkbenchDrawer.kt：TreeGroupRow / SessionTreeRow / LeafRow / DrawerActionRow。
        val tree = chatSrc.substringAfter("private fun WorkbenchTreePane(")
        // 1) 项目胶囊 = 全圆角 40dp + 48dp 尾块 + SemiBold 标题（手机 TreeGroupRow）
        val group = chatSrc.substringAfter("private fun TreeGroupRowBox(").substringBefore("/** 叶子行")
        assertTrue("RoundedCornerShape(percent = 50)" in group, "分组行必须全圆角胶囊（percent=50），不是 10dp 圆角方块")
        assertTrue("height(40.dp)" in group, "分组行必须固定 40dp 行高（手机 DRAWER_ROW_PARENT）")
        assertTrue("top = 4.dp, bottom = 4.dp" in group, "分组行上下 4dp 透缝（手机同构）")
        assertTrue("size(48.dp)" in group && "width(48.dp)" in group, "尾部 48dp 固定块（⋮ 居中 / 无菜单等宽占位）")
        assertTrue("fontWeight = FontWeight.SemiBold" in group, "项目标题必须 SemiBold（手机 TreeGroupRow）")
        assertTrue("Icons.Rounded.ExpandMore" !in group && "Icons.Rounded.ExpandLess" !in group, "手机分组行没有展开 chevron（展开由 Folder→FolderOpen 表达）")
        // 2) 项目 ⋮ 菜单：手机项里有数据链的三项 + 无数据链的三项不许假装
        assertTrue("onNewIn(pid)" in tree && "\"新建对话\"" in tree, "项目菜单缺「新建对话」")
        assertTrue("store.upsert(\"projects\"" in tree, "项目菜单「重命名」必须真写 projects.json")
        assertTrue("onProjectDetail(pid)" in tree, "项目菜单缺「项目详情」")
        assertTrue("Text(\"新建子文件夹\")" !in tree && "Text(\"添加文件\")" !in tree, "无 folders 表/文件选择通道——不许摆假菜单项")
        assertTrue("Text(\"归档\")" !in tree, "projects.json 无 archived 字段——不许摆假归档项")
        // 3) 展开内容 = 项目数据子文件夹（项目记忆/项目文件 leaf）+ 会话叶（手机同构）
        assertTrue("\"项目数据\"" in tree && "\"项目记忆\"" in tree && "\"项目文件\"" in tree, "展开缺「项目数据 → 项目记忆/项目文件」leaf")
        assertTrue("projectFileCount(dataDir, pname)" in tree, "项目文件计数必须读真目录（library/<项目>）")
        assertTrue("onOpenSub?.invoke(\"memories\")" in tree && "onOpenSub?.invoke(\"files\")" in tree, "两个 leaf 必须真跳子页")
        // 4) 会话叶 SessionTreeRow 同构
        val sess = chatSrc.substringAfter("private fun SessionRow(").substringBefore("/** 动作行")
        assertTrue("Icons.Rounded.Chat" in sess, "会话叶缺 chat 图标（手机 SessionTreeRow）")
        assertTrue("treeRelTime(s.updatedAt)" in sess, "会话叶必须用手机 relTime")
        assertTrue("size(48.dp)" in sess, "会话叶尾部 48dp ⋮（与分组行同竖线）")
        assertTrue("\"移动到…\"" in sess && "\"重命名\"" in sess && "\"删除\"" in sess, "会话 ⋮ 菜单缺项（移动/重命名/删除）")
        assertTrue("ledger.setProject(" in tree && "ledger.delete(" in tree && "ledger.rename(" in tree, "会话菜单必须落账本真方法")
        // 5) 自动化文件夹（手机 v53.4 同构）：可展开 + 设置 leaf + 空提示 + 任务夹
        assertTrue("\"自动化设置\"" in tree && "\"暂无自动化任务\"" in tree, "自动化文件夹展开内容缺（设置入口/空提示）")
        assertTrue("automationTriggerLabel(a)" in tree, "任务夹 badge 必须用触发器文案")
        // 6) 动作行 = 手机 DrawerActionRow（40dp 高 / clip12），底部 14/线/10 几何
        val action = chatSrc.substringAfter("private fun TreeRow(")
        assertTrue("height(40.dp)" in action && "RoundedCornerShape(12.dp)" in action, "动作行必须 40dp 高（手机 DrawerActionRow）")
        assertTrue("Spacer(Modifier.height(14.dp))" in tree && "HorizontalDivider" in tree, "底部几何缺 14dp+分隔线（手机尾部）")
        assertTrue("TABLETSHOT_EXPAND_TREE" in chatSrc, "树板出图钩子没了（tree 展开态截不了）")
        // 7) 纯函数行为门：relTime 分档与手机逐字一致；项目目录名清洗同 LibraryFsTools 口径
        val now = 1_800_000_000_000L
        assertEquals("刚刚", app.ui.treeRelTime(now - 30_000, now))
        assertEquals("5 分钟前", app.ui.treeRelTime(now - 5 * 60_000, now))
        assertEquals("3 小时前", app.ui.treeRelTime(now - 3 * 3_600_000, now))
        assertEquals("昨天", app.ui.treeRelTime(now - 30 * 3_600_000, now))
        val old = app.ui.treeRelTime(now - 5 * 86_400_000, now)
        assertTrue(Regex("""\d+/\d+""").matches(old), "超过 48h 必须 M/d 格式：$old")
        assertEquals("_global", app.ui.projectDirName(""))
        assertEquals("_global", app.ui.projectDirName("全局"))
        assertEquals("a_b", app.ui.projectDirName("a/b"))
        assertEquals("x_y", app.ui.projectDirName("x..y"))
        val dir = java.nio.file.Files.createTempDirectory("projcount").toFile()
        val lib = java.io.File(dir, "library/微积分").apply { mkdirs() }
        java.io.File(lib, "a.md").writeText("x", Charsets.UTF_8)
        java.io.File(lib, "sub").mkdirs()
        assertEquals(1, app.ui.projectFileCount(dir, "微积分"), "项目文件数=library/<项目>/ 顶层文件数")
        assertEquals(0, app.ui.projectFileCount(dir, "不存在"))
        dir.deleteRecursively()
    }

    @Test
    fun `ledger delete and setProject persist (batch 13)`() {
        val dir = java.nio.file.Files.createTempDirectory("chat-ledger-del").toFile()
        val l = ChatSessionsLedger(dir)
        val a = l.create("甲", "p1")
        val b = l.create("乙")
        l.setProject(b, "p2")
        assertEquals("p2", ChatSessionsLedger(dir).list().first { it.id == b }.project, "改挂项目必须落盘")
        l.setProject(b, "")
        assertEquals("", ChatSessionsLedger(dir).list().first { it.id == b }.project, "空串 = 摘掉 project 键")
        l.delete(a)
        val left = ChatSessionsLedger(dir).list()
        assertEquals(listOf(b), left.map { it.id }, "delete 必须整条移除")
        dir.deleteRecursively()
    }

    @Test
    fun `project detail reachable from tree and honest about data (batch 11)`() {
        // 手机 WorkbenchDrawer 项目 ⋮ 菜单有「项目详情」；桌面此前点项目只展开/收起，无详情页。
        assertTrue("onProjectDetail" in chatSrc, "树板缺项目详情回调（手机 ⋮ 菜单同位）")
        assertTrue("\"项目详情\"" in chatSrc, "项目行缺「项目详情」菜单项")
        assertTrue("ProjectDetailPane(" in chatSrc, "右板没接项目详情分支")
        assertTrue("projectDetailId" in chatSrc, "缺项目详情状态")
        // 数据诚实性：桌面只有 chat_sessions 挂 project，notes/memories 无字段——
        // 详情页只许画「对话」节，画笔记/记忆节就是假话（假旋钮纪律）
        val detail = java.nio.file.Files.readString(
            java.nio.file.Path.of("src/main/kotlin/app/ui/info/ProjectDetailPane.kt"),
        )
        assertTrue("mine.size" in detail, "详情页必须显示对话计数（副行统计）")
        // 数据诚实性：桌面只有 chat_sessions 挂 project，notes/memories 无字段——
        // 详情页不许去读这两个集合（读了也按项目过滤不了，画出来就是假话）。
        // 钉「数据读取面」而不是中文词：注释里写「不画笔记节」也会被朴素包含命中。
        assertTrue("live(\"notes\")" !in detail && "live(\"memories\")" !in detail,
            "详情页不许读 notes/memories——这两集合无 projectId，按项目过滤不了")
        assertTrue("onOpenSession" in detail, "详情页会话行必须能点开对话")
    }

    @Test
    fun `context rounds panel mirrors phone editor honest subset (batch 21 top6)`() {
        // Top6：手机 ContextEditorScreen 的桌面诚实子集——按轮分组+token+连续选区+复制；
        // 压缩/恢复依赖 CompactMarker 表（桌面无），工作流依赖会话绑定字段（桌面无）→ 不摆假控件。
        val src = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/kotlin/app/ui/ChatPane.kt"))
        assertTrue("onContextRounds = ::openContextRounds" in src, "会话菜单缺上下文轮览入口")
        assertTrue("\"上下文轮览\"" in src && "\"注入项开关\"" in src,
            "原「上下文面板」拆成两真项：轮览(新)+注入项开关(原AlertDialog不删)")
        assertTrue("ContextRoundsPane(" in src, "ChatPane 未渲染轮览面板")
        val panel = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/kotlin/app/ui/ContextRoundsPane.kt"))
        assertTrue("ContextRounds.group(" in panel && "toggleSelection(" in panel, "轮览缺分轮/连续选区")
        assertTrue("systemClipboard" in panel, "选中轮必须能复制（真能力）")
        // 只查 UI 文案字面量，不查 KDoc（注释里解释「为何不摆」会出现这些词）
        for (fake in listOf("Text(\"压缩", "Text(\"恢复", "Text(\"工作流", "Text(\"思考")) {
            assertTrue(fake !in panel, "桌面无对应数据链，「$fake」UI 不许摆（假旋钮纪律）")
        }
        assertTrue("CompactMarker" !in panel.replace(Regex("/[*].*?[*]/", RegexOption.DOT_MATCHES_ALL), ""), "不许引用桌面无的 CompactMarker 集合")
    }
}
