package io.github.m0use001.planability.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.m0use001.planability.core.AppTime
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * v54（2026-12-03 实例模型重写）：**循环待办跨天流程**的真库验收（用户反复报的那条背单词）。
 *
 * 旧版断言「补账/完成 → 行滚到今天/明天」，那是**单行滚期**模型的语义（一份事实拆多份，
 * 多天打卡反复出 bug 的根）。根治重构后改为**每日实例**模型：模板行 `date` 是系列锚点**永不前进**，
 * 每天是否完成/多少只由那天的流水（doneLog / percentLog）决定，切天互不污染。
 *
 * 这组测试钉死新语义：
 * 1. 完成今天 → 模板行 `date` **不动**（不滚），今天那天 done=true；
 * 2. 明天是**独立的新实例**，未完成、进度默认 0（**不继承**今天设的 100%——即用户原话
 *    「切到昨天填完成率自动填进今天」的根已被切断）；
 * 3. 撤销今天 → 今天那天回到未完成，模板行仍不动。
 *
 * 走真库（Graph），自建自清；只对模拟器跑（日机禁 connected*AndroidTest，见 AGENTS §4）。
 */
@RunWith(AndroidJUnit4::class)
class RepeatingTodoFlowTest {

    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private var todoId = 0L

    private val today get() = AppTime.today()
    private val todayKey get() = AppTime.dayKey(today)
    private val tomorrowKey get() = AppTime.dayKey(today.plusDays(1))

    @Before
    fun setUp() {
        Graph.init(ctx)
    }

    @After
    fun tearDown() {
        runBlocking { if (todoId > 0) runCatching { Graph.plan.purgeTodo(todoId) } }
    }

    /** 建一条「每天」待办，锚点=今天（实例模型下模板 date 就是这个系列起点，不再滚动） */
    private suspend fun createDaily(percent: Int = 30): Todo {
        todoId = Graph.plan.saveTodo(
            Todo(
                title = "背单词（回归测试）",
                date = todayKey,
                repeatType = "daily",
                percentDone = percent,
                supervisionEnabled = true,
                dataRecordEnabled = true,
                dataRecordKind = "text",
                dataRecordLabel = "背了多少"
            )
        )
        return Graph.plan.todoById(todoId)!!
    }

    @Test
    fun completeTodayDoesNotRollTemplateAndTomorrowIsFreshInstance() = runBlocking {
        val t = createDaily(percent = 30)
        // 给今天设 100% 再打卡（percent 习惯：打卡必须带 >0 进度）
        Graph.plan.setPercentDone(t.id, 100, todayKey)
        val todayInstance = Graph.plan.todosOfDay(todayKey).first { it.id == t.id }
        Graph.plan.completeTodo(todayInstance, today)

        val row = Graph.plan.todoById(t.id)!!
        assertEquals("实例模型：模板行锚点不滚，仍是今天", todayKey, row.date)
        assertFalse("重复模板行不会被置 done（完成态只在当天实例上）", row.done)

        val todayView = Graph.plan.todosOfDay(todayKey).first { it.id == t.id }
        assertTrue("今天那天应已完成", todayView.done)
        assertEquals("今天进度=100", 100, todayView.percentDone)

        val tomorrowView = Graph.plan.todosOfDay(tomorrowKey).firstOrNull { it.id == t.id }
        assertNotNull("明天应是独立的新实例（系列继续）", tomorrowView)
        assertFalse("明天的实例未完成", tomorrowView!!.done)
        assertEquals("今天设的 100% 不能带到明天（逐日独立）", 0, tomorrowView.percentDone)
    }

    @Test
    fun completeThenUndoTodayInstance() = runBlocking {
        // percent=-1（不启用百分比）= 纯打卡完成，便于验证 done 翻转
        val t = createDaily(percent = -1)
        val inst = Graph.plan.todosOfDay(todayKey).first { it.id == t.id }
        assertFalse("初始今天的实例未完成", inst.done)

        Graph.plan.completeTodo(inst, today)
        val copy = Graph.plan.todosOfDay(todayKey).first { it.id == t.id }
        assertTrue("完成今天后就地查到已完成", copy.done)
        assertEquals("副本日期=今天", todayKey, copy.date)
        assertEquals("模板行仍不滚", todayKey, Graph.plan.todoById(t.id)!!.date)

        // 撤销：拿今天的已完成实例再 completeTodo 走撤销分支
        Graph.plan.completeTodo(copy, today)
        val undone = Graph.plan.todosOfDay(todayKey).first { it.id == t.id }
        assertFalse("撤销后今天回到未完成", undone.done)
        assertEquals("撤销后模板行仍不滚", todayKey, Graph.plan.todoById(t.id)!!.date)
    }
}
