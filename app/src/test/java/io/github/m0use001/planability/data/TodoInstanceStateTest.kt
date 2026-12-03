package io.github.m0use001.planability.data

import io.github.m0use001.planability.core.AppTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * **实例行模型纯核心的穷举门**（2026-11-30 根治重构 · Stage 0）。
 *
 * 钉住两件新模型必须永久成立的事实，任何视图/写路径改动只要破坏它就变红：
 * 1. 物化：某条规则在区间内**该出现哪些天**（相位/每两周/每月钳小月/例外日/截止），与统一
 *    [Recurrence] 引擎逐日一致——实例行不许"漂相位"，否则历史视图丢天/多天。
 * 2. 完成率：一天的 `Σ contribution / 实例数`，**15% 打卡就只算 15%**（不再被当满）、删同级按
 *    真实分母扣、单条满进度不双计、封顶 1。
 *
 * 与 TodoProgressTest（权重/胶囊几何金标准）、RecurrenceLookbackTest（相位反推）互补，不重复它们。
 */
class TodoInstanceStateTest {

    private fun dc(y: Int, m: Int, d: Int): Long = AppTime.dayKey(LocalDate.of(y, m, d))
    private fun ld(y: Int, m: Int, d: Int): LocalDate = LocalDate.of(y, m, d)

    private fun t(
        title: String,
        date: Long,
        repeatType: String = "none",
        repeatDays: String = "",
        repeatInterval: Int = 0,
        repeatEnd: Long = 0,
        permanent: Boolean = false,
        excludedDates: String = "",
        trashed: Boolean = false,
        createdAt: Long = 0,
    ) = Todo(
        title = title,
        date = date,
        repeatType = repeatType,
        repeatDays = repeatDays,
        repeatInterval = repeatInterval,
        repeatEnd = repeatEnd,
        permanent = permanent,
        excludedDates = excludedDates,
        trashed = trashed,
        createdAt = createdAt,
    )

    // ---------------------------------------------------------------- 物化：相位

    @Test
    fun `非重复只在自身那天出现`() {
        val todo = t("一次性", dc(2026, 11, 15))
        assertEquals(listOf(dc(2026, 11, 15)), TodoInstances.materializeDates(todo, ld(2026, 11, 14), ld(2026, 11, 16)))
        assertTrue(TodoInstances.materializeDates(todo, ld(2026, 11, 16), ld(2026, 11, 18)).isEmpty())
        // 无日期 = 未排期 → 空
        assertTrue(TodoInstances.materializeDates(t("无日期", 0), ld(2026, 11, 1), ld(2026, 11, 30)).isEmpty())
    }

    @Test
    fun `每天模板区间内每天一条`() {
        val todo = t("背单词", dc(2026, 11, 2), repeatType = "daily")
        val got = TodoInstances.materializeDates(todo, ld(2026, 11, 2), ld(2026, 11, 6))
        assertEquals(
            listOf(2026 to 11 to 2, 2026 to 11 to 3, 2026 to 11 to 4, 2026 to 11 to 5, 2026 to 11 to 6)
                .map { dc(it.first.first, it.first.second, it.second) },
            got
        )
    }

    @Test
    fun `历史天也能物化出实例_不只在今天`() {
        // 跨零点/看昨天：昨天那天的实例仍由规则算出（不再靠"行还在不在"）
        val todo = t("daily", dc(2026, 11, 2), repeatType = "daily")
        assertEquals(listOf(dc(2026, 11, 20)), TodoInstances.materializeDates(todo, ld(2026, 11, 20), ld(2026, 11, 20)))
    }

    @Test
    fun `每周只命中指定星期`() {
        // 锚点 2026-11-02 是周一；只选周一
        val todo = t("周一", dc(2026, 11, 2), repeatType = "weekly", repeatDays = "1")
        val got = TodoInstances.materializeDates(todo, ld(2026, 11, 2), ld(2026, 11, 15))
        assertEquals(listOf(dc(2026, 11, 2), dc(2026, 11, 9)), got)
        // 周一三五：11-02 周一、11-04 周三、11-06 周五
        val mwf = t("135", dc(2026, 11, 2), repeatType = "weekly", repeatDays = "1,3,5")
        assertEquals(
            listOf(dc(2026, 11, 2), dc(2026, 11, 4), dc(2026, 11, 6)),
            TodoInstances.materializeDates(mwf, ld(2026, 11, 2), ld(2026, 11, 6))
        )
    }

