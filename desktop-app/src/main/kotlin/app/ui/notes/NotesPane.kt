package app.ui.notes

import app.ui.common.motionEnter

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ui.common.AppFilterChip
import app.ui.common.BoardDeck
import app.ui.common.BoardHeader
import app.ui.common.BoardLayout
import app.ui.common.BoardRowDivider
import app.ui.common.MediumFab
import app.ui.common.Motion
import app.ui.common.editorContentEnter
import app.ui.common.wobbleOn
import app.ui.common.BoardSectionTitle
import app.ui.common.PaneEmptyBlock
import app.ui.common.boardFrameViewport
import app.ui.common.canSplit
import app.ui.common.pressScale
import app.ui.common.subPageTransitionSpec
import app.ui.common.winSizeOf
import io.github.m0use001.planability.desktop.core.store.JsonStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 笔记页：**四级纸条钻入**（手机端 NotesScreen v77 直译，P1；12-19 phone-c 补右板）。
 *
 * panes = **[最近笔记, 笔记本网格, 笔记列表, 编辑器]**，起始 level=1（手机同序同起点）：
 *  · level 1：网格主框 + **最近笔记副框**（此前桌面 panes 少一块「最近笔记」，
 *    起始 level=0 → 副框整块空着，违反「未选中时右板不许空」）；
 *  · level 2：笔记列表主框（选中笔记本）+ 网格副框；
 *  · level 3：编辑器主框 + 列表副框。
 *
 * **不蒸发约定**：`selectedBookId/selectedNoteId` 只在**前进**时覆盖、后退不清空——
 * 板常驻组合（DeckStrip 全部 measure），数据留在状态里，滑出去的板还长着最后一次内容。
 *
 * **窄窗回退**：`canSplit()==false` 时单列只显示当前层级的板（板材质与宽屏同源）。
 *
 * 数据层：JsonStore 直读 Electron 库的 notebooks/notes 集合。
 * **字段修正（12-19）**：笔记正文在 Electron 库里是 `body`（notes.json 实测），
 * 桌面此前读写 `content` → 打开已有笔记显示空、保存写出一份平行字段。
 * 现在统一写 `body`，读时 `body` 优先、`content` 兜底（兼容此前误写的记录）。
 *
 * **编辑器翻正（12-20 第七批）**：旧桌面编辑器=「编辑」板头+两个描边框（用户截图点名）。
 * 手机 NoteEditorScreen 真构图：板头标题随正文首行动态取、无边框编辑区（标记弱化着色）、
 * 底部悬浮胶囊岛（撤回/格式▾/预览）+ 速查条。标题不再是独立字段——保存时首行派生
 * （手机 saveDraft 同口径）。
 */
