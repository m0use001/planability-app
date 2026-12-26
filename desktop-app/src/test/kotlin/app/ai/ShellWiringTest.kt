package app.ai

import com.sun.net.httpserver.HttpServer
import io.github.m0use001.planability.desktop.core.agents.ToolLoop
import io.github.m0use001.planability.desktop.core.tools.ToolExecutor
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * M1 全链门（会红）。四条：
 * ① 四类工具注册对账 ≥40；② 审批 DENY 挡住写操作（库里不许有）；③ ALLOW_ONCE 写穿落库；
 * ④ 本地推理通道真 HTTP（罐头 SSE → Text/Finished）。
 * 全部用临时目录，不碰真实数据。
 */
class ShellWiringTest {

    private fun tempWiring(): ShellWiring {
        val tmp = createTempDirectory("m1wiring").toFile()
        // 临时库两步造：先 open() 让 Room 走 onCreate 建表，再走 create() 的认领路径。
        // （0 字节空文件直接 adopt 会被 AiDbAdoption 标成已认领 → Room 不再建表 → no such table: agents）
        val dbPath = tmp.resolve("ai.db").toPath()
        java.nio.file.Files.createFile(dbPath)
        runBlocking {
            // build() 是惰性的：必须真跑一个 query 才触发 onCreate 建表（同内核 scratch 的 touch 手法）
            val d = io.github.m0use001.planability.desktop.core.db.AiDbFactory.open(dbPath)
            d.agents().all()
            d.close()
        }
        return runBlocking { ShellWiring.create(dataDir = tmp, aiDbPath = dbPath) }
    }

    @Test
    fun `four tool families register at least 40 executors`() {
        val w = tempWiring()
        val names = w.executor.registeredNames()
        assertTrue(names.size >= 40, "四类工具应 ≥40 个执行体，实际 ${names.size}")
        // 四类各抽一：Core/Life/Extend/Mem
        listOf("now", "focus_query", "note_search", "memory_forget").forEach {
            assertTrue(it in names, "$it 必须已注册")
        }
        // 缺口必须逐名可打（pc-a 覆盖率门同口径）
        val missing = w.executor.missingImpls()
        assertEquals(names.size + missing.size, w.executor.contractNames().size, "注册+缺口=契约总数")
        w.close()
    }

    @Test
    fun `approval deny blocks todo_create write`() {
        val w = tempWiring()
        w.executor.setApprovalHandler { _ -> ToolExecutor.Decision.DENY }
        val r = runBlocking {
            w.executor.execute("todo_create", JSONObject().put("title", "不该存在的一条"))
        }
        assertTrue(r.denied, "DENY 必须返回 denied=true")
        assertEquals(0, w.store.live("todos").size, "DENY 后库里不许有这条待办")
        w.close()
    }

    @Test
    fun `approval allow_once writes through`() {
        val w = tempWiring()
        w.executor.setApprovalHandler { _ -> ToolExecutor.Decision.ALLOW_ONCE }
        val r = runBlocking {
            w.executor.execute("todo_create", JSONObject().put("title", "M1 探针").put("date", "2026-12-09"))
        }
        assertTrue(r.ok, "ALLOW_ONCE 后工具应成功：${r.content}")
        assertEquals(1, w.store.live("todos").size, "落库 1 条")
        w.close()
    }

    @Test
    fun `now tool runs without approval`() {
        val w = tempWiring()
        var asked = false
        w.executor.setApprovalHandler { _ -> asked = true; ToolExecutor.Decision.DENY }
        val r = runBlocking { w.executor.execute("now", JSONObject()) }
        assertTrue(r.ok, "now 是 AUTO 档，不该弹审批：${r.content}")
        assertTrue(!asked, "now 不许触发审批回调")
        w.close()
    }

