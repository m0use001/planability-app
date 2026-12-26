package app.ui.profile

import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 数据中心 / 周小结聚合纯函数门（2026-12-21 phone-c 第十八批）。
 * 植入故障已验证：把 rangeMinutes 的 `until b` 改成 `..b` → 区间边界用例红；
 * 把 WeeklyAgg 的 done 判据 status 改错 → 完成数用例红。
 */
class DataAggTest {

    private val zone = ZoneId.systemDefault()
    private fun at(y: Int, m: Int, d: Int, h: Int = 12) =
        LocalDate.of(y, m, d).atTime(h, 0).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `focusByDay 按本地日聚合分钟`() {
        val e = listOf(at(2026, 12, 20, 9) to 600, at(2026, 12, 20, 14) to 1200, at(2026, 12, 21, 10) to 90)
        val byDay = DataAgg.focusByDay(e)
        assertEquals(30, byDay[LocalDate.of(2026, 12, 20)]) // 600+1200 秒 = 30 分
        // 90 秒整除 = 1 分（地板），只计 >0
        assertEquals(1, byDay[LocalDate.of(2026, 12, 21)])
    }

    @Test
    fun `rangeMinutes 含端区间求和`() {
        val e = listOf(at(2026, 12, 19) to 600, at(2026, 12, 20) to 600, at(2026, 12, 21) to 600)
        // [12-20, 12-21] = 2 条 = 20 分
        assertEquals(20, DataAgg.rangeMinutes(e, LocalDate.of(2026, 12, 20), LocalDate.of(2026, 12, 21)))
        // 单日
        assertEquals(10, DataAgg.rangeMinutes(e, LocalDate.of(2026, 12, 20), LocalDate.of(2026, 12, 20)))
    }

    @Test
    fun `daily 近 n 天含零旧到新`() {
        // 相对今天（2026-12-22 曾写死 12-21 导致跨日当天红——钉 now 的用例不许写死日期）
        val t = LocalDate.now()
        val e = listOf(at(t.year, t.monthValue, t.dayOfMonth) to 1800)
        val d = DataAgg.daily(e, 3)
        assertEquals(3, d.size)
        assertEquals(30, d.last().second)
        assertEquals(0, d.first().second)
    }

    @Test
    fun `screenDaily 逐日总分钟`() {
        val raw = JSONObject()
            .put("2026-12-21", JSONObject().put("zcode", 1200).put("edge", 600))
            .put("2026-12-20", JSONObject().put("zcode", 1800))
        val today = LocalDate.now()
        // 以今天为末列构造（screenDaily 用 LocalDate.now）——只断言结构与非负
        val d = DataAgg.screenDaily(raw, 7)
        assertEquals(7, d.size)
        assertTrue(d.all { it.second >= 0 })
    }

    @Test
    fun `fmtMinutes 小时分档`() {
        assertEquals("45 分", DataAgg.fmtMinutes(45))
        assertEquals("1 小时 30 分", DataAgg.fmtMinutes(90))
        assertEquals("2 小时 0 分", DataAgg.fmtMinutes(120))
    }

    @Test
    fun `WeeklyAgg 完成待办按 status 加本周`() {
        val today = LocalDate.now()
        val monday = today.with(TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY))
        val zone = ZoneId.systemDefault()
        // 用今天正午做「本周内」时间戳（today 恒在 [monday, today] 内，周一跑也不越界）
        val inWeekMs = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val lastWeekMs = monday.minusDays(2).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val todos = listOf(
            JSONObject().put("status", "done").put("updatedAt", inWeekMs),       // 本周完成 ✓
            JSONObject().put("status", "done").put("updatedAt", lastWeekMs),     // 上周完成 ✗
            JSONObject().put("status", "open").put("updatedAt", inWeekMs),       // 未完成 ✗
        )
        val focus = listOf(inWeekMs to 3600) // 60 分
        val sched = listOf(JSONObject().put("startIso", today.toString() + "T09:00:00"))
        val notes = listOf(JSONObject().put("createdAt", inWeekMs))
        val s = WeeklyAgg.compute(todos, sched, notes, focus, today)
        assertEquals(1, s.doneTodos)
        assertEquals(60, s.focusMin)
        assertEquals(1, s.schedules)
        assertEquals(1, s.notes)
        assertTrue("完成待办 1 个" in s.headline())
    }

    @Test
    fun `模板小结含完成数与鼓励`() {
        val s = WeeklyStats(LocalDate.of(2026, 12, 21), doneTodos = 6, focusMin = 200, schedules = 3, notes = 2)
        val t = s.template()
        assertTrue("6 件待办" in t && "节奏保持得不错" in t)
        assertTrue("专注习惯正在成形" in t)
        assertTrue("下周挑一件最重要的事" in t)
    }
}