@Composable
fun NotesPane(
    store: JsonStore,
    modifier: Modifier = Modifier,
    /** 问笔记语义路（第十七批；null = 未接，纯词面并如实标注）。 */
    semantic: io.github.m0use001.planability.desktop.core.rag.SemanticKb? = null,
) {
    val scope = rememberCoroutineScope()

    var books by remember { mutableStateOf(listOf<JSONObject>()) }
    var notes by remember { mutableStateOf(listOf<JSONObject>()) }
    // 全局标签清单（Top5）：三处集合 labels 现算，随 store 变更刷新（手机 rememberGlobalLabels 同语义）
    var globalLabels by remember { mutableStateOf(listOf<String>()) }

    LaunchedEffect(Unit) {
        fun reload() {
            books = store.live("notebooks")
            notes = store.live("notes").filter { !it.optBoolean("trashed") }
            globalLabels = app.ui.common.DesktopLabelStore.names(store)
        }
        reload()
        store.observe.collect { reload() }
    }

    // 出图钩子 TABLETSHOT_OPEN_NOTE=1：初态直接打开第一条笔记进编辑器。
    // 无头 ImageComposeScene 的 AnimatedContent 弹簧时钟不推进 → 导航式钩子无效，
    // 必须**初值式**（与 ChatPane 对话态钩子同根因，2026-12-20 实测）。
    val shotOpenNote = System.getenv("TABLETSHOT_OPEN_NOTE") == "1"
    // 出图钩子 TABLETSHOT_OPEN_BOOK=1：初态直开第一本笔记本的管理编辑器（第九批）。
    val shotOpenBook = System.getenv("TABLETSHOT_OPEN_BOOK") == "1"
    // 出图钩子 TABLETSHOT_OPEN_SEARCH=1：初态直开全库搜索板（第十七批）。
    val shotOpenSearch = System.getenv("TABLETSHOT_OPEN_SEARCH") == "1"
    // 全库搜索+问笔记（第十七批，手机 GlobalNoteSearchScreen 双模式直译）：
    // 钻入层级占用 level 2 之前的独立瓦片？——手机是全屏覆盖层，桌面等效 = BoardDeck
    // 最浅瓦片位置切到搜索板（返回键/返回钮回网格），列表/编辑器层级顺延不动。
    var showSearch by remember { mutableStateOf(shotOpenSearch) }
    var level by remember { mutableIntStateOf(if (shotOpenNote) 3 else if (shotOpenBook) 2 else 1) }
    var selectedBookId by remember { mutableStateOf("") }
    // 笔记本管理编辑（手机 NotesScreen.NotebookDialog asScreen 形态，第九批）：
    // 非空 = pane 2 正在编辑该笔记本（改名/封面/删除），返回清空。
    var editingBookId by remember {
        mutableStateOf(
            if (shotOpenBook) runCatching {
                store.live("notebooks").firstOrNull()?.optString("id") ?: ""
            }.getOrDefault("") else ""
        )
    }
    var selectedNoteId by remember {
        mutableStateOf(
            if (shotOpenNote) runCatching {
                // 取最近更新的一篇（「最近」语义；出图要看的是有内容的真笔记）
                store.live("notes").filter { !it.optBoolean("trashed") }
                    .maxByOrNull { it.optLong("updatedAt") }?.optString("id") ?: ""
            }.getOrDefault("") else ""
        )
    }

    // 笔记列表板显示哪个笔记本：选中的优先，否则最后浏览过的（不蒸发），再否则「最近笔记」
    var lastBookId by remember { mutableStateOf("") }
    LaunchedEffect(selectedBookId) { if (selectedBookId != "") lastBookId = selectedBookId }

    val shownBookId = selectedBookId.takeIf { it != "" } ?: lastBookId
    val notesOfShownBook: List<JSONObject> = run {
        val ofBook = if (shownBookId != "") notes.filter { it.optString("notebookId") == shownBookId } else emptyList()
        if (ofBook.isNotEmpty()) ofBook.sortedWith(
            compareByDescending<JSONObject> { it.optBoolean("pinned") }
                .thenByDescending { it.optLong("updatedAt") }
        )
        else notes.sortedByDescending { it.optLong("updatedAt") } // 「最近笔记」语义
    }

    // ---- 编辑器编辑态（进 level 3 时装载；防抖 800ms 自动保存）----
    // 手机同构（第七批翻正）：编辑器**没有独立标题框**——标题 = 正文首行派生
    // （手机 saveDraft 同口径 title = firstLineTitle(content)）；编辑态只持一个 TextFieldValue。
    var editMd by remember { mutableStateOf(TextFieldValue("")) }
    var loadedBody by remember { mutableStateOf("") }
    var loadedNoteId by remember { mutableStateOf("") }
    LaunchedEffect(selectedNoteId, notes.size) {
        // 只在「本篇还没装载过」时装载：打字中的保存会触发 notes 变化，
        // 那时再重载会把在制草稿用库里的旧值盖掉（手机编辑器每 noteId 只装载一次）。
        if (loadedNoteId != selectedNoteId) {
            val n = notes.firstOrNull { it.optString("id") == selectedNoteId }
            if (n != null) {
                val body = n.optString("body").ifEmpty { n.optString("content") }
                editMd = TextFieldValue(body)
                loadedBody = body
                loadedNoteId = selectedNoteId
            }
        }
    }

    /** 立即落盘（防抖窗口内点返回也要保住草稿——手机 exitEditor 同语义）。 */
    fun flushSave() {
        val id = selectedNoteId
        if (id != "" && id == loadedNoteId && editMd.text != loadedBody) {
            val n = notes.firstOrNull { it.optString("id") == id } ?: return
            // 复制原记录再覆盖两个字段：id/notebookId 保持原 JSON 类型（数字 id 与 e_xxx 字符串
            // 混存于同一库，重建 JSONObject 逐字段 put 会把数字漂成字符串）
            val rec = JSONObject(n.toString())
            rec.put("title", NoteText.firstLineTitle(editMd.text))
            rec.put("body", editMd.text)
            loadedBody = editMd.text
            store.upsert("notes", rec)
        }
    }
    LaunchedEffect(editMd.text) {
        if (selectedNoteId != "" && selectedNoteId == loadedNoteId && editMd.text != loadedBody) {
            delay(800)
            flushSave()
        }
    }

    fun newBook() {
        scope.launch {
            store.upsert("notebooks", JSONObject().put("name", "新笔记本").put("coverStyle", COVER_SOLID))
        }
    }
    fun newNote() {
        val bid = shownBookId.takeIf { it.isNotBlank() }
            ?: books.firstOrNull()?.optString("id")?.takeIf { it.isNotBlank() }
            ?: return
        scope.launch {
            store.upsert(
                "notes",
                JSONObject().put("title", "新笔记").put("notebookId", bid).put("kind", "md")
            )
        }
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        // 桌面无 LocalConfiguration，宽窄必须 BoxWithConstraints 实测（宽屏件铁律）
        val canSplit = winSizeOf(maxWidth).canSplit()
        if (canSplit) {
            BoardDeck(
                level = level,
                onBack = { if (showSearch) showSearch = false else if (level > 1) level-- },
                modifier = Modifier.fillMaxSize().boardFrameViewport(),
                panes = listOf(
                    { // pane 0：全库搜索（showSearch）/ 最近笔记——手机 GlobalNoteSearchScreen 是
                        // 整屏覆盖层，桌面等效 = 最浅瓦片位置切换（第十七批）
                        if (showSearch) {
                            NoteSearchBoard(
                                notes = notes, books = books, semantic = semantic,
                                onOpenNote = { id -> showSearch = false; selectedNoteId = id; level = 3 },
                                onBack = { showSearch = false },
                            )
                        } else {
                            RecentNotesPane(
                                notes = notes, books = books,
                                onOpen = { selectedNoteId = it.optString("id"); level = 3 },
                            )
                        }
                    },
                    { // pane 1：笔记本网格
                        NotebookGridBoard(
                            books, notes, globalLabels = globalLabels,
                            onOpen = { selectedBookId = it.optString("id"); level = 2 },
                            onNew = ::newBook,
                            // 手机 v54：板头搜索钮 → 全库搜索板（桌面第十七批补齐真入口）
                            onSearch = { showSearch = true },
                        )
                    },
                    { // pane 2：笔记列表（选中笔记本）／笔记本管理编辑（切换带动画）
                        AnimatedContent(
                            targetState = editingBookId,
                            transitionSpec = { subPageTransitionSpec(targetState != "") },
                            label = "notes-book-edit-push",
                            modifier = Modifier.fillMaxSize(),
                        ) { eid ->
                            if (eid != "") {
                                NotebookEditorBoard(
                                    book = books.firstOrNull { it.optString("id") == eid },
                                    onBack = { editingBookId = "" },
                                    store = store,
                                    onDeleted = { editingBookId = ""; selectedBookId = ""; level = 1 },
                                )
                            } else NoteListBoard(
                                title = bookName(books, shownBookId).ifBlank { "笔记" },
                                notes = notesOfShownBook,
                                book = books.firstOrNull { it.optString("id") == shownBookId },
                                onOpen = { selectedNoteId = it.optString("id"); level = 3 },
                                onBack = { level = 1 },
                                onNew = ::newNote,
                                onEditBook = { editingBookId = shownBookId },
                            )
                        }
                    },
                    { // pane 3：编辑器
                        NoteEditorBoard(
                            hasNote = selectedNoteId != "",
                            md = editMd,
                            onMd = { editMd = it },
                            onBack = { flushSave(); level = 2 },
                        )
                    },
                ),
            )
        } else {
            Surface(
                modifier = Modifier.fillMaxSize().padding(start = 8.dp, end = 8.dp, top = 4.dp),
                shape = RoundedCornerShape(BoardLayout.Shape),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                // 窄窗层级切换走子页推入动画（手机窄屏整屏覆盖层动画的桌面等价，第十四批补齐）
                AnimatedContent(
                    targetState = if (showSearch) 4 else level,
                    transitionSpec = { subPageTransitionSpec(targetState > initialState) },
                    label = "notes-level-push",
                    modifier = Modifier.fillMaxSize(),
                ) { lvl ->
                    when (lvl) {
                        2 -> if (editingBookId != "") {
                            NotebookEditorBoard(
                                book = books.firstOrNull { it.optString("id") == editingBookId },
                                onBack = { editingBookId = "" },
                                store = store,
                                onDeleted = { editingBookId = ""; selectedBookId = ""; level = 1 },
                            )
                        } else NoteListBoard(
                            title = bookName(books, shownBookId).ifBlank { "笔记" },
                            notes = notesOfShownBook,
                            book = books.firstOrNull { it.optString("id") == shownBookId },
                            onOpen = { selectedNoteId = it.optString("id"); level = 3 },
                            onBack = { level = 1 }, onNew = ::newNote,
                            onEditBook = { editingBookId = shownBookId },
                        )
                        3 -> NoteEditorBoard(
                            hasNote = selectedNoteId != "",
                            md = editMd,
                            onMd = { editMd = it },
                            onBack = { flushSave(); level = 2 },
                        )
                        // 窄窗搜索 = level 4 独立推入页（手机整屏覆盖层同语义）
                        4 -> NoteSearchBoard(
                            notes = notes, books = books, semantic = semantic,
                            onOpenNote = { id -> showSearch = false; selectedNoteId = id; level = 3 },
                            onBack = { showSearch = false },
                        )
                        else -> NotebookGridBoard(
                            books, notes, globalLabels = globalLabels,
                            onOpen = { selectedBookId = it.optString("id"); level = 2 },
                            onNew = ::newBook,
                            onSearch = { showSearch = true },
                        )
                    }
                }
            }
        }
    }
}

// ---------- 数据映射 ----------

private fun bookName(books: List<JSONObject>, id: String): String =
    books.firstOrNull { it.optString("id") == id }?.optString("name") ?: ""

// ---------- 三块板 ----------

/**
 * pane 1：笔记本网格（手机 v79 同构）。
 *
 * 板头「笔记」+ 右上「全部 ▾」筛选（真实过滤：全部 / 有内容 / 空笔记本；
 * 板头「笔记」+ 右上**搜索钮**（手机 v54 同款入口 → 全库搜索板，第十七批补齐）+
 * 右上「全部 ▾」筛选（真实过滤：全部 / 有内容 / 空笔记本；
 * 卡下三行 = 名称 /「N 篇 · M月D日」；新建 = **板底居中 FAB**（手机同位，不是板头小钮）。
 */
