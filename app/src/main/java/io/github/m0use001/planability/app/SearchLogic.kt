package io.github.m0use001.planability.app

/**
 * 全局搜索的**纯逻辑层**（2026-11-27，全局搜索改版）。
 *
 * 为什么单独成文件：原来搜索抽屉里「查库 → 拼一行 → 平铺」全写在一个 @Composable 里，
 * 分组/折叠/默认范围这些规则没法测，也没法在 UI 之外复用。这里把全部规则提纯成
 * 无 IO、无 Android 依赖的函数，[SearchLogicTest] 逐条钉住。
 *
 * 用户实报的问题（截图）：关键词「微积分」下，同名待办连着列四条、已完成和待完成混排、
 * 副标题只有「已完成/待完成」分不清是哪天哪项、首屏还被今日评分卡吃掉一半。
 * 对应规则：
 * - 同类型同标题折叠成一行（×N），点开再展开；
 * - 主列表默认只要「未完成 + 近 90 天」，其余收进「历史/已完成」分组；
 * - 副标题给出「类型 · 项目 · 时间 · 状态」；
 * - 结果按 待办 → 日程 → 笔记 分组，组内标题命中优先、时间倒序。
 */

/** 搜索结果种类（顺序即分组顺序）。 */
internal enum class SearchKind(val label: String) {
    TODO("待办"),
    SCHEDULE("日程"),
    NOTE("笔记"),
}

/**
 * 一条候选结果（已从各仓库取回并归一化）。
 *
 * @param atMillis 业务时间：待办取 date/due、日程取 start、笔记取 updatedAt；0 = 无时间
 * @param done 已完成待办 / 已归档笔记 → 默认进「历史」组
 * @param titleHit 关键词命中在标题（排序优先），否则视为正文命中
 */
internal data class SearchItem(
    val kind: SearchKind,
    val id: Long,
    val title: String,
    val projectId: Long = 0,
    val projectName: String = "",
    val atMillis: Long = 0,
    val done: Boolean = false,
    val whenText: String = "",
    val snippet: String = "",
    val titleHit: Boolean = true,
)

/** 折叠后的一行：同类型同标题的若干条合并（[count] = 原始条数）。 */
internal data class SearchRowModel(val items: List<SearchItem>) {
    val primary: SearchItem get() = items.first()
    val count: Int get() = items.size
    val kind: SearchKind get() = primary.kind
    val title: String get() = primary.title
}

/** 一个分组（待办/日程/笔记）。 */
internal data class SearchSection(val kind: SearchKind, val rows: List<SearchRowModel>)

/** 搜索页最终视图模型：主分组 + 折叠起来的历史/已完成。 */
internal data class SearchView(
    val sections: List<SearchSection>,
    val archived: List<SearchRowModel>,
) {
    val primaryRowCount: Int get() = sections.sumOf { it.rows.size }
    val archivedRowCount: Int get() = archived.size
    val isEmpty: Boolean get() = primaryRowCount == 0 && archivedRowCount == 0
}

/** 主列表每组默认显示几行，其余折叠成「还有 N 项」。 */
internal const val SECTION_PREVIEW_ROWS = 3
/** 默认「近 N 天」窗口（日程往回、待办往回）。 */
internal const val RECENT_WINDOW_DAYS = 90L
private const val DAY_MS = 86_400_000L

/**
 * 关键词高亮分段：把 [text] 按 [query] 切成交替的 (片段, 是否命中)。
 *
 * 规则：大小写不敏感、空白切词后**每个词**都高亮、重叠取并集（不重复切同一段）。
 * 纯函数，返回可直接喂给 AnnotatedString 的分段列表。
 */
internal fun highlightSpans(text: String, query: String): List<Pair<String, Boolean>> {
    if (text.isEmpty()) return emptyList()
    val terms = query.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
    if (terms.isEmpty()) return listOf(text to false)
    // 收集命中区间（并集）
    val hits = BooleanArray(text.length)
    terms.forEach { term ->
        var from = 0
        while (from <= text.length - term.length) {
            val i = text.indexOf(term, from, ignoreCase = true)
            if (i < 0) break
            for (k in i until i + term.length) hits[k] = true
            from = i + 1
        }
    }
    val out = ArrayList<Pair<String, Boolean>>()
    var i = 0
    while (i < text.length) {
        val flag = hits[i]
        var j = i
        while (j < text.length && hits[j] == flag) j++
        out += text.substring(i, j) to flag
        i = j
    }
    return out
}

