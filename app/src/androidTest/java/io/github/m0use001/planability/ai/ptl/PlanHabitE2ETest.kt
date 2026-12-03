package io.github.m0use001.planability.ai.ptl

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.m0use001.planability.data.Graph
import io.github.m0use001.planability.data.Todo
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * v60（2026-11-28 计划整合 P2）端到端：习惯身份跨段合并——
 * 「背单词」碎成 N 段（不同 todoId、各自监督卡）→ merge_habit → 打卡统计跨段聚合
 * （连击/完成率/月历一份账本），历史流水不动。
 */
@RunWith(AndroidJUnit4::class)
class PlanHabitE2ETest {

    @Before
    fun setUp() {
        Graph.init(InstrumentationRegistry.getInstrumentation().targetContext)
    }

    @Test
    fun `merge后三段统计跨段聚合`() = runBlocking {
        // 模拟历史碎片：三段不同 id 的「背单词」，各自打卡了不同日期
        val t1 = Graph.plan.saveTodo(Todo(title = "背单词60个", supervisionEnabled = true, createdAt = 1))
        val t2 = Graph.plan.saveTodo(Todo(title = "背单词70个", supervisionEnabled = true, createdAt = 2))
        val t3 = Graph.plan.saveTodo(Todo(title = "背单词", supervisionEnabled = true, createdAt = 3))
        Graph.plan.backfillCheck(t1, io.github.m0use001.planability.core.AppTime.today().minusDays(3))
        Graph.plan.backfillCheck(t2, io.github.m0use001.planability.core.AppTime.today().minusDays(2))
        Graph.plan.backfillCheck(t3, io.github.m0use001.planability.core.AppTime.today())

        val key = Graph.plan.mergeHabit(listOf(t1, t2, t3))
        assertTrue(key.startsWith("h-"))
        assertEquals("三条都要共享身份", key, Graph.plan.todoById(t1)!!.habitKey)
        assertEquals(key, Graph.plan.todoById(t2)!!.habitKey)
        assertEquals(key, Graph.plan.todoById(t3)!!.habitKey)

        // 合并账本：三段各打一天 → 三个日期都 checked，互不断段
        val ledger = Graph.plan.checkinLedgerForHabit(key)
        val checkedDays = ledger.filter { it.checked }.map { it.date }.toSet()
        assertTrue("合并后 3 天打卡都该在账本里", checkedDays.size >= 3)

        // habitGroups：三条折叠成一组（1 个习惯而不是 3 行）
        val groups = Graph.plan.habitGroups()
        val mine = groups.first { it.habitKey == key }
        assertEquals(3, mine.todos.size)
        assertNotEquals("", mine.title)

        // 合并连击：从合并账本从最新往回数（不直接调独立方法——debug R8 会裁只有测试
        // 引用的方法，走主代码保活的 checkinLedgerForHabit 是项目先例）
        var streak = 0
        for (d in ledger) {
            if (d.checked) streak++
            else if (d.state == io.github.m0use001.planability.data.CheckinDay.PENDING) continue
            else break
        }
        assertTrue("今天打过连击应 ≥1", streak >= 1)

        Graph.plan.purgeTodo(t1); Graph.plan.purgeTodo(t2); Graph.plan.purgeTodo(t3)
    }

    @Test
    fun `AI建监督重复待办自动带habitKey`() = runBlocking {
        val sessionId = 987_654_324L
        val r = ToolExecImpls.execute(
            sessionId, "todo_create",
            JSONObject().put("title", "P2习惯").put("repeat", "daily").put("supervision", true)
        )
        assertTrue("失败：" + r.payload, r.ok)
        val draftId = Regex("草稿 #(\\d+)").find(r.payload)!!.groupValues[1].toLong()
        val c = ToolExecImpls.execute(sessionId, "pending_commit", JSONObject().put("id", draftId))
        assertTrue(c.ok)
        val tid = Regex("待办 id=(\\d+)").find(c.payload)!!.groupValues[1].toLong()
        val t = Graph.plan.todoById(tid)!!
        assertTrue("监督+重复应自动生成习惯身份", t.habitKey.startsWith("h-"))

        // 非监督/非重复不该有身份
        val d2 = ToolExecImpls.execute(sessionId, "todo_create", JSONObject().put("title", "P2一次性"))
        val draft2 = Regex("草稿 #(\\d+)").find(d2.payload)!!.groupValues[1].toLong()
        val c2 = ToolExecImpls.execute(sessionId, "pending_commit", JSONObject().put("id", draft2))
        val tid2 = Regex("待办 id=(\\d+)").find(c2.payload)!!.groupValues[1].toLong()
        assertEquals("", Graph.plan.todoById(tid2)!!.habitKey)

        Graph.plan.purgeTodo(tid); Graph.plan.purgeTodo(tid2)
    }

    @Test
    fun `plan_patch的merge_habit op可用`() = runBlocking {
        val sessionId = 987_654_325L
        val s = Graph.chat.createSession(title = "P2_patch")
        val sid = s.id
        val p = ToolExecImpls.execute(sid, "plan_create", JSONObject().put("title", "P2计划"))
        val planId = Regex("计划 id=(\\d+)").find(p.payload)!!.groupValues[1].toLong()
        val t1 = Graph.plan.saveTodo(Todo(title = "P2听力段1", planId = planId, supervisionEnabled = true))
        val t2 = Graph.plan.saveTodo(Todo(title = "P2听力段2", planId = planId, supervisionEnabled = true))
        val ids = JSONArray().put(t1).put(t2)
        val r = ToolExecImpls.execute(
            sid, "plan_patch",
            JSONObject().put("ops", JSONArray().put(JSONObject().put("op", "merge_habit").put("ids", ids)))
        )
        assertTrue("merge_habit 失败：" + r.payload, r.ok)
        val key1 = Graph.plan.todoById(t1)!!.habitKey
        val key2 = Graph.plan.todoById(t2)!!.habitKey
        assertTrue(key1.startsWith("h-"))
        assertEquals("两段要同 key", key1, key2)

        Graph.plan.purgeTodo(t1); Graph.plan.purgeTodo(t2)
        Graph.plan.archivePlan(planId)
    }
}