@Composable
private fun NotebookGridBoard(
    books: List<JSONObject>,
    notes: List<JSONObject>,
    globalLabels: List<String> = emptyList(),
    onOpen: (JSONObject) -> Unit,
    onNew: () -> Unit,
    onSearch: () -> Unit = {},
) {
    var filter by remember { mutableStateOf("all") }
    var menu by remember { mutableStateOf(false) }
    // Top5：标签筛选（手机 NotesGridBoard 同款单下拉胶囊；null=全部）
    var labelFilter by remember { mutableStateOf<String?>(null) }
    val countOf = notes.groupingBy { it.optString("notebookId") }.eachCount()
    val shown = (if (labelFilter == null) books
    else books.filter { app.ui.common.DesktopLabelStore.has(it, labelFilter!!) })
        .let { list ->
            when (filter) {
                "filled" -> list.filter { (countOf[it.optString("id")] ?: 0) > 0 }
                "empty" -> list.filter { (countOf[it.optString("id")] ?: 0) == 0 }
                else -> list
            }
        }
    Box(
        Modifier.fillMaxSize()
            // DeckStrip 的瓦片是**透明**的（手机版框由壳层画）；桌面没有壳层相框宿主，
            // 每块板必须自己画板底 + 圆角，否则内容直接坐在壳底色上（12-19 出图抓到）。
            .clip(RoundedCornerShape(BoardLayout.Shape))
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.fillMaxSize()) {
            // 手机 v79 摆位 + v54 搜索钮（第十七批：搜索板已建，撤「不摆假入口」挂账）：
            // 板头标题 + 右上搜索钮；「全部 ▾」筛选是**板内左上**的下拉胶囊
            // （2026-11-22 用户「可滑动项不要碰到框边缘」定案）
            BoardHeader(
                title = "笔记",
                actions = {
                    IconButton(onClick = onSearch, modifier = Modifier.pressScale()) {
                        Icon(Icons.Rounded.Search, "搜索全部笔记")
                    }
                },
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(start = BoardLayout.Padding, bottom = 4.dp),
            ) {
                // 内容筛选摘要用「状态」而非「全部」——否则与右侧标签下拉的「全部 ▾」并排成
                // 两颗一模一样的胶囊（出图 notes-b20 实锤观感错乱）。选中非 all 才显示当前档。
                AppFilterChip(
                    selected = filter != "all",
                    onClick = { menu = true },
                    label = (if (filter == "all") "状态" else FILTER_LABELS.getValue(filter)) + " ▾",
                )
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    FILTER_LABELS.forEach { (k, label) ->
                        DropdownMenuItem(
                            text = { Text(label) },
                            onClick = { menu = false; filter = k },
                        )
                    }
                }
                // Top5：标签筛选（手机单下拉胶囊；无标签时只「全部」，不摆假候选）
                app.ui.common.SelectDropdownChip(
                    summary = labelFilter ?: "全部",
                    options = listOf("全部") + globalLabels,
                    selectedIndex = if (labelFilter == null) 0 else globalLabels.indexOf(labelFilter) + 1,
                    onSelect = { idx -> labelFilter = if (idx == 0) null else globalLabels[idx - 1] },
                )
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(150.dp),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = BoardLayout.Padding, end = BoardLayout.Padding,
                    top = 4.dp, bottom = 88.dp,
                ),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(shown, key = { it.optString("id") }) { b ->
                    val n = countOf[b.optString("id")] ?: 0
                    val last = notes.filter { it.optString("notebookId") == b.optString("id") }
                        .maxOfOrNull { it.optLong("updatedAt") } ?: b.optLong("updatedAt")
                    Column(
                        Modifier
                            .pressScale()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { onOpen(b) },
                    ) {
                        NotebookCover(
                            style = normalizeCoverStyle(b.optInt("coverStyle", COVER_SOLID)),
                            text = b.optString("coverText"),
                            layout = b.optInt("coverLayout", 0),
                            icon = b.optInt("coverIcon", 0),
                            icons = b.optString("coverIcons"),
                            modifier = Modifier.fillMaxWidth().height(178.dp),
                        )
                        Spacer(Modifier.height(8.dp))
                        // 文字 start=4 且留底 2dp：卡片整体 clip(16dp 圆角) 会削到贴边的首字
                        // （用户截图「3」被圆角切掉半截——手机同款结构一直带 start=4）
                        Text(
                            b.optString("name"),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                        Text(
                            "$n 篇 · " + SimpleDateFormat("M月d日", Locale.CHINA).format(Date(last)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 1.dp, start = 4.dp, bottom = 2.dp),
                        )
                        // 手机 v17 同构：卡下标签胶囊（逗号分隔 labels，最多 3 个；没字段不画不编）
                        val bookLabels = b.optString("labels").split(',').map { it.trim() }.filter { it.isNotBlank() }
                        if (bookLabels.isNotEmpty()) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.padding(top = 4.dp, start = 4.dp, bottom = 2.dp),
                            ) {
                                bookLabels.take(3).forEach { lb -> BookLabelChip(lb) }
                            }
                        }
                    }
                }
                if (shown.isEmpty()) {
                    item {
                        Text(
                            if (books.isEmpty()) "还没有笔记本，点右下角新建"
                            else if (labelFilter != null) "该标签下还没有笔记本"  // 手机同款文案
                            else "这个筛选下没有笔记本",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    }
                }
            }
        }
        // 手机 MediumFab 同构：圆形 + primaryContainer 默认配色，板底居中
        MediumFab(
            onClick = onNew,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 20.dp),
        ) { Icon(Icons.Rounded.Add, "新建笔记本") }
    }
}

private val FILTER_LABELS = mapOf("all" to "全部", "filled" to "有内容", "empty" to "空笔记本")

/**
 * 笔记本标签胶囊（手机 TagChip v54 同材质：低饱和 surfaceContainerHighest 底 +
 * 小色点 + labelSmall；手机逐标签色相表在全局 LabelStore，桌面暂无该集合 →
 * 用中性 primary 点，不编颜色）。
 */
