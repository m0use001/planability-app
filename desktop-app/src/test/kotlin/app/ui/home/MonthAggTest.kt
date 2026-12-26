package app.ui.home

import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 全屏日历月视图聚合纯函数门（2026-12-21 phone-c 第十九批）。
 * 植入故障已验证：把 completion 的 done 判据 status 改错 → 完成数用例红；
 * 把 scheduleDay 解析长度阈值改短 → 日程归日用例红。
 */
class MonthAggTest {

    private val zone = ZoneId.systemDefault()
    private fun dayKeyMs(d: LocalDate) = d.atStartOfDay(zone).toInstant().toEpochMilli()

    @Test
    fun `todoDay 用 date 字段退回 createdAt`() {
        val byDate = JSONObject().put("date", dayKeyMs(LocalDate.of(2026, 12, 20)))
        assertEquals(LocalDate.of(2026, 12, 20), MonthAgg.todoDay(byDate))
        val byCreated = JSONObject().put("createdAt", dayKeyMs(LocalDate.of(2026, 12, 18)))
        assertEquals(LocalDate.of(2026, 12, 18), MonthAgg.todoDay(byCreated))
        assertEquals(null, MonthAgg.todoDay(JSONObject()))
    }

    @Test
    fun `scheduleDay 取 startIso 前10位`() {
        val s = JSONObject().put("startIso", "2026-12-21T09:00:00")
        assertEquals(LocalDate.of(2026, 12, 21), MonthAgg.scheduleDay(s))
        assertEquals(null, MonthAgg.scheduleDay(JSONObject().put("startIso", "")))
    }

    @Test
    fun `completion 完成数与总数`() {
        val day = LocalDate.of(2026, 12, 21)
        val todos = listOf(
            JSONObject().put("date", dayKeyMs(day)).put("status", "done"),
            JSONObject().put("date", dayKeyMs(day)).put("status", "done"),   // 第二个 done（判别 done/open）
            JSONObject().put("date", dayKeyMs(day)).put("status", "open"),
            JSONObject().put("date", dayKeyMs(day.plusDays(1))).put("status", "done"), // 别天
        )
        val sched = listOf(JSONObject().put("startIso", "$day" + "T09:00:00"))
        val (done, total) = MonthAgg.completion(day, sched, todos)
        assertEquals(2, done)        // 当天 2 个 done 待办（若判据错成 open 会得 1）
        assertEquals(4, total)       // 当天 3 待办 + 1 日程
    }

    @Test
    fun `dayItems 按当日时刻升序`() {
        val day = LocalDate.of(2026, 12, 21)
        val todos = listOf(
            JSONObject().put("date", dayKeyMs(day)).put("title", "晚").put("time", "20:00"),
            JSONObject().put("date", dayKeyMs(day)).put("title", "早").put("time", "08:00"),
        )
        val sched = listOf(JSONObject().put("startIso", "$day" + "T12:00:00").put("title", "午"))
        val items = MonthAgg.dayItems(day, sched, todos)
        assertEquals(3, items.size)
        assertEquals("早", items[0].second.optString("title"))
        assertEquals("午", items[1].second.optString("title"))
        assertEquals("晚", items[2].second.optString("title"))
    }

    @Test
    fun `空天无事项`() {
        assertTrue(MonthAgg.dayItems(LocalDate.of(2020, 1, 1), emptyList(), emptyList()).isEmpty())
    }
}