    @Test
    fun `每两周隔周出现`() {
        val todo = t("biweekly", dc(2026, 11, 2), repeatType = "biweekly", repeatDays = "1")
        val got = TodoInstances.materializeDates(todo, ld(2026, 11, 2), ld(2026, 11, 30))
        assertEquals(listOf(dc(2026, 11, 2), dc(2026, 11, 16), dc(2026, 11, 30)), got)
    }

    @Test
    fun `每N天相位对齐`() {
        val todo = t("interval", dc(2026, 11, 2), repeatType = "interval", repeatInterval = 3)
        val got = TodoInstances.materializeDates(todo, ld(2026, 11, 2), ld(2026, 11, 10))
        assertEquals(listOf(dc(2026, 11, 2), dc(2026, 11, 5), dc(2026, 11, 8)), got)
    }

    @Test
    fun `每月按日号_小月钳到最后一天`() {
        // 锚点 1/31：2 月只有 28 天 → 钳到 2/28，不漂
        val todo = t("monthly", dc(2026, 1, 31), repeatType = "monthly")
        val got = TodoInstances.materializeDates(todo, ld(2026, 1, 1), ld(2026, 3, 31))
        assertTrue("应含 1/31", got.contains(dc(2026, 1, 31)))
        assertTrue("2 月应钳到 28 号", got.contains(dc(2026, 2, 28)))
        assertTrue("应含 3/31", got.contains(dc(2026, 3, 31)))
    }

    @Test
    fun `每月第N个星期X`() {
        // 2026-11 的 第二个周三 = 11-11（4 号是第一个）
        val todo = t("monthlyW", dc(2026, 11, 2), repeatType = "monthlyW:2:3")
        assertEquals(
            listOf(dc(2026, 11, 11)),
            TodoInstances.materializeDates(todo, ld(2026, 11, 1), ld(2026, 11, 30))
        )
    }

    @Test
    fun `例外日被剔除`() {
        val todo = t("daily", dc(2026, 11, 2), repeatType = "daily", excludedDates = dc(2026, 11, 4).toString())
        val got = TodoInstances.materializeDates(todo, ld(2026, 11, 2), ld(2026, 11, 5))
        assertEquals(listOf(dc(2026, 11, 2), dc(2026, 11, 3), dc(2026, 11, 5)), got)
        assertFalse(got.contains(dc(2026, 11, 4)))
    }

    @Test
    fun `截止日之后不再出现`() {
        val todo = t("daily", dc(2026, 11, 2), repeatType = "daily", repeatEnd = dc(2026, 11, 4))
        val got = TodoInstances.materializeDates(todo, ld(2026, 11, 2), ld(2026, 11, 10))
        assertEquals(listOf(dc(2026, 11, 2), dc(2026, 11, 3), dc(2026, 11, 4)), got)
        assertFalse("截止后不许再漏出", got.contains(dc(2026, 11, 5)))
    }

    @Test
    fun `已删除模板不物化`() {
        val todo = t("x", dc(2026, 11, 2), repeatType = "daily", trashed = true)
        assertTrue(TodoInstances.materializeDates(todo, ld(2026, 11, 2), ld(2026, 11, 9)).isEmpty())
    }

    @Test
    fun `物化结果去重且稳定_幂等前提`() {
        val todo = t("135", dc(2026, 11, 2), repeatType = "weekly", repeatDays = "1,3,5")
        val a = TodoInstances.materializeDates(todo, ld(2026, 11, 2), ld(2026, 11, 8))
        val b = TodoInstances.materializeDates(todo, ld(2026, 11, 2), ld(2026, 11, 8))
        assertEquals("同一输入必须同输出（物化走 INSERT OR IGNORE 不堆叠的前提）", a, b)
        assertEquals("不许有重复日", a.size, a.toSet().size)
        assertEquals("必须升序", a.sorted(), a)
    }

    // ---------------------------------------------------------------- 完成率：按真实进度

    @Test
    fun `15%打卡只算15_不再被当满`() {
        // 用户 2026-11-30 报障场景：一条 15% 且已打卡的待办，当天就它一条 → 15%，不是 100%
        val r = TodoInstances.dayRatio(listOf(TodoProgressItem(done = true, percentDone = 15)))
        assertEquals(0.15f, r, 1e-6f)
    }

    @Test
    fun `满进度单条不双计`() {
        // done=true + percent=100 只算 1.0，绝不 2.0
        assertEquals(1f, TodoInstances.dayRatio(listOf(TodoProgressItem(done = true, percentDone = 100))), 1e-6f)
        // 未启用百分比、done 才 1.0
        assertEquals(1f, TodoInstances.dayRatio(listOf(TodoProgressItem(done = true, percentDone = -1))), 1e-6f)
    }