@Composable
private fun BookLabelChip(text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .padding(start = 6.dp, end = 9.dp, top = 3.dp, bottom = 3.dp),
    ) {
        Box(
            Modifier.size(6.dp).clip(RoundedCornerShape(50))
                .background(MaterialTheme.colorScheme.primary),
        )
        Spacer(Modifier.width(5.dp))
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * pane 0：最近笔记（手机 `NotesWidePane.NotesRecentPane` 直译）。
 * 行 = 色调块（clip 14 + surfaceContainer 0.55）：标题（粗）/「本名 · 相对时间」/
 * 底行「日期 更新」+ 字数胶囊 + 右上角迷你封面。
 */
@Composable
private fun RecentNotesPane(
    notes: List<JSONObject>,
    books: List<JSONObject>,
    onOpen: (JSONObject) -> Unit,
) {
    val byId = books.associateBy { it.optString("id") }
    val rows = notes.sortedByDescending { it.optLong("updatedAt") }.take(10)
    Column(
        Modifier.fillMaxSize()
            .clip(RoundedCornerShape(BoardLayout.Shape))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .verticalScroll(rememberScrollState()),
    ) {
        Text(
            "最近笔记",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
        if (rows.isEmpty()) {
            PaneEmptyBlock(
                "还没有笔记\n在左板新建笔记本后写第一条，它会出现在这里",
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            return@Column
        }
        rows.forEach { n ->
            val book = byId[n.optString("notebookId")]
            val body = n.optString("body").ifEmpty { n.optString("content") }
            val updated = n.optLong("updatedAt")
            Row(
                verticalAlignment = Alignment.Top,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 3.dp)
                    // pressScale 在 clip 之前（Motion.kt 摆放铁律）
                    .pressScale()
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.55f))
                    .clickable { onOpen(n) }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        n.optString("title").ifBlank { "无标题" },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        listOfNotNull(
                            book?.optString("name")?.takeIf { it.isNotBlank() },
                            relativeTime(updated),
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        modifier = Modifier.padding(top = 3.dp),
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 10.dp).fillMaxWidth(),
                    ) {
                        Text(
                            SimpleDateFormat("yyyy/M/d HH:mm", Locale.getDefault()).format(Date(updated)) + " 更新",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                            maxLines = 1,
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            // 手机同口径 wordCount：CJK 一字算一字、拉丁按词（body.length 量不出中英混排体感）
                            "${NoteText.wordCount(body)} 字",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.6f))
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
                Spacer(Modifier.width(10.dp))
                NotebookCover(
                    style = normalizeCoverStyle(book?.optInt("coverStyle", COVER_SOLID) ?: COVER_SOLID),
                    text = book?.optString("coverText") ?: "",
                    layout = book?.optInt("coverLayout", 0) ?: 0,
                    icon = book?.optInt("coverIcon", 0) ?: 0,
                    icons = book?.optString("coverIcons") ?: "",
                    modifier = Modifier.size(width = 34.dp, height = 40.dp),
                )
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

/** 相对时间（手机 NotePreview.relativeTime 同口径：今天/昨天/N 天前/日期）。 */
private fun relativeTime(millis: Long): String {
    if (millis <= 0L) return ""
    val d = java.time.LocalDate.ofInstant(java.time.Instant.ofEpochMilli(millis), java.time.ZoneId.systemDefault())
    val today = java.time.LocalDate.now()
    val days = java.time.temporal.ChronoUnit.DAYS.between(d, today)
    return when {
        days == 0L -> "今天"
        days == 1L -> "昨天"
        days in 2..6 -> "$days 天前"
        else -> "${d.monthValue}月${d.dayOfMonth}日"
    }
}

/** pane 1：笔记列表（手机 NoteRowItem v69e 卡片版式：surfaceContainer 16dp 卡 +
 *  右上角叠放缩略双卡 + 两行预览 + 「yyyy/M/d HH:mm 更新」沉底；置顶优先已在调用侧排好）。 */
@Composable
private fun NoteListBoard(
    title: String,
    notes: List<JSONObject>,
    book: JSONObject?,
    onOpen: (JSONObject) -> Unit,
    onBack: () -> Unit,
    onNew: () -> Unit,
    /** 编辑当前笔记本（手机列表板头右上角铅笔同位；手机是长按卡片，桌面无长按 → 头部铅笔）。 */
    onEditBook: () -> Unit = {},
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        shape = RoundedCornerShape(BoardLayout.Shape),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column {
            BoardHeader(
                title = title,
                leading = { IconButton(onClick = onBack, modifier = Modifier.pressScale()) { Icon(Icons.Filled.ArrowBack, "返回笔记本网格") } },
                actions = {
                    IconButton(onClick = onEditBook, modifier = Modifier.pressScale()) { Icon(Icons.Rounded.Edit, "编辑笔记本") }
                    IconButton(onClick = onNew, modifier = Modifier.pressScale()) { Icon(Icons.Rounded.Add, "新建笔记") }
                },
            )
            LazyColumn(Modifier.fillMaxSize()) {
                items(notes, key = { it.optString("id") }) { n ->
                    NoteCard(n, book, onClick = { onOpen(n) })
                }
            }
        }
    }
}

/** 笔记卡（手机 NoteRowItem 同构桌面版；⋮ 长按菜单挂账——桌面没有长按肌肉记忆场景）。 */
@Composable
private fun NoteCard(note: JSONObject, book: JSONObject?, onClick: () -> Unit) {
    val body = note.optString("body").ifEmpty { note.optString("content") }
    Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                // 置顶翻转 = 笔记页语义最强的状态翻转（手机 NotesScreen:2389 wobbleOn 同款）
                // pressScale/wobbleOn 都必须在 clip 之前（摆放铁律，缩得到底块）
                .pressScale()
                .wobbleOn(trigger = note.optBoolean("pinned"), scaleTo = 1.03f)
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .clickable(onClick = onClick)
                .padding(14.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (note.optBoolean("pinned")) {
                        Icon(
                            Icons.Rounded.PushPin, "已置顶",
                            modifier = Modifier.size(13.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(
                        // 手机 v53.8：标题也可能带标记（首行派生），显示前洗一遍
                        NoteText.stripLine(note.optString("title")).ifBlank { "无标题" },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                val preview = NoteText.flatten(body, note.optString("title"))
                if (preview.isNotBlank() && preview != "（还没有正文）") {
                    Text(
                        preview,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                Text(
                    SimpleDateFormat("yyyy/M/d HH:mm", Locale.getDefault()).format(Date(note.optLong("updatedAt"))) + " 更新",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 14.dp),
                )
            }
            NoteThumbStack(book, modifier = Modifier.padding(start = 12.dp, top = 2.dp))
        }
    }
}

/**
 * 右上角叠放缩略双卡（手机 NoteThumbStack v69e 直译，md 版）：
 * 副卡=笔记本封面（左后、-8° 倾斜、surface 描边）当「这本在哪」的身份锚；
 * 主卡=笔记内容缩略（标题条 + 正文行）压右前。
 */
@Composable
private fun NoteThumbStack(book: JSONObject?, modifier: Modifier = Modifier) {
    val subW = 40.dp
    val mainW = 46.dp
    Box(modifier) {
        Box(
            Modifier
                .padding(top = 6.dp)
                .size(width = subW, height = subW / 0.78f)
                .graphicsLayer { rotationZ = -8f }
                .clip(RoundedCornerShape(6.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(1.5.dp),
        ) {
            NotebookCover(
                style = normalizeCoverStyle(book?.optInt("coverStyle", COVER_SOLID) ?: COVER_SOLID),
                text = "", layout = 0, icon = 0, icons = "",
                modifier = Modifier.fillMaxSize(),
            )
        }
        Box(
            Modifier
                .padding(start = subW * 0.42f)
                .size(width = mainW, height = mainW / 0.78f)
                .clip(RoundedCornerShape(7.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(1.5.dp),
        ) {
            ThumbTextLines()
        }
    }
}

/** 缩略页里的「标题条 + 正文行」（手机 ThumbTextLines 非 compact 档直译）。 */
@Composable
private fun ThumbTextLines() {
    val lineColor = MaterialTheme.colorScheme.outlineVariant
    val titleColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)
    Column(
        Modifier.fillMaxSize().padding(horizontal = 7.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Box(Modifier.fillMaxWidth(0.55f).height(3.dp).clip(RoundedCornerShape(2.dp)).background(titleColor))
        Box(Modifier.fillMaxWidth().height(2.dp).clip(RoundedCornerShape(2.dp)).background(lineColor))
        Box(Modifier.fillMaxWidth(0.9f).height(2.dp).clip(RoundedCornerShape(2.dp)).background(lineColor))
        Box(Modifier.fillMaxWidth(0.72f).height(2.dp).clip(RoundedCornerShape(2.dp)).background(lineColor))
        Box(Modifier.fillMaxWidth(0.85f).height(2.dp).clip(RoundedCornerShape(2.dp)).background(lineColor))
    }
}

/**
 * pane 3：编辑器（手机 NoteEditorScreen embedded 形态直译，第七批 2026-12-20 翻正）。
 *
 * 旧桌面版 =「编辑」板头 + 两个描边 OutlinedTextField（标题框+正文框）——用户截图点名
 * 「还没全对齐」。手机真构图三件（NotesScreen 源码对账）：
 *  ① 板头标题**随正文首行动态取**（stripLine 洗白，空显「无标题」），返回键语义=「返回并保存」；
 *  ② 编辑区 = **无边框**通区文字（四色透明 + primary 光标，15sp/24 行高，Markdown 标记
 *     弱化着色——MarkdownMarkerTransform 只着色不改字，光标/选区不受影响）；
 *  ③ 底部悬浮胶囊岛（撤回 / 格式▾ / 预览）+ 可收起的 Markdown 速查条；
 *     岛高实测（onGloballyPositioned）给正文底部留空档，长文最后几行不被岛盖住。
 * **没有独立标题框**：标题不是独立字段，保存时由首行派生（手机 saveDraft 同口径，见 flushSave）。
 * 未搬（挂账）：语音▾（桌面无麦克风）、🏷标签/📤导出菜单项、```chart 图表块、LaTeX 渲染、双链点击跳转。
 */
@Composable
private fun NoteEditorBoard(
    hasNote: Boolean,
    md: TextFieldValue,
    onMd: (TextFieldValue) -> Unit,
    onBack: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        shape = RoundedCornerShape(BoardLayout.Shape),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        if (!hasNote) {
            // 空态占位（入口 UI 无内容退化不消失的铁律）
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                BoardHeader(
                    title = "笔记",
                    leading = { IconButton(onClick = onBack, modifier = Modifier.pressScale()) { Icon(Icons.Filled.ArrowBack, "返回笔记列表") } },
                )
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Text(
                        "从右侧列表选一篇笔记",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            return@Surface
        }
        EditorBody(md = md, onMd = onMd, onBack = onBack)
    }
}

@Composable
private fun EditorBody(
    md: TextFieldValue,
    onMd: (TextFieldValue) -> Unit,
    onBack: () -> Unit,
) {
    var preview by remember { mutableStateOf(false) }
    var hintOpen by remember { mutableStateOf(true) }
    var showFormatMenu by remember { mutableStateOf(false) }
    var showOutline by remember { mutableStateOf(false) }
    var islandH by remember { mutableIntStateOf(0) }
    val focusRequester = remember { FocusRequester() }
    // 撤回栈（手机 2026-11-04 同款）：600ms 内连续输入合并成一步，上限 200 步
    val undoStack = remember { mutableStateListOf<TextFieldValue>() }
    val redoStack = remember { mutableStateListOf<TextFieldValue>() }
    var lastEditAt by remember { mutableLongStateOf(0L) }

    fun editText(nv: TextFieldValue) {
        val now = System.currentTimeMillis()
        if (undoStack.isEmpty() || now - lastEditAt > 600) {
            undoStack.add(md)
            if (undoStack.size > 200) undoStack.removeAt(0)
        }
        lastEditAt = now
        redoStack.clear()
        onMd(nv)
    }
    fun undo() {
        if (undoStack.isEmpty()) return
        redoStack.add(md)
        onMd(undoStack.removeAt(undoStack.lastIndex))
        lastEditAt = 0
    }

    // v56.2 同口径：板头标题 = 正文首个非空行 stripLine 洗白（`# 标题` 也洗掉标记）
    val editorTitle = remember(md.text) {
        NoteText.stripLine(md.text.lineSequence().firstOrNull { it.isNotBlank() } ?: "").ifBlank { "无标题" }
    }
    // 大纲：按 #~#### 行解析（空格可有可无——「#标题」是国人最常写的写法，宁松勿严）
    val headings = remember(md.text) {
        Regex("(?m)^(#{1,4})\\s*(\\S.*)$").findAll(md.text).map { m ->
            Triple(m.range.first, m.groupValues[1].length, m.groupValues[2].trim())
        }.toList()
    }
    // 标记弱化色要先在 composable 上下文取到，再进 remember（不能在里面读主题）
    val markerColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    val markerTransform = remember(markerColor) { MarkdownMarkerTransform(markerColor) }
    val islandDp = with(LocalDensity.current) { islandH.toDp() }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            BoardHeader(
                title = editorTitle,
                leading = {
                    IconButton(onClick = onBack, modifier = Modifier.pressScale()) {
                        Icon(Icons.Filled.ArrowBack, "返回并保存")
                    }
                },
            )
            if (preview) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    Column(
                        // 手机 adaptiveColumn 同规格：预览正文收进 840dp 居中
                        // （widthIn 在 fillMaxWidth 之前——宽屏几何铁律）
                        Modifier.widthIn(max = 840.dp).fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = islandDp + 40.dp),
                    ) {
                        NoteMarkdownPreview(md.text)
                    }
                }
            } else {
                // 无边框编辑区：文字流直达板底，胶囊岛悬浮在文字之上（手机 v54.2 同构）
                OutlinedTextField(
                    value = md,
                    onValueChange = ::editText,
                    modifier = Modifier
                        .fillMaxSize()
                        .focusRequester(focusRequester)
                        // 底部按胶囊实测高度留空档——否则长文最后几行被岛盖住（用户 2026-11-05）
                        .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = islandDp + 16.dp),
                    // v54.2：等宽像代码编辑器；正文用正文字体，15sp/24 行高
                    textStyle = TextStyle(fontFamily = FontFamily.Default, fontSize = 15.sp, lineHeight = 24.sp),
                    // 只给标记弱化着色（#、-、>、**、`、[[ ]），不改字、不动光标
                    visualTransformation = markerTransform,
                    placeholder = { Text("# 标题\n\n正文支持 Markdown：**加粗**、*斜体*、- 列表、> 引用、``` 代码块") },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color.Transparent,
                        unfocusedBorderColor = Color.Transparent,
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        cursorColor = MaterialTheme.colorScheme.primary,
                    ),
                )
            }
        }

        // ---------- 悬浮胶囊岛（手机 v56.2：撤回 / 格式▾ / 预览；语音▾不摆——桌面无麦克风） ----------
        Box(
            contentAlignment = Alignment.BottomCenter,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 12.dp)
                // 量高度给正文底部留空档（见 islandDp）
                .onGloballyPositioned { islandH = it.size.height },
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                AnimatedVisibility(visible = !preview && hintOpen, enter = Motion.expandIn, exit = Motion.collapseOut) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        MarkdownHintBar { hintOpen = false }
                        Spacer(Modifier.height(6.dp))
                    }
                }
                Surface(
                    shape = RoundedCornerShape(percent = 50),
                    shadowElevation = 8.dp,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.96f),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        // 撤回：没得撤时压暗（点了不响应）
                        IslandButton(
                            Icons.AutoMirrored.Rounded.Undo, "撤回",
                            tint = if (undoStack.isEmpty()) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)
                            else MaterialTheme.colorScheme.onSurface,
                        ) { if (undoStack.isNotEmpty()) undo() }
                        // 预览态收起格式键（手机同构：水平收展 + 快淡，胶囊宽度随之流动）
                        AnimatedVisibility(
                            visible = !preview,
                            // 尺寸弹簧用泛型档（expandHorizontally 要 IntSize spec，standard() 是 Float 档）
                            enter = expandHorizontally(Motion.standardSpatial()) + fadeIn(Motion.quick()),
                            exit = shrinkHorizontally(Motion.standardSpatial()) + fadeOut(Motion.quick()),
                        ) {
                            Box {
                                IslandButton(Icons.Rounded.TextFields, "格式菜单") { showFormatMenu = true }
                                DropdownMenu(
                                    expanded = showFormatMenu,
                                    onDismissRequest = { showFormatMenu = false },
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(MaterialTheme.colorScheme.surfaceContainer),
                                ) {
                                    // 格式动作也走 editText：撤回栈要能撤回一次加粗/前缀
                                    (mdActions(md) { editText(it) } +
                                        listOf("📑 大纲 · 自动书签" to { showOutline = true }))
                                        .forEach { (label, action) ->
                                            DropdownMenuItem(
                                                // 点击高亮圆角化（手机 2026-11-15 同口径）
                                                modifier = Modifier.clip(RoundedCornerShape(10.dp)),
                                                text = { Text(label, style = MaterialTheme.typography.bodyMedium) },
                                                onClick = {
                                                    action()
                                                    showFormatMenu = false
                                                },
                                            )
                                        }
                                }
                            }
                        }
                        // R11：浮动岛里的切换按钮与相邻图标同为中性色
                        IslandButton(
                            if (preview) Icons.Rounded.Edit else Icons.Rounded.Visibility,
                            if (preview) "回到编辑" else "预览",
                        ) { preview = !preview }
                    }
                }
            }
        }
    }

    // 大纲 · 自动书签（手机 2026-11-04 建议）：点标题把光标挪到该行，TextField 自己滚过去
    if (showOutline) {
        AlertDialog(modifier = Modifier.motionEnter(),
            onDismissRequest = { showOutline = false },
            title = { Text("大纲 · 自动书签") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(
                        if (headings.isEmpty()) "还没有标题——用 # / ## / ### 开一行就有大纲了"
                        else "点标题跳到那一节（共 ${headings.size} 节）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    headings.forEach { (offset, hLevel, hTitle) ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    onMd(md.copy(selection = TextRange(offset)))
                                    showOutline = false
                                    focusRequester.requestFocus()
                                }
                                .padding(vertical = 10.dp, horizontal = ((hLevel - 1) * 14).dp),
                        ) {
                            Text(
                                hTitle,
                                style = if (hLevel == 1) MaterialTheme.typography.bodyLarge
                                else MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showOutline = false }) { Text("关闭") } },
        )
    }
}

