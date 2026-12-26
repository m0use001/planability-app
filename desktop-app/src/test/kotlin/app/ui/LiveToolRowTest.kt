package app.ui

import kotlin.test.Test
import kotlin.test.assertEquals

/** P2.5 门：工具行活行纯逻辑（中文标签 + 实时秒不漂）。 */
class LiveToolRowTest {

    @Test
    fun `tool label maps core tools to Chinese`() {
        assertEquals("建待办", toolLabel("todo_create"))
        assertEquals("联网搜索", toolLabel("web_search"))
        assertEquals("追问", toolLabel("qa"))
        assertEquals("unknown_tool", toolLabel("unknown_tool"), "未收录原样返回")
    }

    @Test
    fun `elapsed seconds computed from wall clock not accumulated tick`() {
        val start = 1_000_000L
        assertEquals(0L, elapsedSeconds(start, start))
        assertEquals(5L, elapsedSeconds(start, now = start + 5_000L))
        assertEquals(0L, elapsedSeconds(start, now = start - 3_000L), "时钟回拨不负数")
    }
}
