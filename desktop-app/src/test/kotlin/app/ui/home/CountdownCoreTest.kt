package app.ui.home

import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 第二十三批门：倒数日纯函数（解析/月角标/剩余天数/文案/保存形状）。
 * 语义与手机 `Countdown` 实体（shared，nextDate/weekdayLabel/kindLabel）同源——
 * parse 直接构造实体调实体方法，不抄逻辑。
 */
class CountdownCoreTest {

    private fun json(
        title: String = "期末考试",
        targetDate: LocalDate = LocalDate.of(2026, 12, 25),
        repeatYearly: Boolean = false,
        weekday: Int = -1,
        dayOfMonth: Int = -1,
        note: String = "",
    ) = org.json.JSONObject().apply {
        put("id", "e_test")
        put("title", title)
        put("target", targetDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
        put("repeatYearly", repeatYearly)
        put("weekday", weekday)
        put("dayOfMonth", dayOfMonth)
        if (note.isNotBlank()) put("note", note)
    }

    @Test
    fun `parse - reads all seven fields`() {
        val c = CountdownCore.parse(json(repeatYearly = true, weekday = 5, dayOfMonth = 25, note = "x"))
        assertEquals("期末考试", c.title)
        assertTrue(c.repeatYearly)
        assertEquals(5, c.weekday)
        assertEquals(25, c.dayOfMonth)
        assertEquals("x", c.note)
    }

    @Test
    fun `marks - weekly type marks every matching weekday in month`() {
        // 2026-12：周五 = 4/11/18/25
        val items = listOf(json(weekday = 5, targetDate = LocalDate.of(2026, 12, 4)))
        val marks = CountdownCore.marks(items, YearMonth.of(2026, 12))
        assertEquals(
            setOf(
                LocalDate.of(2026, 12, 4),
                LocalDate.of(2026, 12, 11),
                LocalDate.of(2026, 12, 18),
                LocalDate.of(2026, 12, 25),
            ),
            marks,
        )
    }

    @Test
    fun `marks - monthly type clamps small months to month end`() {
        // 31 号型在 2 月取月末（2026-02 = 28）
        val items = listOf(json(dayOfMonth = 31, targetDate = LocalDate.of(2026, 1, 31)))
        val marks = CountdownCore.marks(items, YearMonth.of(2026, 2))
        assertEquals(setOf(LocalDate.of(2026, 2, 28)), marks)
    }

    @Test
    fun `marks - fixed date only marks its own month`() {
        val items = listOf(json(targetDate = LocalDate.of(2026, 12, 25)))
        assertEquals(
            setOf(LocalDate.of(2026, 12, 25)),
            CountdownCore.marks(items, YearMonth.of(2026, 12)),
        )
        assertTrue(CountdownCore.marks(items, YearMonth.of(2026, 11)).isEmpty())
        assertTrue(CountdownCore.marks(items, YearMonth.of(2027, 12)).isEmpty())
    }

    @Test
    fun `marks - yearly type follows target year not calendar year (phone semantics)`() {
        // 手机 CalendarView else 分支：target 落在当月区间才标、**不按年推算**
        //（repeatYearly 只影响列表 nextDate 推算，角标不跨年）——2020-06-01 的每年型
        // 只标 2020-06，2026-06 不标。
        val items = listOf(json(repeatYearly = true, targetDate = LocalDate.of(2020, 6, 1)))
        assertTrue(CountdownCore.marks(items, YearMonth.of(2026, 6)).isEmpty())
        assertEquals(
            setOf(LocalDate.of(2020, 6, 1)),
            CountdownCore.marks(items, YearMonth.of(2020, 6)),
        )
    }

    @Test
    fun `daysLeft - zero means today and negative means past`() {
        val today = LocalDate.of(2026, 12, 21)
        assertEquals(4, CountdownCore.daysLeft(json(targetDate = LocalDate.of(2026, 12, 25)), today))
        assertEquals(0, CountdownCore.daysLeft(json(targetDate = today), today))
        assertEquals(-2, CountdownCore.daysLeft(json(targetDate = LocalDate.of(2026, 12, 19)), today))
        // 每周型按下一次出现算（今天周一 → 周五 = 4 天）
        assertEquals(4, CountdownCore.daysLeft(json(weekday = 5, targetDate = today), today))
    }

    @Test
    fun `dateLabel and kindBadge match phone wording`() {
        assertEquals("每周五", CountdownCore.dateLabel(json(weekday = 5, targetDate = LocalDate.of(2026, 12, 4))))
        // 类型胶囊=手机 kindLabel（weekdayLabel 原样「周五」，不带「每」——日期行才带）
        assertEquals("周五", CountdownCore.kindBadge(json(weekday = 5, targetDate = LocalDate.of(2026, 12, 4))))
        assertEquals(
            "每月5号（大月取月末）",
            CountdownCore.dateLabel(json(dayOfMonth = 5, targetDate = LocalDate.of(2026, 1, 5))),
        )
        assertEquals("每年", CountdownCore.kindBadge(json(repeatYearly = true, targetDate = LocalDate.of(2026, 1, 1))))
        assertEquals("2026年12月25日", CountdownCore.dateLabel(json()))
        assertNull(CountdownCore.kindBadge(json()), "一次性固定日不摆类型胶囊（手机同构）")
    }

    @Test
    fun `toJson - type maps to weekday dayOfMonth repeatYearly exactly`() {
        // 每周几型：weekday=3，其余归位
        val weekly = CountdownCore.toJson("e_1", "跑", 2, LocalDate.of(2026, 12, 21), 3, 31, "")
        assertEquals(3, weekly.getInt("weekday"))
        assertEquals(-1, weekly.getInt("dayOfMonth"))
        assertFalse(weekly.getBoolean("repeatYearly"))
        // 每月几号型
        val monthly = CountdownCore.toJson(null, "考", 3, LocalDate.of(2026, 12, 21), 7, 10, "n")
        assertEquals(-1, monthly.getInt("weekday"))
        assertEquals(10, monthly.getInt("dayOfMonth"))
        assertFalse(monthly.getBoolean("repeatYearly"))
        assertEquals("n", monthly.getString("note"))
        // 每年型
        val yearly = CountdownCore.toJson(null, "生", 1, LocalDate.of(2026, 12, 21), 1, 1, "")
        assertTrue(yearly.getBoolean("repeatYearly"))
        assertEquals(-1, yearly.getInt("weekday"))
        assertEquals(-1, yearly.getInt("dayOfMonth"))
        // 一次性
        val once = CountdownCore.toJson(null, "约", 0, LocalDate.of(2026, 12, 25), 1, 1, "")
        assertFalse(once.getBoolean("repeatYearly"))
        assertFalse(once.has("id"), "新建不带 id（upsert 补新 id）")
        // typeOf 与 toJson 互逆
        assertEquals(2, CountdownCore.typeOf(weekly))
        assertEquals(3, CountdownCore.typeOf(monthly))
        assertEquals(1, CountdownCore.typeOf(yearly))
        assertEquals(0, CountdownCore.typeOf(once))
    }
}