/** 悬浮胶囊岛上的单个按钮（手机 IslandButton 同构；桌面无触感）。 */
@Composable
private fun IslandButton(
    icon: ImageVector,
    desc: String,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit,
) {
    IconButton(onClick = onClick, modifier = Modifier.pressScale()) {
        Icon(icon, contentDescription = desc, tint = tint, modifier = Modifier.size(21.dp))
    }
}

/** 常驻 Markdown 速查条（手机 2026-11-04 用户建议）：placeholder 一打字就没了，常用语法要有个不消失的地方看。 */
@Composable
private fun MarkdownHintBar(onClose: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(percent = 50),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.9f),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 12.dp, end = 2.dp, top = 1.dp, bottom = 1.dp),
        ) {
            Text(
                "# 标题 · **粗** · *斜* · - 列表 · > 引用 · `代码` · \$\$公式\$\$",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            IconButton(onClick = onClose, modifier = Modifier.size(22.dp)) {
                Icon(
                    Icons.Rounded.Close, "收起提示",
                    Modifier.size(13.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Markdown 格式动作集（手机 mdActions 直译减「图表」——桌面无图渲染器，摆上=假旋钮）。
 *  包裹类作用于选区，前缀类作用于行首。 */
private fun mdActions(md: TextFieldValue, onChange: (TextFieldValue) -> Unit): List<Pair<String, () -> Unit>> {
    fun wrap(token: String) {
        val sel = md.selection
        val newText: String
        val newSel: TextRange
        if (!sel.collapsed) {
            val inner = md.text.substring(sel.min, sel.max)
            newText = md.text.substring(0, sel.min) + token + inner + token + md.text.substring(sel.max)
            newSel = TextRange(sel.min + token.length, sel.max + token.length)
        } else {
            newText = md.text.substring(0, sel.min) + token + token + md.text.substring(sel.min)
            newSel = TextRange(sel.min + token.length)
        }
        onChange(TextFieldValue(newText, newSel))
    }
    fun linePrefix(prefix: String) {
        val pos = md.selection.min.coerceIn(0, md.text.length)
        val lineStart = if (pos == 0) 0 else md.text.lastIndexOf('\n', pos - 1) + 1
        val newText = md.text.substring(0, lineStart) + prefix + md.text.substring(lineStart)
        onChange(TextFieldValue(newText, TextRange(pos + prefix.length)))
    }
    fun insert(text: String) {
        val pos = md.selection.min.coerceIn(0, md.text.length)
        val newText = md.text.substring(0, pos) + text + md.text.substring(pos)
        onChange(TextFieldValue(newText, TextRange(pos + text.length)))
    }
    return listOf(
        "一级标题  H1" to { linePrefix("# ") },
        "二级标题  H2" to { linePrefix("## ") },
        "加粗  B" to { wrap("**") },
        "斜体  I" to { wrap("*") },
        "删除线  S" to { wrap("~~") },
        "引用  ❝" to { linePrefix("> ") },
        "行内代码  ‹›" to { wrap("`") },
        "无序列表  •" to { linePrefix("- ") },
        "待办勾选  ☑" to { linePrefix("- [ ] ") },
        "分隔线  —" to { insert("\n---\n") },
    )
}

// ---------- 预览渲染（手机 MarkdownView 桌面简化直译） ----------
// 未搬（挂账）：LaTeX 公式（桌面无 jlatexmath，$…$ 原样）、```chart 图表块、
// 代码语法高亮（手机 CodeHighlight 词法器）、双链点击跳转（[[X]] 渲成《X》主色暂不可点）。

private class FenceSeg(val text: String, val code: Boolean)

/** 按 ``` 围栏切段（手机 splitFenceSegments 同口径桌面简化版）：代码段不再解析，未闭合围栏视作代码到底。 */
private fun splitFenceSegments(md: String): List<FenceSeg> {
    val out = ArrayList<FenceSeg>()
    val buf = StringBuilder()
    var code = false
    md.lines().forEach { line ->
        val t = line.trimStart()
        if (t.startsWith("```")) {
            if (buf.isNotEmpty()) {
                out += FenceSeg(buf.toString().trimEnd('\n'), code)
                buf.clear()
            }
            val head = t.removePrefix("```").trim()
            if (!code) {
                code = true
                // 单行式 ```lang code```（手机真机实测：模型经常把整块写成一行）：代码就在围栏行上
                val rest = head.dropLast(3).trim().substringAfter(' ', "").trim()
                if (head.endsWith("```") && rest.isNotEmpty()) {
                    buf.append(rest).append('\n')
                    code = false
                }
            } else {
                code = false
            }
        } else {
            buf.append(line).append('\n')
        }
    }
    if (buf.isNotEmpty()) out += FenceSeg(buf.toString().trimEnd('\n'), code)
    return out
}

@Composable
private fun NoteMarkdownPreview(md: String) {
    val segs = remember(md) { splitFenceSegments(md) }
    segs.forEach { seg ->
        if (seg.code) {
            // 手机 MdCodeBlock 无工具栏形态：surfaceVariant 10dp 圆角 + 代码文字
            Column(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text(
                    seg.text,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                )
            }
            Spacer(Modifier.height(10.dp))
        } else {
            MdTextLines(seg.text)
        }
    }
}

private val HEADING_ANY = Regex("""^(#{1,6})\s*\S""")
private val ORDERED_LIST_LINE = Regex("""\d+[.)]\s.+""")
private val SEP_CELL = Regex("""^:?-+:?$""")

/** 文本行渲染（手机 MdTextLines 桌面简化直译）：标题/引用/列表（含嵌套缩进）/表格/分隔线/段落。 */
@Composable
private fun MdTextLines(text: String) {
    val lines = text.lines()
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val t = line.trimStart()
        // 嵌套列表缩进（每 2-3 个空格算一级，封顶 120dp）
        val indent = ((line.length - t.length) * 5).coerceAtMost(120)
        val listPad = Modifier.padding(start = indent.dp)
        when {
            t.startsWith("- [ ] ") || t.startsWith("- [x] ") ||
                t.startsWith("* [ ] ") || t.startsWith("* [x] ") -> {
                val done = t.substring(2, 5) == "[x]"
                Row(listPad.padding(vertical = 1.dp)) {
                    Text(if (done) "☑  " else "☐  ", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                    MdInlineText(t.drop(6))
                }
                Spacer(Modifier.height(2.dp))
            }
            HEADING_ANY.containsMatchIn(t) -> {
                // 切分走 NoteText.splitHeading（只吃 `#` 与空白——真机踩过按匹配长度截把首字切掉的 bug）
                val h = NoteText.splitHeading(t)
                if (h != null) MdHeadingPlain(h.first, h.second)
                else {
                    MdInlineText(line, style = MaterialTheme.typography.bodyLarge)
                    Spacer(Modifier.height(6.dp))
                }
            }
            t.startsWith(">") -> {
                // 多行引用合并为一个块；竖线 drawBehind 直接画（手机 v54.1 同款「左竖线+弱化文字」）
                val quoteLines = mutableListOf<String>()
                while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                    quoteLines += lines[i].trimStart().removePrefix(">").removePrefix(" ")
                    i++
                }
                i--
                val quoteBar = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                Row(
                    Modifier.fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .drawBehind {
                            val w = 3.dp.toPx()
                            drawRoundRect(
                                color = quoteBar,
                                size = Size(w, size.height),
                                cornerRadius = CornerRadius(w / 2f, w / 2f),
                            )
                        }
                        .padding(start = 13.dp),   // 3dp 竖线 + 10dp 间距
                ) {
                    Column(Modifier.weight(1f)) {
                        quoteLines.forEach { q ->
                            if (q.isBlank()) Spacer(Modifier.height(4.dp))
                            else MdInlineText(q, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            t.startsWith("- ") || t.startsWith("* ") -> {
                Row(listPad) {
                    Text("•  ", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                    MdInlineText(t.drop(2))
                }
                Spacer(Modifier.height(2.dp))
            }
            t.matches(ORDERED_LIST_LINE) -> {
                val numEnd = t.indexOfFirst { it == '.' || it == ')' }
                Row(listPad) {
                    Text(
                        t.take(numEnd + 1) + "  ",
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold,
                    )
                    MdInlineText(t.drop(numEnd + 1).trimStart())
                }
                Spacer(Modifier.height(2.dp))
            }
            t.startsWith("|") -> {
                val tbl = mutableListOf<String>()
                while (i < lines.size && lines[i].trimStart().startsWith("|")) {
                    tbl += lines[i].trim(); i++
                }
                i--
                MdTablePlain(tbl)
                Spacer(Modifier.height(10.dp))
            }
            line.trim() == "---" || line.trim() == "***" || line.trim() == "___" -> {
                Spacer(Modifier.height(6.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
                Spacer(Modifier.height(6.dp))
            }
            line.isNotBlank() -> {
                // 手机 v54.1：正文行高 23sp——默认行距在中文长段落里挤
                MdInlineText(line, style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 23.sp))
                Spacer(Modifier.height(6.dp))
            }
        }
        i++
    }
}

/**
 * 预览态标题（手机 MdHeading v54.1 直译）：H1=文档标题（底部细分隔线收口）、
 * H2=小节（左侧主色竖条锚点感）、H3 起只靠字号字重；留白「标题前 > 标题后」。
 */
@Composable
private fun MdHeadingPlain(level: Int, text: String) {
    val style = when (level) {
        1 -> MaterialTheme.typography.headlineSmall
        2 -> MaterialTheme.typography.titleLarge
        3 -> MaterialTheme.typography.titleMedium
        else -> MaterialTheme.typography.titleSmall
    }
    Spacer(Modifier.height(when (level) { 1 -> 20; 2 -> 18; 3 -> 14; else -> 10 }.dp))
    if (level == 2) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.width(3.dp).height(18.dp).clip(RoundedCornerShape(2.dp))
                    .background(MaterialTheme.colorScheme.primary),
            )
            Spacer(Modifier.width(8.dp))
            MdInlineText(text, style = style, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        }
    } else {
        MdInlineText(text, style = style, fontWeight = FontWeight.Bold)
    }
    if (level == 1) {
        Spacer(Modifier.height(8.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)))
    }
    Spacer(Modifier.height(6.dp))
}

/** 轻量表格（手机 MdTable 桌面简化版：等宽列，自适应列宽/横滑挂账）。 */
@Composable
private fun MdTablePlain(rawRows: List<String>) {
    val grid = rawRows
        .map { it.trim().removePrefix("|").removeSuffix("|") }
        .map { splitTableRowCells(it) }
        .filter { row -> row.isNotEmpty() && row.none { c -> c.matches(SEP_CELL) } }
    if (grid.isEmpty()) return
    val width = grid.maxOf { it.size }.coerceAtMost(6)
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.5f)),
    ) {
        grid.forEachIndexed { ri, row ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.Top,
            ) {
                repeat(width) { c ->
                    MdInlineText(
                        row.getOrElse(c) { "" },
                        style = if (ri == 0) MaterialTheme.typography.labelLarge else MaterialTheme.typography.bodySmall,
                        fontWeight = if (ri == 0) FontWeight.SemiBold else null,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            if (ri == 0) {
                Box(
                    Modifier.fillMaxWidth().height(1.dp).padding(horizontal = 8.dp)
                        .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                )
            }
        }
    }
    Spacer(Modifier.height(4.dp))
}

/** 表格行切格：`$…$` 内的竖线不当分隔符（手机 2026-11-12 实锤口径：`|b_n-1|` 曾错列）。 */
private fun splitTableRowCells(row: String): List<String> {
    val cells = ArrayList<String>()
    val buf = StringBuilder()
    var inMath = false
    for (ch in row) {
        when {
            ch == '$' -> { inMath = !inMath; buf.append(ch) }
            ch == '|' && !inMath -> { cells += buf.toString().trim(); buf.clear() }
            else -> buf.append(ch)
        }
    }
    cells += buf.toString().trim()
    return cells
}

private val INLINE_RE = Regex(
    """\*\*(.+?)\*\*|__(.+?)__|~~(.+?)~~|`([^`]+)`|\*(.+?)\*|\[\[([^\[\]|#]+)(?:#[^\[\]|]*)?(?:\|([^\[\]]+))?\]\]|\[([^\]]+)\]\(([^)\s]+)\)""",
)

/**
 * 行内富文本 → AnnotatedString（手机 MdInlineText 桌面简化版）：粗/斜/删/行内码/[[双链]]/链接。
 * 双链渲成《X》主色但暂不可点（跳语义挂账）。
 */
private fun buildInlineAnnotated(
    text: String,
    baseWeight: FontWeight?,
    baseColor: Color?,
    linkColor: Color,
): AnnotatedString {
    val buf = StringBuilder()
    val spans = ArrayList<Triple<Int, Int, SpanStyle>>()
    var last = 0
    INLINE_RE.findAll(text).forEach { m ->
        if (m.range.first > last) buf.append(text, last, m.range.first)
        val g = m.groupValues
        val start = buf.length
        when {
            g[1].isNotEmpty() -> { buf.append(g[1]); spans += Triple(start, buf.length, SpanStyle(fontWeight = FontWeight.Bold)) }
            g[2].isNotEmpty() -> { buf.append(g[2]); spans += Triple(start, buf.length, SpanStyle(fontWeight = FontWeight.Bold)) }
            g[3].isNotEmpty() -> { buf.append(g[3]); spans += Triple(start, buf.length, SpanStyle(textDecoration = TextDecoration.LineThrough)) }
            g[4].isNotEmpty() -> { buf.append(g[4]); spans += Triple(start, buf.length, SpanStyle(fontFamily = FontFamily.Monospace)) }
            g[5].isNotEmpty() -> { buf.append(g[5]); spans += Triple(start, buf.length, SpanStyle(fontStyle = FontStyle.Italic)) }
            g[6].isNotEmpty() -> {
                val label = g[7].ifEmpty { g[6] }.trim()
                buf.append('《').append(label).append('》')
                spans += Triple(start, buf.length, SpanStyle(color = linkColor))
            }
            g[8].isNotEmpty() -> { buf.append(g[8]); spans += Triple(start, buf.length, SpanStyle(color = linkColor)) }
        }
        last = m.range.last + 1
    }
    buf.append(text.substring(last))
    val out = buf.toString()
    return buildAnnotatedString {
        append(out)
        if (baseWeight != null) addStyle(SpanStyle(fontWeight = baseWeight), 0, out.length)
        if (baseColor != null) addStyle(SpanStyle(color = baseColor), 0, out.length)
        // 后加的 span 在同属性上覆盖先加的：token 样式要压在基样式上
        spans.forEach { (s, e, st) -> addStyle(st, s, e) }
    }
}

@Composable
private fun MdInlineText(
    text: String,
    style: TextStyle = MaterialTheme.typography.bodyMedium,
    fontWeight: FontWeight? = null,
    color: Color? = null,
    modifier: Modifier = Modifier,
) {
    val linkColor = MaterialTheme.colorScheme.primary
    val annotated = remember(text, fontWeight, color, linkColor) {
        buildInlineAnnotated(text, fontWeight, color, linkColor)
    }
    Text(annotated, style = style, modifier = modifier)
}

/**
 * 笔记本管理编辑（手机 `NotesScreen.NotebookDialog` asScreen 形态直译，第九批）。
 *
 * 旧桌面只有「新建笔记本」（写死名字），没有任何改名/换封面/删除入口——用户点名
 * 「还遗留一堆细分页面没同步」。手机真构图：封面预览 + 「选择封面」→ 分隔线 →
 * 名称 + 封面细节（文字款：封面文字 + 文字排列；配色款：配色方案）→ 分隔线 → 删除笔记本。
 * 保存走手机同一份 onConfirm 语义（写 name/coverStyle/coverText/coverLayout，
 * 其余字段原样保留）；删除 = 软删（回收站可恢复）。
 *
 * 挂账：图标款/MC 款的图标选择器与多图标排列（桌面 CoverArtPack 素材池未注册全量）、
 * 标签编辑（桌面无 LabelStore 全局标签库）、自定义封面预设库（无 Graph.settings 链）。
 */
@Composable
private fun NotebookEditorBoard(
    book: JSONObject?,
    onBack: () -> Unit,
    store: JsonStore,
    onDeleted: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        shape = RoundedCornerShape(BoardLayout.Shape),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        if (book == null) {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                BoardHeader(
                    title = "笔记本",
                    leading = { IconButton(onClick = onBack, modifier = Modifier.pressScale()) { Icon(Icons.Filled.ArrowBack, "返回笔记本网格") } },
                )
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Text(
                        "笔记本已不在（可能被删除）",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            return@Surface
        }
        var name by remember(book) { mutableStateOf(book.optString("name")) }
        var style by remember(book) { mutableIntStateOf(normalizeCoverStyle(book.optInt("coverStyle", COVER_SOLID))) }
        var customText by remember(book) { mutableStateOf(book.optString("coverText")) }
        var customLayout by remember(book) { mutableIntStateOf(book.optInt("coverLayout", 0)) }
        var showPicker by remember { mutableStateOf(false) }
        var confirmDelete by remember { mutableStateOf(false) }

        val curBase = coverBaseStyle(style)
        val palCount = CoverPalettes.countOf(curBase)
        val bad = name.isBlank()

        Column(Modifier.fillMaxSize()) {
            // 板内头（手机 NotebookDialog asScreen：顶栏只放返回 + 标题，
            // 确定/取消在**底栏**——与计划/待办编辑器（v56.2 把保存移进标题栏）是两套口径，
            // 别照抄。桌面无 Scaffold，底栏用板底一行右对齐按钮表达。）
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().height(52.dp).padding(start = 4.dp, end = 8.dp),
            ) {
                IconButton(onClick = onBack, modifier = Modifier.pressScale()) {
                    Icon(Icons.Filled.ArrowBack, "返回")
                }
                Text(
                    "管理笔记本",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
                Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)))

                val bodyModifier = Modifier.fillMaxWidth().weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                Column(
                    // 同 PlanPane：无头出图时钟不推进 → alpha 停 0 正文全空，钩子命中时跳过进场
                    if (System.getenv("TABLETSHOT_OPEN_BOOK") == "1") bodyModifier
                    else bodyModifier.editorContentEnter(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                // 封面预览（手机 120×150 同尺寸；title 用当前名字实时压印）
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    NotebookCover(
                        style = style,
                        modifier = Modifier.width(120.dp).height(150.dp),
                        text = customText, layout = customLayout,
                        title = name.ifBlank { "笔记本" },
                    )
                }
                // 「选择封面」满宽文字钮（手机同款：弹窗里点击区太窄点不中）
                TextButton(onClick = { showPicker = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("选择封面")
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)))

                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text("名称") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                // 文字款：封面文字 + 文字排列（手机 v19.38 就地编辑同构）
                if (curBase == COVER_TEXT) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "封面文字", style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = customText, onValueChange = { customText = it },
                            placeholder = { Text("笔记本名或任意文字") }, singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            "文字排列", style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf("网格", "错行", "斜向", "居中").forEachIndexed { i, n ->
                                AppFilterChip(selected = customLayout == i, onClick = { customLayout = i }, label = n)
                            }
                        }
                    }
                }

                // 配色方案（手机 v19.34：单配色款式不画这一排）
                if (palCount > 1) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "配色方案", style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            for (i in 0 until palCount) {
                                AppFilterChip(
                                    selected = i == coverPaletteIndex(style),
                                    onClick = { style = encodeCoverStyle(curBase, i) },
                                    label = CoverPalettes.labelOf(curBase, i),
                                )
                            }
                        }
                    }
                }

                Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)))
                // 删除笔记本（仅编辑态；笔记随本进回收站，本体不可恢复 → 二次确认）
                TextButton(onClick = { confirmDelete = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("删除笔记本", color = MaterialTheme.colorScheme.error)
                }
                Spacer(Modifier.height(24.dp))
            }

            // 底栏：取消 / 确定（手机 asScreen bottomBar 同位同语义；右对齐）
            Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton(onClick = onBack) { Text("取消") }
                TextButton(
                    enabled = !bad,
                    onClick = {
                        if (bad) return@TextButton
                        val rec = JSONObject(book.toString())
                        rec.put("name", name.trim())
                        rec.put("coverStyle", style)
                        rec.put("coverText", customText.trim())
                        rec.put("coverLayout", customLayout)
                        store.upsert("notebooks", rec)
                        onBack()
                    },
                ) { Text("确定") }
            }
        }

        // 删除二次确认（手机同文案）
        if (confirmDelete) {
            AlertDialog(
                onDismissRequest = { confirmDelete = false },
                modifier = Modifier.motionEnter(),
                title = { Text("删除笔记本？") },
                text = { Text("「${name.ifBlank { book.optString("name") }}」里的笔记会一起进回收站，笔记本本体不可恢复。") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDelete = false
                        store.softDelete("notebooks", book.optString("id"))
                        onDeleted()
                    }) { Text("删除", color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } },
            )
        }

        if (showPicker) {
            CoverPickerDialog(
                style = style,
                customText = customText,
                customLayout = customLayout,
                onPick = { st, pal, text, layout ->
                    style = encodeCoverStyle(st, pal)
                    if (st == COVER_TEXT) { customText = text; customLayout = layout }
                    showPicker = false
                },
                onDismiss = { showPicker = false },
            )
        }
    }
}

