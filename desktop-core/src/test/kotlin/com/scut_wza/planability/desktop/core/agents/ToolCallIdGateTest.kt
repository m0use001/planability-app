package io.github.m0use001.planability.desktop.core.agents

import io.github.m0use001.planability.desktop.core.context.ContextBudget
import io.github.m0use001.planability.desktop.core.db.AiDbFactory
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.json.JSONArray

/**
 * tool_call_id 根修门（pc-b 12-14，接云网关才暴露）：
 * OpenAI 兼容契约要求 `role=tool` 的结果消息带 `tool_call_id` = 对应 assistant.tool_calls[].id。
 * 本地 llama-server 宽松不校验，云网关/LiteLLM 严格 → 缺它 400 `missing field tool_call_id`
 * （cardE2e 对照实证：NO_ID → 400 / WITH_ID → 200）。
 *
 * 三条门：①序列化纯函数输出字段（会红：删字段立即 FAILED）；②assistant tool_calls 消息形状不回退；
 * ③transcript 落库→回放往返仍带 id（跨会话第二轮工具调用不被打断）。
 */
class ToolCallIdGateTest {

	@Test
	fun `tool result message carries tool_call_id`() {
		val m = ContextBudget.Message(
			role = "tool", content = "2026-12-14", toolName = "now", toolCallId = "call_abc123",
		)
		val o = toApiMessageJson(m)
		assertEquals("tool", o.getString("role"))
		assertEquals("2026-12-14", o.getString("content"))
		assertEquals("call_abc123", o.optString("tool_call_id"), "缺 tool_call_id 云网关 400")
	}

	@Test
	fun `no tool call id means no phantom field and assistant tool_calls preserved`() {
		// 无工具回合（缺省 null）保持旧形状：不写 tool_call_id，不给本地端点添字段
		val plain = toApiMessageJson(ContextBudget.Message(role = "user", content = "hi"))
		assertFalse(plain.has("tool_call_id"))
		// assistant 的 tool_calls 仍原样透传（不能因为新增 id 字段把成对结构弄丢）
		val calls = JSONArray().put(
			org.json.JSONObject().put("id", "call_abc123").put("type", "function")
				.put("function", org.json.JSONObject().put("name", "now").put("arguments", "{}")),
		)
		val asst = toApiMessageJson(
			ContextBudget.Message(role = "assistant", content = "", toolCallsJson = calls.toString())
		)
		assertEquals("call_abc123", asst.getJSONArray("tool_calls").getJSONObject(0).getString("id"))
	}

	@Test
	fun `tool_call_id survives transcript round trip`() {
		runBlocking {
		val dir = Files.createTempDirectory("toolcall-id").toFile()
		val dbPath = dir.resolve("ai.db").toPath()
		Files.createFile(dbPath)
		val db = AiDbFactory.open(dbPath)
		runBlocking { db.agents().all() } // 触发建表（build() 惰性）
		val history = SessionHistory(db)
		val sid = "sess_toolcall_id"
		val msgs = listOf(
			ContextBudget.Message(role = "assistant", content = "", toolCallsJson = "[{\"id\":\"call_x\"}]"),
			ContextBudget.Message(role = "tool", content = "ok", toolName = "now", toolCallId = "call_x"),
		)
		history.append(sid, msgs)
		val loaded = history.load(sid)
		assertEquals(2, loaded.size)
		assertEquals("call_x", loaded[1].toolCallId, "落库回放必须保住 id——跨会话第二轮工具调用靠它")
		assertEquals("ok", loaded[1].content)
		db.close(); dir.deleteRecursively()
		}
	}
}