    @Test
    fun `删同级按真实分母扣_不会剩一条就100`() {
        val a = TodoProgressItem(done = true, percentDone = 15)    // 0.15
        val b = TodoProgressItem(done = false, percentDone = 50)   // 0.50
        val c = TodoProgressItem(done = false, percentDone = -1)   // 0.00
        val before = TodoInstances.dayRatio(listOf(a, b, c))
        assertEquals((0.15 + 0.50 + 0.0) / 3.0, before.toDouble(), 1e-6)
        // 删掉 c 后：分母 2，分子 0.65 → 0.325（不是剩下 a 一条就 100%）
        val afterDelC = TodoInstances.dayRatio(listOf(a, b))
        assertEquals((0.15 + 0.50) / 2.0, afterDelC.toDouble(), 1e-6)
        // 把 b 也删掉，只剩 15% 打卡的 a → 0.15（旧模型这里被算成 100%，正是用户报障）
        assertEquals(0.15f, TodoInstances.dayRatio(listOf(a)), 1e-6f)
    }

    @Test
    fun `完成率封顶一`() {
        val r = TodoInstances.dayRatio(listOf(TodoProgressItem(true, -1)), extraDone = 5.0, extraTotal = 2)
        assertEquals(1f, r, 0f)
    }

    @Test
    fun `空天完成率为零`() {
        assertEquals(0f, TodoInstances.dayRatio(emptyList()), 0f)
    }

    @Test
    fun `额外条目折算不绕开权重`() {
        // 一条 50% 实例 + 1 条额外已完成(hourTask) → (0.5+1)/2 = 0.75
        val r = TodoInstances.dayRatio(listOf(TodoProgressItem(false, 50)), extraDone = 1.0, extraTotal = 1)
        assertEquals(0.75f, r, 1e-6f)
    }

    // ---------------------------------------------------------------- 读某天：isActiveOn / resolveDay

    @Test
    fun `重复模板相位命中才active_创建前不算`() {
        val created = dc(2026, 11, 2)
        val daily = t("daily", dc(2026, 11, 2), repeatType = "daily", createdAt = created)
        assertTrue(TodoInstances.isActiveOn(daily, dc(2026, 11, 5)))
        assertFalse(
            "创建日之前不许出现",
            TodoInstances.isActiveOn(daily, dc(2026, 11, 1))
        )
        // 每周一、五：11-04 周三不命中
        val wf = t("wf", dc(2026, 11, 2), repeatType = "weekly", repeatDays = "1,5", createdAt = created)
        assertTrue(TodoInstances.isActiveOn(wf, dc(2026, 11, 2)))
        assertTrue(TodoInstances.isActiveOn(wf, dc(2026, 11, 6)))
        assertFalse(TodoInstances.isActiveOn(wf, dc(2026, 11, 4)))
    }

    @Test
    fun `已滚到未来的模板仍能反推历史命中`() {
        // 旧模型把行滚到未来 11-20；查询过去 11-05 仍应命中（occurrencesSince 相位反推）
        val rolled = t("daily", dc(2026, 11, 20), repeatType = "daily", createdAt = dc(2026, 11, 1))
        assertTrue("滚到未来也要能反推历史命中", TodoInstances.isActiveOn(rolled, dc(2026, 11, 5)))
    }

    @Test
    fun `resolveDay用当天流水覆盖done与percent`() {
        val tmpl = t("背200单词", dc(2026, 11, 2), repeatType = "daily", createdAt = dc(2026, 11, 2))
            .copy(percentDone = 0)
        // 11-05 无当天流水 → 未完成、重复启用百分比默认 0
        val blank = TodoInstances.resolveDay(tmpl, dc(2026, 11, 5), doneAt = 0, percent = null)
        assertFalse(blank.done)
        assertEquals(dc(2026, 11, 5), blank.date)
        assertEquals(0, blank.percentDone)
        // 11-05 当天打卡 + 15% → 完成且 15%（不看模板行值）
        val done = TodoInstances.resolveDay(tmpl, dc(2026, 11, 5), doneAt = 999L, percent = 15)
        assertTrue(done.done)
        assertEquals(15, done.percentDone)
        assertEquals(999L, done.doneAt)
    }

    @Test
    fun `resolveDay非重复保留自身done与percent`() {
        val one = t("一次性", dc(2026, 11, 15)).copy(done = true, doneAt = 777L, percentDone = 100)
        val v = TodoInstances.resolveDay(one, dc(2026, 11, 15), doneAt = 0, percent = null)
        assertTrue("非重复从模板行兜底 done", v.done)
        assertEquals(777L, v.doneAt)
        assertEquals(100, v.percentDone)
    }
}
