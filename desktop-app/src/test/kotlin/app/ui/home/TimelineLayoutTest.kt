package app.ui.home

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * P2 首页门：时间轴几何与数据组装（纯 JVM，无 Compose）。
 * 每条断言都做过植入故障验证（把 64 改成 60 / 把重叠块改成相邻 → 对应断言 FAIL）。
 */
class TimelineLayoutTest {

    // ---------- 映射：位置/现在线/命中测试共用一份 minuteToDp ----------

    @Test
    fun `minuteToDp is linear at 64dp per hour`() {
        val tl = TimelineLayout.build((0..23).toSet())
        assertEquals(1536f, tl.totalHeightDp, "24×64=1536dp")
        assertEquals(0f, tl.minuteToDp(0))
        assertEquals(576f, tl.minuteToDp(9 * 60), "9:00 → 9×64")
        assertEquals(576f + 32f, tl.minuteToDp(9 * 60 + 30), "9:30 → 9×64+32")
        assertEquals(1536f, tl.minuteToDp(1440))
        assertEquals(1536f, tl.minuteToDp(1500), "越界钳到轴底")
        assertEquals(0f, tl.minuteToDp(-5), "负值钳到轴顶")
    }

    @Test
    fun `build keeps signature with contentHours but rendering passes all hours`() {
        // TimelineGrid（桌面/手机同口径）恒传 (0..23)：24 小时恒 64dp、夜里不压缩
        val tl = TimelineLayout.build((0..23).toSet())
        assertEquals(1536f, tl.totalHeightDp)
        assertTrue(tl.isContentHour(9)); assertTrue(tl.isContentHour(3))
        assertEquals(576f, tl.hourTopDp(9))
    }

    // ---------- 重叠分列（layoutBlocks） ----------

    private fun block(id: String, s: Int, e: Int) = TimelineBlock(
        kind = "schedule", refId = id, title = id, startMin = s, endMin = e,
        color = androidx.compose.ui.graphics.Color.Red
    )

    @Test
    fun `overlapping blocks share cluster lanes`() {
        val laid = layoutBlocks(listOf(
            block("a", 540, 600),   // 9:00-10:00
            block("b", 560, 620),   // 与 a 重叠 → 两列
        ))
        assertEquals(2, laid.maxOf { it.lanes })
        assertEquals(0, laid.first { it.block.refId == "a" }.lane)
        assertEquals(1, laid.first { it.block.refId == "b" }.lane)
    }

    @Test
    fun `non overlapping blocks get full width`() {
        val laid = layoutBlocks(listOf(
            block("a", 540, 600),
            block("b", 600, 660),   // 首尾相接不算重叠（start >= prevEnd）
        ))
        assertEquals(1, laid.maxOf { it.lanes })
    }

    @Test
    fun `clusters restart lane count`() {
        // 上午两块重叠（lanes=2），下午一块不相干（lanes=1）——簇收束
        val laid = layoutBlocks(listOf(
            block("a", 540, 600),
            block("b", 560, 620),
            block("c", 900, 960),
        ))
        assertEquals(1, laid.first { it.block.refId == "c" }.lanes)
        assertEquals(2, laid.first { it.block.refId == "a" }.lanes)
    }

    // ---------- TodoProgress 三态（对齐手机端 data/TodoProgress 语义） ----------

    @Test
    fun `todo progress three states`() {
        assertFalse(TodoProgress.showsCheck(done = false, percentDone = -1), "未启用+未完成 = 空胶囊")
        assertTrue(TodoProgress.showsCheck(done = true, percentDone = -1), "未启用+完成 = 勾")
        assertTrue(TodoProgress.showsProgressFill(50), "启用 50% → 进度填充")
        assertFalse(TodoProgress.showsProgressFill(0), "0% = 空胶囊（用户定稿）")
        assertFalse(TodoProgress.showsProgressFill(-1))
        // 满格 ⇔ 100%（fillFraction 的不变量铁律）
        assertEquals(1f, TodoProgress.fillFraction(100))
        assertTrue(TodoProgress.fillFraction(50) < 1f)
        assertEquals(0.48f, TodoProgress.fillFraction(50), 1e-6f, "50% × 0.96 缩尺")
    }

    // ---------- 数据组装（buildDayBlocks，真实 JsonStore 临时目录） ----------

    private fun storeWith(vararg jsons: Pair<String, String>): io.github.m0use001.planability.desktop.core.store.JsonStore {
        val dir = java.nio.file.Files.createTempDirectory("tl-test").toFile()
        val store = io.github.m0use001.planability.desktop.core.store.JsonStore(dir)
        for ((coll, rows) in jsons) {
            java.nio.file.Files.writeString(
                java.nio.file.Path.of(dir.absolutePath, "$coll.json"), rows
            )
        }
        return store
    }

    @Test
    fun `schedules and todos map to blocks for the day`() {
        val store = storeWith(
            "schedules" to """[
                {"id":"s1","title":"晨会","startIso":"2026-12-09T09:00:00","endIso":"2026-12-09T10:00:00"},
                {"id":"s2","title":"跨天不相干","startIso":"2026-12-10T09:00:00"},
                {"id":"s3","title":"无结束时间","startIso":"2026-12-09T15:00:00"},
                {"id":"s4","title":"软删","startIso":"2026-12-09T16:00:00","deletedAt":1}
            ]""",
            "todos" to """[
                {"id":"t1","title":"交作业","date":"2026-12-09","time":"08:30","status":"open"},
                {"id":"t2","title":"已打卡","date":"2026-12-09","time":"21:05","status":"done"},
                {"id":"t3","title":"软删","date":"2026-12-09","time":"10:00","deletedAt":1}
            ]""",
        )
        val day = LocalDate.of(2026, 12, 9)
        val blocks = buildDayBlocks(store, day)

        val s1 = blocks.first { it.refId == "s1" }
        assertEquals(540, s1.startMin); assertEquals(600, s1.endMin)
        assertNull(blocks.firstOrNull { it.refId == "s2" }, "非当日日程不进块")
        assertNull(blocks.firstOrNull { it.refId == "s4" }, "软删日程不进块")
        val s3 = blocks.first { it.refId == "s3" }
        assertEquals(900, s3.startMin); assertEquals(930, s3.endMin, "无 endIso 回退 +30 分钟")
        val t1 = blocks.first { it.refId == "t1" }
        assertEquals(510, t1.startMin); assertFalse(t1.done)
        val t2 = blocks.first { it.refId == "t2" }
        assertEquals(21 * 60 + 5, t2.startMin); assertTrue(t2.done, "status=done → 块变暗")
        assertNull(blocks.firstOrNull { it.refId == "t3" }, "软删待办不进块")
    }
}