/** 副标题：「类型 · 项目 · 时间 · 状态」，空的部分自动跳过。 */
internal fun subtitleOf(item: SearchItem): String = buildList {
    add(item.kind.label)
    if (item.projectName.isNotBlank()) add(item.projectName)
    if (item.whenText.isNotBlank()) add(item.whenText)
    if (item.kind == SearchKind.TODO) add(if (item.done) "已完成" else "待完成")
    if (item.snippet.isNotBlank()) add(item.snippet)
}.joinToString(" · ")

/**
 * 是否落在「主列表」窗口内。
 *
 * - 已完成待办：默认排除（进历史组），`includeDone=true` 才进主列表；
 * - 日程：`atMillis`（开始时间）早于 `now - 90 天` 视为历史；
 * - 待办：有业务时间的按 90 天窗口，**无时间（date/due 都 0）的始终算现行**；
 * - 笔记：不设时间窗（文档类，久远也常被引用）。
 */
internal fun inPrimaryWindow(
    item: SearchItem,
    nowMillis: Long,
    includeDone: Boolean,
    includeOld: Boolean,
): Boolean {
    if (item.done && item.kind == SearchKind.TODO && !includeDone) return false
    if (item.kind == SearchKind.NOTE) return true
    if (item.atMillis <= 0L) return true
    if (includeOld) return true
    return item.atMillis >= nowMillis - RECENT_WINDOW_DAYS * DAY_MS
}

/** 组内排序：标题命中 > 正文命中；其次时间倒序；无时间的垫底。 */
internal fun compareItems(a: SearchItem, b: SearchItem): Int {
    if (a.titleHit != b.titleHit) return if (a.titleHit) -1 else 1
    val at = if (a.atMillis > 0) a.atMillis else Long.MIN_VALUE
    val bt = if (b.atMillis > 0) b.atMillis else Long.MIN_VALUE
    return bt.compareTo(at)
}

/**
 * 同类型同标题折叠：按 (kind, 标题去空白) 归并，保留排序最靠前的一条作为代表。
 * 折叠必须在**分窗之前**做，否则「3 条同名、其中 2 条已完成」会被拆到两组里，
 * 用户看到主列表一条 + 历史两条，等于没折叠。
 */
internal fun foldByTitle(items: List<SearchItem>): List<SearchRowModel> {
    val buckets = LinkedHashMap<Pair<SearchKind, String>, MutableList<SearchItem>>()
    items.forEach { item ->
        val key = item.kind to item.title.trim()
        buckets.getOrPut(key) { ArrayList() } += item
    }
    return buckets.values.map { list ->
        SearchRowModel(list.sortedWith(::compareItems))
    }.sortedWith { a, b -> compareItems(a.primary, b.primary) }
}

/**
 * 构建搜索页视图模型（纯函数，UI 只负责画）。
 *
 * @param kindFilter 非空则只保留该类型（过滤 chip）；null = 全部
 */
internal fun buildSearchView(
    items: List<SearchItem>,
    nowMillis: Long,
    kindFilter: SearchKind? = null,
    includeDone: Boolean = false,
    includeOld: Boolean = false,
): SearchView {
    val filtered = if (kindFilter == null) items else items.filter { it.kind == kindFilter }
    if (filtered.isEmpty()) return SearchView(emptyList(), emptyList())
    // 先按标题折叠，再分窗——避免同名条目被拆到主列表与历史组各一份
    val folded = foldByTitle(filtered)
    val primary = folded.filter { row -> row.items.any { inPrimaryWindow(it, nowMillis, includeDone, includeOld) } }
    val archived = folded.filter { row -> !primary.contains(row) }
    val sections = SearchKind.entries.mapNotNull { kind ->
        val rows = primary.filter { it.kind == kind }
        if (rows.isEmpty()) null else SearchSection(kind, rows)
    }
    return SearchView(sections, archived)
}

// ---------- 最近搜索（持久化在 settings KV，格式极简：换行分隔） ----------

/** 最近搜索最多保留条数。 */
internal const val RECENT_SEARCH_MAX = 8

internal fun decodeRecent(raw: String?): List<String> =
    raw.orEmpty().lineSequence().map { it.trim() }.filter { it.isNotBlank() }.distinct().take(RECENT_SEARCH_MAX).toList()

/** 把一条关键词推到队首（去重、截断），返回新列表。 */
internal fun pushRecent(current: List<String>, q: String): List<String> {
    val term = q.trim()
    if (term.isEmpty()) return current
    return (listOf(term) + current.filter { !it.equals(term, ignoreCase = true) }).take(RECENT_SEARCH_MAX)
}

internal fun encodeRecent(list: List<String>): String = list.take(RECENT_SEARCH_MAX).joinToString("\n")
