package io.github.m0use001.planability.desktop.core.agents

import io.github.m0use001.planability.desktop.core.context.ContextBudget
import io.github.m0use001.planability.desktop.core.db.AiDbFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * P2.5 会话记忆 + 检查点/回滚门（全部会红）：
 * - transcript 往返（含 tool_calls/tool 名）逐条可还原；
 * - completePrefix 截掉孤儿 assistant(tool_calls)（回放 400 的根，pc-a 实锤）；
 * - 检查点上限 10 静默挤掉最早（Electron CheckpointStack 同语义）；
 * - rewindTo 取 ≤seq 的最新、整段替换 transcript、栈截到该点、回报丢了几条；
 * - seedIfEmpty 幂等（旧会话回填不能叠两份）。
 */
class SessionHistoryTest {

	private fun newHistory(): SessionHistory =
		SessionHistory(AiDbFactory.open(java.nio.file.Files.createTempDirectory("seshist").resolve("ai.db")))

	private val S = "s_test"

	@Test
	fun `transcript roundtrips with tool calls`() = runBlocking {
		val h = newHistory()
		h.append(
			S, listOf(
				ContextBudget.Message(role = "user", content = "帮我记一条待办"),
				ContextBudget.Message(
					role = "assistant", content = "好的",
					toolCallsJson = """[{"id":"call_1","type":"function","function":{"name":"todo_create","arguments":"{\"title\":\"验收\"}"}}]""",
				),
				ContextBudget.Message(role = "tool", content = "ok 已创建", toolName = "todo_create"),
			)
		)
		val loaded = h.load(S)
		assertEquals(3, loaded.size)
		assertEquals("user", loaded[0].role)
		assertEquals("好的", loaded[1].content)
		assertTrue(loaded[1].toolCallsJson!!.contains("todo_create"), "tool_calls 必须原样回放：${loaded[1].toolCallsJson}")
		assertEquals("todo_create", loaded[2].toolName)
		assertEquals("ok 已创建", loaded[2].content)
	}

	@Test
	fun `complete prefix drops orphan assistant tool_calls`() {
		val msgs = listOf(
			ContextBudget.Message(role = "user", content = "问"),
			ContextBudget.Message(role = "assistant", content = "", toolCallsJson = """[{}]"""),
			ContextBudget.Message(role = "tool", content = "结果"),
			ContextBudget.Message(role = "assistant", content = "", toolCallsJson = """[{}]"""), // 被中止，孤儿
		)
		val kept = SessionHistory.completePrefix(msgs)
		assertEquals(3, kept.size, "结尾的孤儿 assistant(tool_calls) 必须截掉，否则下轮回放 400")
	}

	@Test
	fun `checkpoint evicts oldest beyond limit`() = runBlocking {
		val h = newHistory()
		h.append(S, listOf(ContextBudget.Message(role = "user", content = "第一句")))
		repeat(SessionHistory.LIMIT + 2) { i -> h.pushCheckpoint(S, "cp$i") }
		val list = h.checkpoints(S)
		assertEquals(SessionHistory.LIMIT, list.size, "超过上限必须挤掉最早的")
		assertEquals(2, list.first().seq, "最早两个（#0/#1）应被挤掉，栈底是 #2")
		assertEquals(SessionHistory.LIMIT + 1, list.last().seq)
	}

	@Test
	fun `rewind restores transcript and truncates stack`() = runBlocking {
		val h = newHistory()
		h.append(S, listOf(ContextBudget.Message(role = "user", content = "第一轮")))
		val cp = h.pushCheckpoint(S, "安全点")
		h.append(S, listOf(ContextBudget.Message(role = "user", content = "第二轮"), ContextBudget.Message(role = "assistant", content = "答")))
		assertEquals(3, h.load(S).size)

		val r = h.rewindTo(S, cp.seq)!!
		assertEquals(cp.seq, r.seq)
		assertEquals(1, r.turns)
		assertEquals(2, r.lostTurns, "检查点之后的两条要如实回报丢弃数")
		assertEquals(1, h.load(S).size, "transcript 必须恢复到检查点快照")
		assertEquals("第一轮", h.load(S).first().content)
		// 栈截到目标点：之后的检查点引用被丢弃的未来，不能再回滚
		h.pushCheckpoint(S, "回滚后新点")
		assertTrue(h.checkpoints(S).all { it.seq <= cp.seq + 1 }, "栈必须截到目标点+新打的点")
		// 没有任何检查点的会话：回滚返回 null（不是异常）
		assertNull(h.rewindTo("s_empty", 0), "空栈回滚必须是 null")
	}

	@Test
	fun `seed if empty is idempotent`() = runBlocking {
		val h = newHistory()
		val seed = listOf(ContextBudget.Message(role = "user", content = "旧会话历史"))
		h.seedIfEmpty(S, seed)
		h.seedIfEmpty(S, seed)
		assertEquals(1, h.load(S).size, "第二次回填必须被幂等挡住，不能叠两份")
		// 已有 transcript 的会话完全不回填
		h.append(S, listOf(ContextBudget.Message(role = "user", content = "新的一句")))
		h.seedIfEmpty(S, seed)
		assertEquals(2, h.load(S).size)
	}
}
