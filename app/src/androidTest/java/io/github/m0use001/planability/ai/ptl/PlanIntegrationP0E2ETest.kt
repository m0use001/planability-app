package io.github.m0use001.planability.ai.ptl

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.m0use001.planability.data.Graph
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 2026-11-28 计划整合 P0 的**端到端**断言（instrumented，模拟器真库）：
 *
 * 1. 正式表查重：todo_create 第二次同日同名 → 不再插新 id，回执指回已有待办；
 * 2. 入库回写真实 id：pending_commit 后草稿带 importedEntityId/Type，回执含「待办 id=N」；
 * 3. 监督随创建配齐：supervision=true + record=true 入库后监督与数据记录同开，
 *    checkin_add 不再报「未开数据记录」；
 * 4. 会话上下文：本会话已入库项以真实 id 进 session_plan chip。
 *
 * 走真库自建自清，不碰既有数据。
 */
@RunWith(AndroidJUnit4::class)
class PlanIntegrationP0E2ETest {

    private val sessionId = 987_654_322L
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun setUp() {
        Graph.init(ctx)
    }

    private suspend fun exec(name: String, args: JSONObject): ToolExecResult =
        ToolExecImpls.execute(sessionId, name, args)

    @Test
    fun `正式表查重 第二次同名不再插新id`() = runBlocking {
        // 第一轮：建草稿 → 入库（产生正式待办）
        val d1 = exec("todo_create", JSONObject().put("title", "测_P0查重").put("date", "2026-11-28"))
        assertTrue("第一轮建草稿失败：" + d1.payload, d1.ok)
        val draftId = Regex("草稿 #(\\d+)").find(d1.payload)!!.groupValues[1].toLong()
        val c1 = exec("pending_commit", JSONObject().put("id", draftId))
        assertTrue("入库失败：" + c1.payload, c1.ok)
        val tid1 = Regex("待办 id=(\\d+)").find(c1.payload)!!.groupValues[1].toLong()

        // 第二轮：完全同名同日再建 → 应被正式表查重拦下，且回执带真实 id
        val d2 = exec("todo_create", JSONObject().put("title", "测_P0查重").put("date", "2026-11-28"))
        assertTrue(d2.ok)
        assertTrue("回执必须指回已有待办：" + d2.payload, d2.payload.contains("已有"))
        assertTrue("回执必须带真实 id：" + d2.payload, d2.payload.contains("id=$tid1"))
        assertFalse("不该再产草稿：" + d2.payload, d2.payload.contains("草稿 #"))
        assertEquals("同名正式待办仍只有一条", 1,
            Graph.plan.activeTodos().count { it.title == "测_P0查重" })

        Graph.plan.purgeTodo(tid1)
    }

    @Test
    fun `入库回写真实id且回执可寻址`() = runBlocking {
        val d = exec(
            "todo_create",
            JSONObject().put("title", "测_P0回写").put("date", "2026-11-28")
                .put("supervision", true).put("record", true).put("record_kind", "count")
                .put("record_unit", "个")
        )
        assertTrue("建草稿失败：" + d.payload, d.ok)
        val draftId = Regex("草稿 #(\\d+)").find(d.payload)!!.groupValues[1].toLong()

        val c = exec("pending_commit", JSONObject().put("id", draftId))
        assertTrue("入库失败：" + c.payload, c.ok)
        val tid = Regex("待办 id=(\\d+)").find(c.payload)!!.groupValues[1].toLong()

        // 草稿回写：imported 状态 + 真实 id/类型
        val item = Graph.db.pendingItemDao().byId(draftId)!!
        assertEquals("imported", item.status)
        assertEquals(tid, item.importedEntityId)
        assertEquals("todo", item.importedEntityType)

        // 监督+记录随创建配齐
        val t = Graph.plan.todoById(tid)!!
        assertTrue(t.supervisionEnabled)
        assertTrue("record=true 应开数据记录", t.dataRecordEnabled)
        assertEquals("count", t.dataRecordKind)
        assertEquals("个", t.dataRecordUnit)

        // 数据记录通道立即可用（此前 AI 建完还得用户手动开）
        val ck = exec("checkin_add", JSONObject().put("todo_id", tid).put("value", 60))
        assertTrue("开了记录后 checkin_add 应成功：" + ck.payload, ck.ok)

        // 撤销入库 → 草稿回 pending 且回写列清零（undo 栈：最后一条是 checkin_add，先删打卡）
        ToolExecutor.undoLast(sessionId)
        ToolExecutor.undoLast(sessionId)
        val item2 = Graph.db.pendingItemDao().byId(draftId)!!
        assertEquals("撤销后草稿应回 pending", "pending", item2.status)
        assertEquals("撤销后回写列必须清零", 0L, item2.importedEntityId)
        assertEquals("", item2.importedEntityType)

        val t2 = Graph.plan.todoById(tid)
        if (t2 != null && !t2.trashed) Graph.plan.purgeTodo(tid)
    }

    @Test
    fun `本会话已入库项进上下文chip带真实id`() = runBlocking {
        val d = exec("todo_create", JSONObject().put("title", "测_P0上下文").put("date", "2026-11-29"))
        val draftId = Regex("草稿 #(\\d+)").find(d.payload)!!.groupValues[1].toLong()
        val c = exec("pending_commit", JSONObject().put("id", draftId))
        val tid = Regex("待办 id=(\\d+)").find(c.payload)!!.groupValues[1].toLong()

        // assemble 只读 session 的开关字段；这里不依赖库里真有这条会话，直接构造
        val session = io.github.m0use001.planability.data.ChatSession(id = sessionId)
        val plan = io.github.m0use001.planability.ai.ContextEngine.assemble(sessionId, session)
        val chip = plan.items.firstOrNull { it.type == "session_plan" }
        assertNotNull("上下文缺 session_plan chip", chip)
        assertTrue("chip 必须含真实 id：" + chip!!.content, chip.content.contains("待办 id=$tid"))
        assertTrue(chip.content.contains("测_P0上下文"))

        Graph.plan.purgeTodo(tid)
    }

    @Test
    fun `record 未开监督时 create 现在就拦而不是入库后失败`() = runBlocking {
        val r = exec(
            "todo_create",
            JSONObject().put("title", "测_P0监督拦").put("date", "2026-11-28").put("record", true)
        )
        assertFalse("record=true 缺 supervision 必须显式失败", r.ok)
        assertTrue("报错要指出要 supervision：" + r.payload, r.payload.contains("supervision"))
    }
}
