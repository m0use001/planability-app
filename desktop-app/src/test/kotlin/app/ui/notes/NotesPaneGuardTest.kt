package app.ui.notes

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * P1 门：笔记页三级钻入的结构守卫（源码断言；每条都做过植入故障验证——
 * 把 panes 顺序换错 / 把后退清空选中后对应断言 FAIL）。
 */
class NotesPaneGuardTest {

    private val src: String by lazy {
        java.nio.file.Files.readString(
            java.nio.file.Path.of("src/main/kotlin/app/ui/notes/NotesPane.kt")
        )
    }

    @Test
    fun `panes are recent grid list editor in deck order`() {
        // 2026-12-19 phone-c 修正：手机平板形态的 panes 是 **[最近笔记, 网格, 列表, 编辑器]**、
        // 起始 level=1（网格主框 + 最近笔记副框）。原来只有三块且从 0 起 → 副框整块空着，
        // 违反「未选中时右板不许空」。DeckStrip 几何语义依赖这个顺序。
        // 2026-12-20 第十七批：pane 0 换成 showSearch 切换（搜索板/最近笔记二选一），
        // 顺序断言改为「搜索切换块 → 网格 → 列表 → 编辑器」。
        val recent = src.indexOf("NoteSearchBoard(")
        val grid = src.indexOf("NotebookGridBoard(")
        val list = src.indexOf("NoteListBoard(\n")
        val editor = src.indexOf("NoteEditorBoard(\n")
        assertTrue(recent in 0 until grid, "pane 0 必须是搜索/最近笔记切换块")
        assertTrue(grid in 0 until list && list < editor, "panes 顺序必须是 最近笔记→网格→列表→编辑器")
        // 第七批起初值带出图钩子（TABLETSHOT_OPEN_NOTE=1 直开编辑器）；第九批补 BOOK 钩子——正常态仍须从 1 起
        assertTrue("mutableIntStateOf(if (shotOpenNote) 3 else if (shotOpenBook) 2 else 1)" in src, "起始 level=1（网格在主框）")
    }

    @Test
    fun `selection survives level going back`() {
        // 不蒸发约定：返回路径（level = 0/1、level--、onBack 行）上不得清空选中。
        // 例外：**销毁路径**（onDeleted = …）不是返回——笔记本被删掉后选中态本来就该清，
        // 留着指向已删记录的 id 才是 bug。逐行启发式按参数名显式豁免，别悄悄放宽。
        for (l in src.lines()) {
            val s = l.replace(" ", "").lowercase()
            val isDestroy = "ondeleted" in s
            val isBackContext = !isDestroy &&
                ("level=0" in s || "level=1" in s || "level--" in s || "onback" in s)
            if (isBackContext) {
                assertTrue(
                    "selectedbookid=\"\"" !in s && "selectednoteid=\"\"" !in s && "selectedbookid=0l" !in s && "selectednoteid=0l" !in s,
                    "返回路径不得清空选中（滑出不蒸发）：$l"
                )
            }
        }
    }

    @Test
    fun `narrow window falls back to single pane`() {
        assertTrue("canSplit" in src, "窄窗必须按 canSplit() 回退单列")
        assertTrue("when (level)" in src, "窄窗按 level 单列渲染当前板")
    }

    @Test
    fun `editor autosaves with debounce`() {
        assertTrue("delay(800)" in src, "编辑器自动保存必须有 800ms 防抖（对齐手机端防抖语义）")
        assertTrue("store.upsert(\n                \"notes\"" in src || "\"notes\"" in src, "保存走 notes 集合")
        // 第七批翻正：标题不是独立编辑字段——保存时由正文首行派生（手机 saveDraft 同口径）
        assertTrue("NoteText.firstLineTitle(editMd.text)" in src, "保存必须首行派生标题（旧独立标题框语义回来了）")
        // 防抖窗口内点返回也要落盘（窄窗返回会撤组合，不 flush 就丢最后 <800ms 草稿）
        assertTrue("onBack = { flushSave(); level = 2 }" in src, "返回路径必须先 flushSave（手机 exitEditor 同语义）")
    }

