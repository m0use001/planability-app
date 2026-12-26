package io.github.m0use001.planability.desktop.core.agents

import io.github.m0use001.planability.desktop.core.db.AgentEntity

/**
 * AgentManager 的值类型与事件（与 [AgentManager] 分开一个文件，便于阅读与单独演进）。
 * 语义来源：`desktop/src/main/ai/agents/AgentManager.ts` 的 Run / BusMessage / ManagerEvent。
 */
data class Budget(
	val maxTurns: Int = 10,
	val maxMs: Long = 5 * 60 * 1000,
	val maxTokens: Long = 128_000,
)

enum class RunKind { PRIMARY, SUB }

enum class RunStatus { QUEUED, RUNNING, DONE, ERROR }

data class Run(
	val id: String,
	val agentId: String,
	val sessionId: String,
	val parentId: String,
	val depth: Int,
	val kind: RunKind,
	val status: RunStatus,
	val startedAt: Long,
	val endedAt: Long? = null,
	val error: String? = null,
	val result: String? = null,
	val budget: Budget,
	val instruction: String,
	/** 本轮用户显式勾选的条目（@勾连引用，手机端 v8 语义）：进 system，不靠模型检索。 */
	val linked: List<LinkedRef> = emptyList(),
)

enum class BusKind { NOTE, STEER, RESULT, TERMINAL }

data class BusMessage(
	val id: String,
	val fromAgent: String,
	val toAgent: String,
	val sessionId: String,
	val kind: BusKind,
	val body: String,
	val readAt: Long? = null,
	val createdAt: Long,
)

/** 供 UI/IPC 观察的事件（renderer 侧按 type 分支渲染，与 Electron ManagerEvent 同构）。 */
sealed interface AgentEvent {
	data class RunQueued(val run: Run) : AgentEvent
	data class RunStarted(val runId: String, val agentId: String, val sessionId: String) : AgentEvent
	data class RunDone(
		val runId: String,
		val agentId: String,
		val ok: Boolean,
		val ms: Long,
		val result: String?,
		val error: String?,
	) : AgentEvent
	data class Bus(val message: BusMessage) : AgentEvent
	data class QuotaWait(val agentId: String, val running: Int, val limit: Int) : AgentEvent
}

/** 一次 turn 的执行体：生产由模型层 + 工具循环提供，测试注入假实现。 */
fun interface TurnRunner {
	suspend fun run(
		agent: AgentEntity,
		sessionId: String,
		budget: Budget,
		depth: Int,
		instruction: String,
		isAborted: () -> Boolean,
		/** 本轮勾连引用（手机端 v8 @勾连语义）；空列表 = 无勾连。
		 *  注：fun interface 的抽象方法不能带默认值——所有调用点必须显式传。 */
		linked: List<LinkedRef>,
	): String
}
