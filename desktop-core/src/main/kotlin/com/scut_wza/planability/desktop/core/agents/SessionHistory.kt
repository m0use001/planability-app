package io.github.m0use001.planability.desktop.core.agents

import io.github.m0use001.planability.desktop.core.context.ContextBudget
import io.github.m0use001.planability.desktop.core.db.AiDatabase
import io.github.m0use001.planability.desktop.core.db.MessageEntity
import org.json.JSONArray
import org.json.JSONObject

/**
 * 会话 transcript 真源 + 检查点/回滚（P2.5，Electron `agent.ts` history + `guards.ts` CheckpointStack 的 Kotlin 版）。
 *
 * 为什么必须先有它：桌面 ToolLoop 每轮 `run` 的 history 从零开始（只带当前指令），
 * 模型看不见之前的轮次；Electron 侧 checkpoint 快照的正是「会话 history」，
 * 没有会话 transcript，rewind 就只是删 UI 行。
 *
 - **transcript**：`messages` 表（sessionId + seq 有序），parts JSON 装 content/toolName/toolCalls；
   ToolLoop 每轮开头 load、结束时 append（只 append 本轮新增，失败轮只落「完整前缀」防孤儿 tool_calls）。
 - **checkpoint**：内存栈，上限 10 个，超出静默挤掉最早（与 Electron 同语义；模型侧挤掉由工具回报，本类只管栈）。
   push 快照 = 当时 transcript 全量；rewindTo = 恢复 ≤ seq 的**最新**一个并把栈截到它，
   回滚后 transcript 之后的轮次**不可恢复**（Electron 同款语义，danger 级）。
 */
class SessionHistory(private val db: AiDatabase) {

	companion object {
		const val LIMIT = 10

		/** parts JSON 编解码（content/toolName/toolCallId/toolCalls 四件）。 */
		private fun encode(m: ContextBudget.Message): String = JSONObject()
			.put("content", m.content)
			.put("toolName", m.toolName ?: "")
			.put("toolCallId", m.toolCallId ?: "")
			.put("toolCalls", m.toolCallsJson ?: "")
			.toString()

		private fun decode(role: String, parts: String): ContextBudget.Message {
			val o = runCatching { JSONObject(parts) }.getOrNull() ?: JSONObject()
			return ContextBudget.Message(
				role = role,
				content = o.optString("content"),
				toolName = o.optString("toolName").ifBlank { null },
				toolCallId = o.optString("toolCallId").ifBlank { null },
				toolCallsJson = o.optString("toolCalls").ifBlank { null },
			)
		}

		/**
		 * 只保留「完整前缀」：结尾若挂着 assistant(tool_calls) 却没有工具结果跟随，
		 * 回放时服务端会 400（pc-a 实锤：`tool_call_id is not set`）——截断到最后的成对点。
		 */
		fun completePrefix(msgs: List<ContextBudget.Message>): List<ContextBudget.Message> {
			var end = msgs.size
			while (end > 0 && msgs[end - 1].role == "assistant" && msgs[end - 1].toolCallsJson != null) end--
			return msgs.take(end)
		}
	}

	data class CheckpointInfo(val seq: Int, val label: String, val at: Long, val turns: Int)
	data class RewindResult(val seq: Int, val label: String, val at: Long, val turns: Int, val lostTurns: Int)

	// ---------- transcript ----------

	suspend fun load(sessionId: String): List<ContextBudget.Message> =
		db.messages().ofSession(sessionId).map { decode(it.role, it.parts) }

	/** 追加本轮新增消息（调用方先 [completePrefix]，这里不再过滤——测试要看原样）。 */
	suspend fun append(sessionId: String, msgs: List<ContextBudget.Message>) {
		if (msgs.isEmpty()) return
		val dao = db.messages()
		var seq = dao.maxSeq(sessionId) + 1
		val now = System.currentTimeMillis()
		msgs.forEachIndexed { i, m ->
			dao.insert(
				MessageEntity(
					id = "m_${sessionId}_${now}_$i",
					sessionId = sessionId,
					seq = seq++,
					role = m.role,
					parts = encode(m),
					createdAt = now,
				)
			)
		}
	}

	/** 幂等回填（旧会话从账本导入用）：transcript 非空就不动。 */
	suspend fun seedIfEmpty(sessionId: String, msgs: List<ContextBudget.Message>) {
		if (msgs.isEmpty() || db.messages().maxSeq(sessionId) >= 0) return
		append(sessionId, msgs)
	}

	// ---------- 检查点 ----------

	private val stacks = HashMap<String, MutableList<Pair<CheckpointInfo, List<ContextBudget.Message>>>>()

	private fun stackOf(sessionId: String) = stacks.getOrPut(sessionId) { mutableListOf() }

	suspend fun pushCheckpoint(sessionId: String, label: String): CheckpointInfo {
		val snapshot = load(sessionId)
		val stack = stackOf(sessionId)
		val seq = (stack.maxOfOrNull { it.first.seq } ?: -1) + 1
		val info = CheckpointInfo(seq, label, System.currentTimeMillis(), snapshot.size)
		stack.add(info to snapshot)
		if (stack.size > LIMIT) stack.removeAt(0)
		return info
	}

	fun checkpoints(sessionId: String): List<CheckpointInfo> = stackOf(sessionId).map { it.first }

	/** 回滚到 ≤ seq 的最新检查点；transcript 被整体替换并落库，栈截到该点。没有命中返回 null。 */
	suspend fun rewindTo(sessionId: String, seq: Int): RewindResult? {
		val stack = stackOf(sessionId)
		val target = stack.lastOrNull { it.first.seq <= seq } ?: return null
		val (info, snapshot) = target
		val liveTurns = (db.messages().maxSeq(sessionId) + 1).toInt()
		// 整表替换：删旧插新（messages 表没有 delete-by-session 的 DAO 方法，逐条删走 insert REPLACE 不行——直接清栈重放）
		db.messages().deleteBySession(sessionId)
		append(sessionId, snapshot)
		// 栈截到目标点（它之后的检查点引用的是被丢弃的未来，没有存在意义）
		val idx = stack.indexOfFirst { it.first.seq == info.seq }
		if (idx >= 0) stacks[sessionId] = stack.subList(0, idx + 1).toMutableList()
		return RewindResult(info.seq, info.label, info.at, info.turns, lostTurns = (liveTurns - info.turns).coerceAtLeast(0))
	}
}
