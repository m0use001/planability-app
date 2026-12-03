package io.github.m0use001.planability.ai.ptl

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.m0use001.planability.data.Graph
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * v59（2026-11-28 计划整合 P1）端到端断言（模拟器真库）：
 * plan_create/patch/query/archive + revision 乐观锁 + 幂等 + actor 留痕 +
 * 单条通道继承 activePlanId + 上下文 chip——即「AI 安排计划不散、用户改完不用重新解释」的全链。
 */
@RunWith(AndroidJUnit4::class)
class PlanWorkspaceE2ETest {

    private var sessionId = 0L
    private var planId = 0L

    @Before
    fun setUp() {
        Graph.init(InstrumentationRegistry.getInstrumentation().targetContext)
    }

    private suspend fun exec(name: String, args: JSONObject): ToolExecResult =
        ToolExecImpls.execute(sessionId, name, args)

    private suspend fun newPlan(title: String) {
        val s = Graph.chat.createSession(title = "P1_$title")
        sessionId = s.id
        val r = exec("plan_create", JSONObject().put("title", title).put("goal", "端到端验证"))
        assertTrue("plan_create 失败：" + r.payload, r.ok)
        planId = Regex("计划 id=(\\d+)").find(r.payload)!!.groupValues[1].toLong()
        assertEquals("创建后必须绑定到会话", planId, Graph.chat.session(sessionId)!!.activePlanId)
    }

    private fun opsOf(vararg ops: JSONObject): JSONArray = JSONArray().apply { ops.forEach { put(it) } }

    @Test
    fun `plan_patch 批量建待办带监督且留痕`() = runBlocking {
        newPlan("P1批次")
        val r = exec(
            "plan_patch",
            JSONObject().put(
                "ops", opsOf(
                    JSONObject().put("op", "create_todo").put("title", "P1背单词")
                        .put("repeat", "daily").put("supervision", true),
                    JSONObject().put("op", "create_todo").put("title", "P1听力"),
                    JSONObject().put("op", "create_schedule").put("title", "P1晚自习")
                        .put("start", "2026-11-30 19:00")
                )
            )
        )
        assertTrue("plan_patch 失败：" + r.payload, r.ok)
        val todos = Graph.plan.planTodosOf(planId)
        assertEquals("两条待办都应归入本计划", 2, todos.size)
        assertTrue("监督随创建配齐", todos.first { it.title == "P1背单词" }.supervisionEnabled)
        assertEquals("日程也归组", 1, Graph.plan.planSchedulesOf(planId).size)

        val plan = Graph.plan.planById(planId)!!
        assertEquals("3 个 op 各推进 1 格 revision", 4, plan.revision)
        val changes = Graph.plan.planChangesOf(plan.id, 10)
        assertTrue("必须留 AI 变更痕", changes.any { it.actor == "ai" && it.summary.contains("背单词") })

        val q = exec("plan_query", JSONObject())
        assertTrue("plan_query 要带真实 id：" + q.payload, q.payload.contains("编号"))
        assertTrue(q.payload.contains("rev=4"))
    }

    @Test
    fun `plan_patch 同clientKey重试不重复执行`() = runBlocking {
        newPlan("P1幂等")
        val args = JSONObject().put(
            "ops", opsOf(JSONObject().put("op", "create_todo").put("title", "P1只建一次"))
        ).put("client_key", "fixed-key-1")
        val r1 = exec("plan_patch", args)
        assertTrue(r1.ok)
        val r2 = exec("plan_patch", args)
        assertTrue("重试必须命中幂等：" + r2.payload, r2.payload.contains("已应用过"))
        assertEquals("同名待办只应有一条", 1, Graph.plan.planTodosOf(planId).count { it.title == "P1只建一次" })
    }

    @Test
    fun `plan_patch revision冲突拒绝并提示先查`() = runBlocking {
        newPlan("P1冲突")
        exec(
            "plan_patch",
            JSONObject().put("ops", opsOf(JSONObject().put("op", "create_todo").put("title", "P1先进一步")))
        )
        val r = exec(
            "plan_patch",
            JSONObject().put("base_revision", 1)
                .put("ops", opsOf(JSONObject().put("op", "create_todo").put("title", "P1旧版本覆盖")))
        )
        assertFalse("旧 baseRevision 必须拒绝", r.ok)
        assertTrue("报错要指路 plan_query：" + r.payload, r.payload.contains("plan_query"))
        assertEquals("被拒绝的批次不得写入", 0, Graph.plan.planTodosOf(planId).count { it.title == "P1旧版本覆盖" })
    }

