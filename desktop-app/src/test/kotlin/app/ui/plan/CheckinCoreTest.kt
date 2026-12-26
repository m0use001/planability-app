package app.ui.plan

import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 第二十五批门：打卡面板纯函数（候选判定/记录过滤/streak 连续天/月历点/类型徽章）。
 * dayKey=当日 0 点毫秒（AppTime 同口径）。
 */
class CheckinCoreTest {

    private fun dayKey(d: LocalDate): Long =
        d.atStartOfDay(ZoneOffset.ofHours(8)).toInstant().toEpochMilli()

    private fun todo(
        id: String, title: String = "t",
        supervision: Boolean = false, dataRecord: Boolean = false, kind: String = "", label: String = "",
    ) = org.json.JSONObject()
        .put("id", id).put("title", title)
        .put("supervisionEnabled", supervision)
        .put("dataRecordEnabled", dataRecord)
        .put("dataRecordKind", kind).put("dataRecordLabel", label)

    private fun rec(todoId: String, date: LocalDate, kind: String = "time", num: Double = 0.0, unit: String = "", text: String = "") =
        org.json.JSONObject()
            .put("todoId", todoId).put("date", dayKey(date)).put("kind", kind)
            .put("numValue", num).put("unit", unit).put("textValue", text)

    @Test
    fun `candidates - supervision or data record or has records`() {
        val records = listOf(rec("t3", LocalDate.of(2026, 12, 20)))
        val items = CheckinCore.candidates(
            listOf(
                todo("t1", supervision = true),
                todo("t2", dataRecord = true, kind = "count", label = "个数"),
                todo("t3"),
                todo("t4"),
            ),
            records,
        )
        assertEquals(listOf("t1", "t2", "t3"), items.map { it.optString("id") })
    }

    @Test
    fun `recordsOf - filters by todoId and sorts date desc`() {
        val records = listOf(
            rec("a", LocalDate.of(2026, 12, 18)),
            rec("b", LocalDate.of(2026, 12, 19)),
            rec("a", LocalDate.of(2026, 12, 20)),
        )
        val mine = CheckinCore.recordsOf(records, "a")
        assertEquals(2, mine.size)
        assertEquals(
            listOf(LocalDate.of(2026, 12, 20), LocalDate.of(2026, 12, 18)),
            mine.map {
                java.time.Instant.ofEpochMilli(it.optLong("date"))
                    .atZone(java.time.ZoneOffset.ofHours(8)).toLocalDate()
            },
        )
    }

    @Test
    fun `streak - counts consecutive days from newest and stops at gap`() {
        val today = LocalDate.of(2026, 12, 21)
        // 连续 4 天（21/20/19/18）→ 4
        assertEquals(4, CheckinCore.streak(listOf(today, today.minusDays(1), today.minusDays(2), today.minusDays(3)).map { dayKey(it) }))
        // 中间断一天 → 只数断点后的连续段（21/20 断 18 → 2）
        assertEquals(2, CheckinCore.streak(listOf(today, today.minusDays(1), today.minusDays(3)).map { dayKey(it) }))
        // 断在中段 + 后面还有连续段（21,20 | 断 18 | 17,16）→ 只数最新段 = 2
        // （首版缺这条：断点在尾部时「break 与否」同解，植入测不出——2026-12-21 实测）
        assertEquals(
            2,
            CheckinCore.streak(
                listOf(today, today.minusDays(1), today.minusDays(3), today.minusDays(4)).map { dayKey(it) },
            ),
        )
        // 乱序输入（dayKey 倒序排）→ 同样 4
        assertEquals(4, CheckinCore.streak(listOf(today.minusDays(3), today, today.minusDays(1), today.minusDays(2)).map { dayKey(it) }))
        assertEquals(0, CheckinCore.streak(emptyList()))
        assertEquals(1, CheckinCore.streak(listOf(dayKey(today))))
        // 同一天重复记录不虚增
        assertEquals(1, CheckinCore.streak(listOf(dayKey(today), dayKey(today))))
    }

    @Test
    fun `monthMarks - only records inside the month`() {
        val ym = YearMonth.of(2026, 12)
        val records = listOf(
            rec("a", LocalDate.of(2026, 12, 20)),
            rec("a", LocalDate.of(2026, 11, 30)),
            rec("a", LocalDate.of(2027, 1, 1)),
        )
        assertEquals(setOf(LocalDate.of(2026, 12, 20)), CheckinCore.monthMarks(records, ym))
    }

    @Test
    fun `badge - supervision first then data label then fallback`() {
        assertEquals("监督", CheckinCore.badge(todo("x", supervision = true, dataRecord = true, label = "个数")))
        assertEquals("个数", CheckinCore.badge(todo("x", dataRecord = true, label = "个数")))
        assertEquals("distance", CheckinCore.badge(todo("x", dataRecord = true, kind = "distance")))
        assertEquals("打卡", CheckinCore.badge(todo("x")))
    }

    @Test
    fun `detail copy declares read-only honest boundary`() {
        // 只读纪律：面板不许出现打卡写入（upsert checkin_records）——动作在手机端
        val pane = java.nio.file.Files.readString(
            java.nio.file.Path.of("src/main/kotlin/app/ui/plan/CheckinPane.kt"),
        )
        assertTrue("upsert" !in pane, "桌面无回流通道，不许写 checkin_records（写了会被下次同步覆盖）")
        assertTrue("打卡动作在手机端" in pane, "必须写明打卡动作在手机端")
        assertTrue("CheckinLedger" !in pane || "不做" in pane, "完成率判定依赖重复规则引擎，桌面不做")
    }
}
