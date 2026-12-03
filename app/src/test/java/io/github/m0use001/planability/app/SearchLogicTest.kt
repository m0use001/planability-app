package io.github.m0use001.planability.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 全局搜索纯逻辑门（2026-11-27 改版）。
 *
 * 现场（用户截图，关键词「微积分」）：同名待办连着 4 条、已完成与待完成混排、
 * 副标题只有「已完成/待完成」、首屏被评分卡吃掉一半。这些规则以前散在 Composable 里
 * 没法测，现在全部提纯到 [SearchLogic]。
 */
class SearchLogicTest {

    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    private fun todo(
        id: Long, title: String, done: Boolean = false, at: Long = now - day,
        project: String = "", hit: Boolean = true,
    ) = SearchItem(
        kind = SearchKind.TODO, id = id, title = title, done = done,
        atMillis = at, projectName = project, titleHit = hit
    )

    private fun schedule(id: Long, title: String, at: Long = now) =
        SearchItem(kind = SearchKind.SCHEDULE, id = id, title = title, atMillis = at)

    private fun note(id: Long, title: String, at: Long = now) =
        SearchItem(kind = SearchKind.NOTE, id = id, title = title, atMillis = at)

    // ---------- 同名折叠 ----------

    @Test
    fun `同标题待办折叠成一行且计数正确`() {
        val view = buildSearchView(
            listOf(
                todo(1, "补微积分笔记"),
                todo(2, "补微积分笔记"),
                todo(3, "补微积分笔记"),
                todo(4, "微积分作业"),
            ),
            now
        )
        val rows = view.sections.single { it.kind == SearchKind.TODO }.rows
        assertEquals("4 条里只有 2 个不同标题 → 2 行", 2, rows.size)
        val folded = rows.first { it.title == "补微积分笔记" }
        assertEquals(3, folded.count)
        assertEquals("折叠行代表取排序第一条", 1L, folded.primary.id)
    }

    @Test
    fun `折叠在分窗之前——同名里有已完成的不会被拆成两处`() {
        val view = buildSearchView(
            listOf(
                todo(1, "补微积分笔记", done = false),
                todo(2, "补微积分笔记", done = true),
            ),
            now
        )
        val rows = view.sections.single { it.kind == SearchKind.TODO }.rows
        assertEquals("同名不该因完成态被拆到两组", 1, rows.size)
        assertEquals(2, rows[0].count)
        assertTrue("已完成的那条不单独出现在历史组", view.archived.isEmpty())
    }

    // ---------- 默认窗口 ----------

    @Test
    fun `已完成待办默认不进主列表`() {
        val view = buildSearchView(
            listOf(todo(1, "旧任务", done = true), todo(2, "新任务", done = false)),
            now
        )
        val rows = view.sections.single { it.kind == SearchKind.TODO }.rows
        assertEquals(1, rows.size)
        assertEquals("新任务", rows[0].title)
        assertEquals("已完成进历史组", 1, view.archived.size)
    }

    @Test
    fun `超过 90 天的日程进历史组 90 天内留在主列表`() {
        val view = buildSearchView(
            listOf(
                schedule(1, "很久以前的课", now - 200 * day),
                schedule(2, "最近的课", now - 10 * day),
            ),
            now
        )
        val rows = view.sections.single { it.kind == SearchKind.SCHEDULE }.rows
        assertEquals(1, rows.size)
        assertEquals("最近的课", rows[0].title)
        assertEquals(1, view.archived.size)
    }

    @Test
    fun `无时间的待办始终算现行`() {
        val view = buildSearchView(listOf(todo(1, "随时可做", at = 0L)), now)
        assertEquals(1, view.primaryRowCount)
        assertTrue(view.archived.isEmpty())
    }

    @Test
    fun `打开历史开关后全部回主列表`() {
        val view = buildSearchView(
            listOf(todo(1, "旧任务", done = true), schedule(2, "老课", now - 200 * day)),
            now, includeDone = true, includeOld = true
        )
        assertEquals(0, view.archivedRowCount)
        assertEquals("待办 1 + 日程 1", 2, view.primaryRowCount)
    }