    @Test
    fun `批次中一项失败则整批回滚`() = runBlocking {
        newPlan("P1回滚")
        val r = exec(
            "plan_patch",
            JSONObject().put(
                "ops", opsOf(
                    JSONObject().put("op", "create_todo").put("title", "P1先建的"),
                    JSONObject().put("op", "update_todo").put("id", 999999L).put("title", "不存在的id")
                )
            )
        )
        assertFalse("含非法 op 的批次必须失败", r.ok)
        assertTrue("报错要说明已回滚：" + r.payload, r.payload.contains("回滚"))
        assertEquals("整批回滚后不得留下第一个 op 的待办", 0,
            Graph.plan.planTodosOf(planId).count { it.title == "P1先建的" })
    }

    @Test
    fun `UI手动修改留痕actor为user且revision前进`() = runBlocking {
        newPlan("P1留痕")
        exec(
            "plan_patch",
            JSONObject().put("ops", opsOf(JSONObject().put("op", "create_todo").put("title", "P1手动改我")))
        )
        val t = Graph.plan.planTodosOf(planId).first()
        val revBefore = Graph.plan.planById(planId)!!.revision
        // 模拟用户在计划页手动改（非 AI 通道，actor 应默认 user）
        Graph.plan.saveTodo(t.copy(note = "用户在UI里改的"))
        val plan = Graph.plan.planById(planId)!!
        assertTrue("UI 修改也要推进 revision", plan.revision > revBefore)
        val changes = Graph.plan.planChangesOf(planId, 1)
        assertEquals("user", changes.first().actor)
    }

    @Test
    fun `attach把历史散待办归组`() = runBlocking {
        newPlan("P1归组")
        val loose = Graph.plan.saveTodo(io.github.m0use001.planability.data.Todo(title = "P1散落的旧待办"))
        val r = exec(
            "plan_patch",
            JSONObject().put(
                "ops", opsOf(JSONObject().put("op", "attach").put("kind", "todo")
                    .put("ids", JSONArray().put(loose)))
            )
        )
        assertTrue("attach 失败：" + r.payload, r.ok)
        assertEquals("旧待办必须归入计划", planId, Graph.plan.todoById(loose)!!.planId)
        Graph.plan.purgeTodo(loose)
    }

    @Test
    fun `plan_archive只解绑不删任务`() = runBlocking {
        newPlan("P1归档")
        exec(
            "plan_patch",
            JSONObject().put("ops", opsOf(JSONObject().put("op", "create_todo").put("title", "P1归档后保留我")))
        )
        val tid = Graph.plan.planTodosOf(planId).first().id
        val r = exec("plan_archive", JSONObject())
        assertTrue(r.ok)
        assertEquals("计划状态=archived", "archived", Graph.plan.planById(planId)!!.status)
        val t = Graph.plan.todoById(tid)!!
        assertFalse("任务不能被删除", t.trashed)
        assertEquals("任务必须解绑回全局", 0L, t.planId)
        assertEquals("会话要解绑", 0L, Graph.chat.session(sessionId)!!.activePlanId)
        Graph.plan.purgeTodo(tid)
    }

    @Test
    fun `单条todo_create入库自动归入activePlan`() = runBlocking {
        newPlan("P1继承")
        val d = exec("todo_create", JSONObject().put("title", "P1单条继承").put("date", "2026-11-30"))
        assertTrue(d.ok)
        val draftId = Regex("草稿 #(\\d+)").find(d.payload)!!.groupValues[1].toLong()
        val c = exec("pending_commit", JSONObject().put("id", draftId))
        assertTrue(c.ok)
        val tid = Regex("待办 id=(\\d+)").find(c.payload)!!.groupValues[1].toLong()
        assertEquals("单条通道也要归入当前计划", planId, Graph.plan.todoById(tid)!!.planId)
        Graph.plan.purgeTodo(tid)
    }

    @Test
    fun `上下文active_plan chip含revision与user变更`() = runBlocking {
        newPlan("P1上下文")
        exec(
            "plan_patch",
            JSONObject().put("ops", opsOf(JSONObject().put("op", "create_todo").put("title", "P1看这里")))
        )
        val t = Graph.plan.planTodosOf(planId).first()
        Graph.plan.saveTodo(t.copy(note = "用户改"))   // actor=user 的 UI 修改
        val session = Graph.chat.session(sessionId)!!
        val plan = io.github.m0use001.planability.ai.ContextEngine.assemble(sessionId, session)
        val chip = plan.items.firstOrNull { it.type == "active_plan" }
        assertNotNull("上下文缺 active_plan chip", chip)
        assertTrue("chip 必须含计划名", chip!!.content.contains("P1上下文"))
        assertTrue("chip 必须含 revision", chip.content.contains("rev="))
        assertTrue("chip 必须含真实条目 id", chip.content.contains("待办#${t.id}"))
        assertTrue("chip 必须含 user 变更摘要", chip.content.contains("[user]"))
        Graph.plan.purgeTodo(t.id)
    }
}