    @Test
    fun `local inference streams canned sse over real http`() {
        // 罐头 llama-server：一个 OpenAI 兼容 SSE 响应
        val server = HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { ex ->
            val body = buildString {
                append("data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n")
                append("data: {\"choices\":[{\"delta\":{\"content\":\"，桌面\"}}]}\n\n")
                append("data: [DONE]\n\n")
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val port = server.address.port
            val client = LocalInferenceClient("http://127.0.0.1:$port/v1")
            val events = mutableListOf<Any>()
            runBlocking {
                client.stream(JSONObject().put("model", "local")).collect { events += it }
            }
            val text = events.filterIsInstance<io.github.m0use001.planability.desktop.core.model.StreamEvent.Text>()
                .joinToString("") { it.value }
            assertEquals("你好，桌面", text, "罐头 SSE 正文应被 SseParser 原样拼出")
            assertTrue(events.last() is io.github.m0use001.planability.desktop.core.model.StreamEvent.Finished,
                "[DONE] 后必须 Finished")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `turn events bridge emits into shared flow`() {
        val w = tempWiring()
        assertNotNull(w.turnEvents, "turnEvents 桥必须就位")
        // AgentManager 就位（asTurnRunner 适配过 ToolLoop）
        assertEquals("ag_desktop", ShellWiring.DEFAULT_AGENT_ID)
        w.close()
    }

    // ---------- M1 端到端门：假 provider 驱动 loop（真模型能力另测，链路靠这条钉死） ----------

    /** 两轮假模型：第 1 轮吐 todo_create 工具调用，第 2 轮吐最终文本。 */
    private class FakeToolProvider : io.github.m0use001.planability.desktop.core.model.DualSlotProvider(
        main = io.github.m0use001.planability.desktop.core.model.SlotConfig(url = "http://fake", model = "fake"),
    ) {
        var round = 0
        override fun streamMain(body: JSONObject): kotlinx.coroutines.flow.Flow<io.github.m0use001.planability.desktop.core.model.StreamEvent> =
            kotlinx.coroutines.flow.flow {
                round++
                if (round == 1) {
                    emit(io.github.m0use001.planability.desktop.core.model.StreamEvent.Tools(listOf(
                        io.github.m0use001.planability.desktop.core.model.ToolCall(
                            id = "call_1", name = "todo_create",
                            arguments = """{"title":"假模型写入的一条","date":"2026-12-09"}""",
                        ))))
                    emit(io.github.m0use001.planability.desktop.core.model.StreamEvent.Finished("tool_calls"))
                } else {
                    emit(io.github.m0use001.planability.desktop.core.model.StreamEvent.Text("已创建。"))
                    emit(io.github.m0use001.planability.desktop.core.model.StreamEvent.Finished("stop"))
                }
            }
    }

    @Test
    fun `end to end turns tools through approval into store`() {
        val tmp = createTempDirectory("m1e2e").toFile()
        val dbPath = tmp.resolve("ai.db").toPath()
        java.nio.file.Files.createFile(dbPath)
        runBlocking {
            val d = io.github.m0use001.planability.desktop.core.db.AiDbFactory.open(dbPath)
            d.agents().all()
            d.close()
        }
        val store = io.github.m0use001.planability.desktop.core.store.JsonStore(tmp)
        val ex = ToolExecutor(store, io.github.m0use001.planability.desktop.core.tools.ApprovalPolicy("confirm"))
        io.github.m0use001.planability.desktop.core.tools.CoreTools(store).registerAll(ex)
        var asked = 0
        ex.setApprovalHandler { _ -> asked++; ToolExecutor.Decision.ALLOW_ONCE }

        val provider = FakeToolProvider()
        val loop = ToolLoop(provider, ex)
        val agent = runBlocking {
            val db = io.github.m0use001.planability.desktop.core.db.AiDbFactory.openAdopted(dbPath)
            val dao = db.agents()
            val a = dao.byId("ag_desktop") ?: io.github.m0use001.planability.desktop.core.db.AgentEntity(
                id = "ag_desktop", name = "桌面助手", createdAt = 1, updatedAt = 1).also { dao.upsert(it) }
            db.close()
            a
        }

        val events = mutableListOf<ToolLoop.TurnEvent>()
        runBlocking { loop.run(agent, "sess_e2e", "帮我记一条待办").collect { events += it } }

        assertTrue(events.any { it is ToolLoop.TurnEvent.ToolStarted && it.name == "todo_create" },
            "假模型吐的工具调用必须进入执行：$events")
        assertTrue(events.any { it is ToolLoop.TurnEvent.ToolFinished && it.name == "todo_create" && it.ok },
            "工具必须执行成功：$events")
        assertEquals(1, asked, "CONFIRM 档写工具必须弹一次审批")
        assertEquals(1, store.live("todos").size, "审批放行后必须落库 1 条")
        val done = events.filterIsInstance<ToolLoop.TurnEvent.Done>().lastOrNull()
        assertNotNull(done, "回合必须收尾")
        assertTrue(done.finalText.contains("已创建"), "最终文本应来自第 2 轮：${done.finalText}")
        assertEquals(2, provider.round, "两轮模型调用（工具轮+收尾轮）")
        tmp.deleteRecursively()
    }
}