/**
 * 封面样式选择器（手机 `NotebookDialog` 的 showPicker AlertDialog 直译）：
 * 2 列网格铺 [COVER_PICKER_STYLES]，选中态 2dp primary 描边；
 * 选到具体内容（文字款已填）时文字款格让位，避免同屏两个框。
 * 挂账：自定义封面预设库（桌面无 Graph.settings.customCovers 链）。
 */
@Composable
private fun CoverPickerDialog(
    style: Int,
    customText: String,
    customLayout: Int,
    onPick: (base: Int, palette: Int, text: String, layout: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val curBase = coverBaseStyle(style)
    val curPal = CoverPalettes.clampPalette(curBase, coverPaletteIndex(style))
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.motionEnter(),
        title = { Text("选择封面样式") },
        text = {
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                modifier = Modifier.height(430.dp).padding(horizontal = 4.dp),
                contentPadding = PaddingValues(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(COVER_PICKER_STYLES) { st ->
                    val selected = st == curBase && !(st == COVER_TEXT && customText.isNotBlank())
                    val pal = CoverPalettes.clampPalette(st, coverPaletteIndex(style))
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .then(if (selected) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(10.dp)) else Modifier)
                            // 切款式时保留配色序号（换款不该顺手把配色重置掉）
                            .clickable { onPick(st, if (st == curBase) curPal else pal, customText, customLayout) },
                    ) {
                        Column {
                            NotebookCover(
                                encodeCoverStyle(st, pal),
                                Modifier.fillMaxWidth().aspectRatio(0.85f),
                            )
                            if (st == COVER_TEXT || st == COVER_ICON || st == COVER_MC) {
                                Text(
                                    when (st) {
                                        COVER_TEXT -> "文字封面"
                                        COVER_ICON -> "图标封面"
                                        else -> "◆版封面"
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.padding(top = 4.dp, bottom = 6.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
