package app.ui.common

import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 桌面全局标签聚合门（2026-12-21 phone-c 第二十批 Top5）。
 * 手机真源 = ui/common/LabelStore.kt loadGlobalLabels（三处来源并集 + 频次降序 + 同频次按名，
 * 无数据时不塞预置词）。植入故障已验证：把排序改成按名称升序 → 频次用例红。
 */
class DesktopLabelStoreTest {

    private fun rec(labels: String) = JSONObject().put("labels", labels)

    @Test
    fun `parse CSV trim distinct`() {
        assertEquals(listOf("工作", "学习"), DesktopLabelStore.parse("工作, 学习 ,工作, ,"))
        assertTrue(DesktopLabelStore.parse("").isEmpty())
    }

    @Test
    fun `collect 三处来源并集按频次降序`() {
        val books = listOf(rec("学习,工作"))
        val todos = listOf(rec("学习"), rec("生活"))
        val sched = listOf(rec("学习"), rec("工作"))
        // 学习=3 工作=2 生活=1
        assertEquals(
            listOf("学习", "工作", "生活"),
            DesktopLabelStore.collect(books, todos, sched),
        )
    }

    @Test
    fun `collect 同频次按名称排`() {
        assertEquals(listOf("学习", "工作"), DesktopLabelStore.collect(listOf(rec("工作,学习"))))
    }

    @Test
    fun `无数据时清单空（不塞预置词）`() {
        assertTrue(DesktopLabelStore.collect(emptyList(), emptyList(), emptyList()).isEmpty())
    }

    @Test
    fun `has 整段精确匹配非子串`() {
        val o = rec("学习,高等数学")
        assertTrue(DesktopLabelStore.has(o, "学习"))
        assertFalse(DesktopLabelStore.has(o, "高等"), "子串不算命中")
    }
}