    @Test
    fun `editor mirrors phone composition (2026-12-20 user screenshot)`() {
        // 用户点名「还没全对齐」的那页：旧桌面编辑器=「编辑」板头 + 两个描边 OutlinedTextField
        // （标题框+正文框）。手机 NoteEditorScreen 真构图：动态标题板头 + 无边框编辑区 +
        // 底部悬浮胶囊岛（撤回/格式▾/预览）+ 速查条。
        assertTrue("focusedBorderColor = Color.Transparent" in src && "unfocusedContainerColor = Color.Transparent" in src,
            "编辑区必须无边框（手机四色透明 + primary 光标）")
        assertTrue("visualTransformation = markerTransform" in src && "MarkdownMarkerTransform" in src,
            "编辑区必须给 Markdown 标记弱化着色（手机 v54.2 只着色不改字）")
        assertTrue("placeholder = { Text(\"# 标题\\n\\n正文支持 Markdown" in src,
            "编辑区占位符必须与手机同源（描边「正文（Markdown）」框是旧构图）")
        assertTrue("title = editorTitle" in src, "板头标题必须随正文首行动态取（手机 v56.2 同口径）")
        assertTrue("""title = "编辑"""" !in src, "静态「编辑」板头回来了")
        assertTrue("""placeholder = { Text("标题") }""" !in src, "独立描边标题框回来了（手机没有标题字段）")
        // 悬浮胶囊岛：撤回 / 格式▾（含大纲）/ 预览切换；岛高实测给正文底部留空档
        assertTrue("onGloballyPositioned { islandH" in src, "胶囊岛必须实测高度给正文留空档（手机 2026-11-05 实锤）")
        assertTrue("Icons.AutoMirrored.Rounded.Undo, \"撤回\"" in src, "岛缺撤回键")
        assertTrue("\"📑 大纲 · 自动书签\" to { showOutline = true }" in src, "格式菜单缺大纲项")
        assertTrue("Icons.Rounded.Visibility" in src, "岛缺预览切换键")
        assertTrue("MarkdownHintBar" in src, "缺手机同构的常驻 Markdown 速查条")
        // 撤回栈语义（手机 2026-11-04）：600ms 合步 + 200 步上限
        assertTrue("now - lastEditAt > 600" in src && "if (undoStack.size > 200) undoStack.removeAt(0)" in src,
            "撤回栈必须 600ms 合步且 200 步封顶")
        // 预览正文收 840dp（手机 adaptiveColumn 同规格；宽屏铁律 widthIn 在 fillMaxWidth 前）
        assertTrue("widthIn(max = 840.dp).fillMaxWidth()" in src, "预览列必须 840dp 收宽且限宽在铺宽之前")
        // 假旋钮纪律：桌面无麦克风 → 手机岛上的语音键不许摆
        assertTrue("Icons.Rounded.Mic" !in src, "桌面没有录音链路，语音键不许摆（假旋钮纪律）")
        // 列表行预览/字数与手机同口径（用户截图页实拍：原始 # 标记漏到脸上）
        assertTrue("NoteText.flatten(" in src, "笔记列表行预览必须 flatten 洗白（手机 NotePreview 同口径）")
        assertTrue("NoteText.wordCount(body)" in src, "字数胶囊必须走 wordCount（CJK 一字一词）")
        // 手机虚拟屏 2026-12-20 实拍：笔记本内列表是**卡片**（双缩略叠卡 + 两行预览 + 完整日期），不是细行
        assertTrue("NoteThumbStack(book, modifier" in src, "笔记列表必须是手机 v69e 卡片版式（右上角叠放缩略双卡）")
        assertTrue("ThumbTextLines(" in src, "缩略主卡必须画内容预览（标题条+正文行）")
        assertTrue("yyyy/M/d HH:mm" in src, "卡片日期必须手机同格式「yyyy/M/d HH:mm 更新」")
        assertTrue("Icons.Rounded.PushPin" in src, "置顶标记必须手机同款 📌（旧版误用星形）")
        // 网格板：筛选胶囊在板内左上（手机 2026-11-22 定案），不在板头 actions；
        // 第十七批板头加了搜索钮（见 global search board wired with dual mode）
        assertTrue("AppFilterChip(" in src && "FILTER_LABELS.getValue(filter)" in src && "\"状态\"" in src,
            "内容筛选胶囊必须在板内左上且摘要用「状态」避免与标签下拉「全部 ▾」重复")
        // FAB 圆形化（手机 MediumFab=CircleShape，桌面旧版是圆角方块+primary 实色）
        assertTrue("MediumFab(" in src, "新建笔记本必须 MediumFab 圆形（手机同材质）")
        assertTrue("FloatingActionButton(" !in src, "旧圆角方块 FAB 回来了")
    }

    @Test
    fun `notebook management editor mirrors phone NotebookDialog (batch 9)`() {
        // 用户点名「还遗留一堆细分页面没同步」——手机 NotebookDialog asScreen 形态：
        // 封面预览 + 选择封面 → 分隔 → 名称 + 封面细节 → 分隔 → 删除（二次确认）
        assertTrue("private fun NotebookEditorBoard(" in src, "缺笔记本管理编辑器（手机 NotebookDialog 同构）")
        assertTrue("private fun CoverPickerDialog(" in src, "缺封面样式选择器（手机 showPicker AlertDialog 同构）")
        assertTrue("NotebookCover(" in src && "选择封面" in src, "编辑器缺封面预览与选择入口")
        assertTrue("label = { Text(\"名称\") }" in src, "缺名称输入框")
        assertTrue("删除笔记本" in src && "删除笔记本？" in src, "缺删除入口与二次确认（手机 v19.15 同文案）")
        assertTrue("softDelete(\"notebooks\"" in src, "删除必须走软删（回收站可恢复）")
        // 保存必须保留未编辑字段（原记录复制再覆盖，不能重建丢字段）
        assertTrue("JSONObject(book.toString())" in src, "保存必须复制原记录再覆盖（丢字段=真机 bug）")
        // 入口：列表板头铅笔（手机长按卡片，桌面无长按 → 头部铅笔同位）
        assertTrue("Icon(Icons.Rounded.Edit, \"编辑笔记本\")" in src, "缺编辑笔记本入口（列表板头铅笔）")
        // 确定/取消在**底栏**（手机 asScreen bottomBar 同位）——计划/待办编辑器才是把保存移进标题栏，
        // 两套口径别照抄；曾做错成板头「保存」被出图对账抓到
        assertTrue("Text(\"确定\")" in src && "Text(\"取消\")" in src, "笔记本编辑必须底栏 取消/确定（手机 asScreen 同位）")
        assertTrue("\"管理笔记本\"," in src, "缺管理笔记本标题")
        // 选择器：选中态 2dp primary 描边 + 配色序号保留
        assertTrue("CoverPalettes.clampPalette" in src && "encodeCoverStyle" in src, "选择器缺配色保留语义")
        // 挂账控件不摆（桌面无 Graph.settings / LabelStore 链）
        for (fake in listOf("LabelEditorRow(", "customCovers(", "CoerceIconPicker(")) {
            assertTrue(fake !in src, "桌面无数据链的「$fake」不许摆（假旋钮纪律）")
        }
    }

    @Test
    fun `notebook grid card text clears rounded clip (batch 15)`() {
        // 用户截图：卡名与「N 篇 · 日期」贴卡片左缘，被 Column 的 16dp 圆角 clip 削掉首字。
        // 手机同款结构一直带 start=4（另有 bottom=2 让末行离开圆角弧线区）
        assertTrue("modifier = Modifier.padding(start = 4.dp)," in src, "笔记本卡名缺 start=4 内缩（贴边会被圆角削字）")
        assertTrue("modifier = Modifier.padding(top = 1.dp, start = 4.dp, bottom = 2.dp)," in src,
            "「N 篇 · 日期」副行缺 start=4/bottom=2（末行在圆角弧线区被裁）")
    }

    @Test
    fun `global search board wired with dual mode (batch 17)`() {
        // 2026-12-20 第十七批：手机 GlobalNoteSearchScreen（v54 全库搜索 + v56 搜/问双模式）
        // 桌面直译——网格板头搜索钮 → NoteSearchBoard；宽屏占 pane 0 位、窄窗 level 4 推入。
        // 旧守卫「板头只剩标题」已随真入口落地撤销（不再挂「不摆假入口」账）。
        assertTrue(
            "BoardHeader(\n                title = \"笔记\",\n                actions = {" in src,
            "网格板头缺搜索钮（手机 v54 同款入口）",
        )
        assertTrue("Icon(Icons.Rounded.Search, \"搜索全部笔记\")" in src, "搜索钮缺图标/语义描述")
        assertTrue("onSearch = { showSearch = true }" in src, "搜索钮未接 showSearch")
        // 双模式 chips（搜笔记 / 问笔记，AppFilterChip 统一口径）在 NoteSearchBoard.kt
        val board = java.nio.file.Files.readString(
            java.nio.file.Path.of("src/main/kotlin/app/ui/notes/NoteSearchBoard.kt")
        )
        assertTrue("label = \"搜笔记\"" in board && "label = \"问笔记\"" in board, "NoteSearchBoard 缺双模式 chips")
        assertTrue("NoteSearchCore.inDomain(" in board && "NoteSearchCore.isNoise(" in board,
            "问模式缺覆盖度判定/噪声判定（手机 KbAsk 同口径）")
        assertTrue("RagFuse.fuseVector(" in board, "问模式缺语义路融合（模型没下载=纯词面）")
        assertTrue("覆盖度偏低" in board && "笔记里没有查到相关内容" in board && "笔记里有相关记录" in board,
            "问模式缺三态判定横幅（手机 VerdictBanner 同文案）")
        // 语义路注入与诚实降级
        assertTrue("semantic = wiring.semanticKb" in java.nio.file.Files.readString(
            java.nio.file.Path.of("src/main/kotlin/app/Main.kt")
        ), "Main.kt 未把 wiring.semanticKb 注入 NotesPane")
        assertTrue("semantic: io.github.m0use001.planability.desktop.core.rag.SemanticKb?" in src,
            "NotesPane 缺 semantic 参数")
        // 宽屏 pane 0 切换 + 窄窗 level 4
        assertTrue("if (showSearch) {\n                            NoteSearchBoard(" in src,
            "宽屏 pane 0 缺搜索板切换")
        assertTrue("4 -> NoteSearchBoard(" in src, "窄窗缺 level 4 搜索推入页")
        // 命中点开 = 关搜索进编辑器（手机 onOpenNote 同语义）
        assertTrue("showSearch = false; selectedNoteId = id; level = 3" in src,
            "搜索命中点开必须关搜索并进编辑器（手机同语义）")
        // 返回路径不得清空选中（不蒸发约定沿用）——搜索返回只清 showSearch
        assertTrue("onBack = { showSearch = false }" in src, "搜索板返回未接")
    }

    @Test
    fun `notebook grid label filter wired (batch 20 top5)`() {
        // Top5：笔记本标签筛选——手机 NotesGridBoard 用单下拉胶囊（当前标签即摘要），
        // 桌面此前挂「无 LabelStore」账；现在三处集合 labels 现算，新增 SelectDropdownChip。
        assertTrue("DesktopLabelStore.names(store)" in src, "全局标签未从三处集合现算")
        assertTrue("var labelFilter by remember { mutableStateOf<String?>(null) }" in src, "网格板缺标签筛选状态")
        assertTrue("app.ui.common.SelectDropdownChip(" in src, "标签筛选未用手机同款下拉胶囊")
        assertTrue("summary = labelFilter ?: \"全部\"" in src, "下拉胶囊摘要应为当前标签")
        assertTrue("listOf(\"全部\") + globalLabels" in src, "标签选项应为 全部 + 全局标签")
        assertTrue("该标签下还没有笔记本" in src, "标签空态文案缺（手机同款）")
        // 假旋钮纪律：无数据时下拉只「全部」；标签必须来自真实 labels 字段，不许写死预置词
        val store = java.nio.file.Files.readString(
            java.nio.file.Path.of("src/main/kotlin/app/ui/common/DesktopLabelStore.kt")
        )
        assertTrue("store.live(\"notebooks\")" in store && "store.live(\"todos\")" in store && "store.live(\"schedules\")" in store,
            "标签必须三处真实集合聚合")
        assertTrue("LABEL_PRESETS" !in store, "不许把预置词塞进全局标签（手机 v19.50 修过顶端写死标签）")
    }
}