    @Test
    fun `笔记不设时间窗`() {
        val view = buildSearchView(listOf(note(1, "两年前的推导", now - 700 * day)), now)
        assertEquals(1, view.primaryRowCount)
    }

    // ---------- 分组与排序 ----------

    @Test
    fun `分组顺序为 待办 日程 笔记`() {
        val view = buildSearchView(
            listOf(note(1, "n"), schedule(2, "s"), todo(3, "t")),
            now
        )
        assertEquals(
            listOf(SearchKind.TODO, SearchKind.SCHEDULE, SearchKind.NOTE),
            view.sections.map { it.kind }
        )
    }

    @Test
    fun `组内标题命中优先于正文命中`() {
        val view = buildSearchView(
            listOf(
                todo(1, "正文命中", hit = false),
                todo(2, "标题命中", hit = true),
            ),
            now
        )
        val rows = view.sections.single().rows
        assertEquals("标题命中排在前", "标题命中", rows[0].title)
    }

    @Test
    fun `类型过滤只保留选中类型`() {
        val view = buildSearchView(
            listOf(todo(1, "t"), note(2, "n")), now, kindFilter = SearchKind.NOTE
        )
        assertEquals(listOf(SearchKind.NOTE), view.sections.map { it.kind })
    }

    // ---------- 高亮 ----------

    @Test
    fun `高亮按词切分并合并不重叠`() {
        val spans = highlightSpans("补微积分笔记", "微积分")
        assertEquals(listOf("补" to false, "微积分" to true, "笔记" to false), spans)
        assertEquals("拼回去等于原文", "补微积分笔记", spans.joinToString("") { it.first })
    }

    @Test
    fun `高亮大小写不敏感且多词都高亮`() {
        val spans = highlightSpans("CET4 四级备考", "cet4 备考")
        assertTrue("CET4 应命中", spans.any { it.second && it.first.equals("CET4", true) })
        assertTrue("备考应命中", spans.any { it.second && it.first == "备考" })
        assertEquals("cet4 四级备考".length, spans.joinToString("") { it.first }.length)
    }

    @Test
    fun `空关键词不高亮`() {
        assertEquals(listOf("原文" to false), highlightSpans("原文", "   "))
    }

    // ---------- 副标题 ----------

    @Test
    fun `副标题给出类型 项目 时间 状态`() {
        val s = subtitleOf(
            SearchItem(
                kind = SearchKind.TODO, id = 1, title = "t", projectName = "微积分",
                whenText = "11-26", done = false
            )
        )
        assertEquals("待办 · 微积分 · 11-26 · 待完成", s)
    }

    @Test
    fun `副标题跳过空字段`() {
        assertEquals("笔记", subtitleOf(SearchItem(kind = SearchKind.NOTE, id = 1, title = "t")))
    }

    // ---------- 最近搜索 ----------

    @Test
    fun `最近搜索去重推到队首并截断`() {
        val l = (1..RECENT_SEARCH_MAX).map { "q$it" }
        val next = pushRecent(l, "q3")
        assertEquals("q3", next.first())
        assertEquals(RECENT_SEARCH_MAX, next.size)
        assertEquals("不该有重复", next.size, next.distinct().size)

        val overflow = pushRecent(l, "new")
        assertEquals("new", overflow.first())
        assertEquals(RECENT_SEARCH_MAX, overflow.size)
        assertFalse("最旧的被挤掉", overflow.contains("q$RECENT_SEARCH_MAX"))
    }

    @Test
    fun `最近搜索编解码往返`() {
        val l = listOf("微积分", "四级 单词", "军训")
        assertEquals(l, decodeRecent(encodeRecent(l)))
        assertEquals(emptyList<String>(), decodeRecent(null))
        assertEquals(emptyList<String>(), decodeRecent("  \n \n"))
    }

    // ---------- 空结果 ----------

    @Test
    fun `空输入或全被过滤时视图为空`() {
        assertTrue(buildSearchView(emptyList(), now).isEmpty)
        assertTrue(buildSearchView(listOf(todo(1, "x", done = true)), now).let { !it.isEmpty })
    }
}
