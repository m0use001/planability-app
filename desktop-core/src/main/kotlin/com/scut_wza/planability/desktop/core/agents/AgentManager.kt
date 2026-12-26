package io.github.m0use001.planability.desktop.core.agents

import io.github.m0use001.planability.desktop.core.db.AgentEntity
import io.github.m0use001.planability.desktop.core.db.AgentMessageEntity
import io.github.m0use001.planability.desktop.core.db.AiDatabase
import io.github.m0use001.planability.desktop.core.db.SessionEntity
import io.github.m0use001.planability.desktop.core.db.UsageEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 多代理内核（Kotlin 版，语义移植 `desktop/src/main/ai/agents/AgentManager.ts`）。
 *
 * 职责边界（与 Electron 版一致）：**只管调度与身份，不管工具循环**。一次 turn 里
 * 「模型怎么跑、工具怎么调」由注入的 [TurnRunner] 决定。
 *
 * 不变量：
 * - **并发上限**（默认 4）：超出的 run 排队，不报错；
 * - **派生深度上限 3**：子代理派生超深度直接拒绝（循环防护）；
 * - **预算墙钟**：`maxMs` 由 `isAborted()` 轮询触发；
 * - **会话徽标**：running/idle/error，更新失败不能把在跑的 run 弄崩。
 *
 * 全部数据库访问经 DAO 的绑定参数方法；本类不含任何动态 SQL 文本。
 */
class AgentManager(
	private val db: AiDatabase,
	private val concurrency: Int = 4,
	private val baseBudget: Budget = Budget(),
	private val turnRunner: TurnRunner,
	private val clock: () -> Long = { System.currentTimeMillis() },
) {
	companion object {
		const val MAX_DEPTH = 3
		private const val RUN_ID_PREFIX = "run_"
		private const val AGENT_ID_PREFIX = "ag_"
		private const val BUS_ID_PREFIX = "am_"
	}

	private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
	private val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 512)
	val observe: Flow<AgentEvent> get() = events

	private val lock = Any()
	private val runs = LinkedHashMap<String, Run>()
	private val queue = ArrayDeque<String>()
	private var seq = 0

	private fun emit(e: AgentEvent) {
		events.tryEmit(e)
	}

	// ---------------- agents ----------------

	suspend fun listAgents(): List<AgentEntity> = db.agents().all()

	suspend fun getAgent(id: String): AgentEntity? = db.agents().byId(id)

	/** 新增/更新代理。工具白名单与记忆域以 JSON 数组存（与 Electron 列格式一致）。 */
	suspend fun upsertAgent(
		id: String?,
		name: String,
		color: String = "#4C8DFF",
		systemPrompt: String = "",
		tools: List<String> = emptyList(),
		memoryScope: List<String> = emptyList(),
		permMode: String = "auto",
		maxTurns: Int = 10,
	): AgentEntity {
		val now = clock()
		val prev = id?.let { db.agents().byId(it) }
		val rec = AgentEntity(
			id = id ?: (AGENT_ID_PREFIX + UUID.randomUUID().toString().take(8)),
			name = name,
			color = color,
			systemPrompt = systemPrompt,
			tools = JSONArray(tools).toString(),
			memoryScope = JSONArray(memoryScope).toString(),
			permMode = normalizePerm(permMode),
			maxTurns = maxTurns,
			builtin = prev?.builtin ?: 0,
			createdAt = prev?.createdAt ?: now,
			updatedAt = now,
		)
		db.agents().upsert(rec)
		return rec
	}

	/** 非法档位一律落到 confirm（窄化入口：坏值不许进库列）。 */
	private fun normalizePerm(v: String): String {
		val allowed = listOf("ro", "confirm", "auto", "full")
		return if (allowed.contains(v)) v else "confirm"
	}

	// ---------------- sessions ----------------

	suspend fun ensureSession(
		id: String,
		title: String = "新对话",
		agentId: String = "",
		parentId: String = "",
	) {
		val now = clock()
		val parentDepth = if (parentId.isEmpty()) 0 else (db.sessions().byId(parentId)?.depth ?: 0) + 1
		val prev = db.sessions().byId(id)
		db.sessions().upsert(
			SessionEntity(
				id = id,
				title = title,
				agentId = agentId,
				parentId = parentId,
				depth = parentDepth,
				status = prev?.status ?: "idle",
				pinned = prev?.pinned ?: 0,
				createdAt = prev?.createdAt ?: now,
				updatedAt = now,
			)
		)
	}

	/** 会话徽标状态：best-effort（数据库关闭时不能让在跑的 run 崩）。 */
	private suspend fun setSessionStatus(id: String, status: String) {
		runCatching {
			val cur = db.sessions().byId(id)
			if (cur != null) db.sessions().upsert(cur.copy(status = status, updatedAt = clock()))
		}
	}

	// ---------------- usage ----------------

	suspend fun recordUsage(agentId: String, sessionId: String, tokensIn: Long, tokensOut: Long, cost: Double) {
		db.usage().insert(
			UsageEntity(
				agentId = agentId,
				sessionId = sessionId,
				tokensIn = tokensIn,
				tokensOut = tokensOut,
				cost = cost,
				at = clock(),
			)
		)
	}

	// ---------------- SendMessage bus ----------------

	suspend fun post(
		fromAgent: String,
		toAgent: String,
		body: String,
		kind: BusKind = BusKind.NOTE,
		sessionId: String = "",
	): BusMessage {
		val msg = BusMessage(
			id = BUS_ID_PREFIX + UUID.randomUUID().toString().take(12),
			fromAgent = fromAgent,
			toAgent = toAgent,
			sessionId = sessionId,
			kind = kind,
			body = body,
			createdAt = clock(),
		)
		db.agentMessages().insert(
			AgentMessageEntity(
				id = msg.id,
				fromAgent = msg.fromAgent,
				toAgent = msg.toAgent,
				sessionId = msg.sessionId,
				kind = msg.kind.name.lowercase(),
				body = msg.body,
				readAt = null,
				createdAt = msg.createdAt,
			)
		)
		emit(AgentEvent.Bus(msg))
		return msg
	}

	suspend fun inbox(toAgent: String): List<BusMessage> =
		db.agentMessages().inbox(toAgent).map { row ->
			BusMessage(
				id = row.id,
				fromAgent = row.fromAgent,
				toAgent = row.toAgent,
				sessionId = row.sessionId,
				kind = BusKind.entries.firstOrNull { k -> k.name.lowercase() == row.kind } ?: BusKind.NOTE,
				body = row.body,
				readAt = row.readAt,
				createdAt = row.createdAt,
			)
		}

	suspend fun markRead(toAgent: String): Int = db.agentMessages().markRead(toAgent, clock())

	// ---------------- runs ----------------

	fun activeRuns(): List<Run> = synchronized(lock) {
		runs.values.filter { it.status == RunStatus.RUNNING || it.status == RunStatus.QUEUED }
	}

	fun runningCount(): Int = synchronized(lock) { runs.values.count { it.status == RunStatus.RUNNING } }

	fun getRun(id: String): Run? = synchronized(lock) { runs[id] }

	fun queueDepth(): Int = synchronized(lock) { queue.size }


	/** 提交主代理一轮（槽满则排队，不报错）。 */
	fun submitPrimary(
		agentId: String,
		sessionId: String,
		instruction: String,
		/** 本轮勾连引用（@勾选条目，手机端 v8 语义）；空 = 无勾连。 */
		linked: List<LinkedRef> = emptyList(),
	): Run =
		enqueue(agentId, sessionId, instruction, RunKind.PRIMARY, "", 0, linked)

	/** 派生子代理（深度上限循环防护）。 */
	fun submitSub(agentId: String, sessionId: String, parentId: String, parentDepth: Int, instruction: String): Run {
		val depth = parentDepth + 1
		if (depth > MAX_DEPTH) {
			val rejected = Run(
				id = nextRunId(),
				agentId = agentId,
				sessionId = sessionId,
				parentId = parentId,
				depth = depth,
				kind = RunKind.SUB,
				status = RunStatus.ERROR,
				startedAt = clock(),
				endedAt = clock(),
				error = "派生子代理超过最大深度 " + MAX_DEPTH.toString() + "，已拒绝",
				budget = baseBudget.copy(maxTurns = 1),
				instruction = instruction,
			)
			synchronized(lock) { runs[rejected.id] = rejected }
			return rejected
		}
		return enqueue(agentId, sessionId, instruction, RunKind.SUB, parentId, depth)
	}

	private fun nextRunId(): String = synchronized(lock) {
		seq += 1
		RUN_ID_PREFIX + seq.toString()
	}

	private fun enqueue(
		agentId: String,
		sessionId: String,
		instruction: String,
		kind: RunKind,
		parentId: String,
		depth: Int,
		linked: List<LinkedRef> = emptyList(),
	): Run {
		val run = synchronized(lock) {
			seq += 1
			val r = Run(
				id = RUN_ID_PREFIX + seq.toString(),
				agentId = agentId,
				sessionId = sessionId,
				parentId = parentId,
				depth = depth,
				kind = kind,
				status = RunStatus.QUEUED,
				startedAt = clock(),
				budget = baseBudget,
				instruction = instruction,
				linked = linked,
			)
			runs[r.id] = r
			queue.addLast(r.id)
			r
		}
		emit(AgentEvent.RunQueued(run))
		drain()
		return run
	}

	/**
	 * 有空槽就启动排队 run；超限的继续等（不是报错）。
	 *
	 * **槽位必须在锁内抢占**：早期版本在锁内只做 removeFirst、把 RUNNING 置位留给
	 * `execute`（在 launch 出去的协程里改），于是 drain 的下一轮循环看到的 runningCount
	 * 还是 0，一路把所有排队 run 全 launch 出去——并发闸形同虚设（实测峰值 5 超上限 2）。
	 * 现在锁内直接标 RUNNING 占槽，execute 只负责执行。
	 */
	private fun drain() {
		while (true) {
			val next: String
			synchronized(lock) {
				if (queue.isEmpty()) return
				if (runningCount() >= concurrency) {
					val head = queue.first()
					val headAgent = runs[head]?.agentId ?: ""
					emit(AgentEvent.QuotaWait(headAgent, runningCount(), concurrency))
					return
				}
				next = queue.removeFirst()
				val r = runs[next] ?: return
				runs[next] = r.copy(status = RunStatus.RUNNING, startedAt = clock())
			}
			scope.launch { execute(next) }
		}
	}

	/** 执行一个已在 drain 里被标为 RUNNING 的 run。 */
	private suspend fun execute(runId: String) {
		val run = synchronized(lock) { runs[runId] } ?: return
		val agent = getAgent(run.agentId)
		if (agent == null) {
			finish(runId, ok = false, result = null, error = "未知 agent：" + run.agentId)
			return
		}
		setSessionStatus(run.sessionId, "running")
		emit(AgentEvent.RunStarted(runId, run.agentId, run.sessionId))

		val deadline = run.startedAt + run.budget.maxMs
		val abortedBox = AtomicBoolean(false)
		val isAborted = { abortedBox.get() || clock() > deadline }

		try {
				val result = turnRunner.run(agent, run.sessionId, run.budget, run.depth, run.instruction, isAborted, run.linked)
			finish(runId, ok = true, result = result, error = null)
		} catch (e: Exception) {
			finish(runId, ok = false, result = null, error = e.message ?: e.javaClass.simpleName)
		}
	}

	private suspend fun finish(runId: String, ok: Boolean, result: String?, error: String?) {
		val done = synchronized(lock) {
			val r = runs[runId]
			if (r == null) {
				return
			}
			val d = r.copy(
				status = if (ok) RunStatus.DONE else RunStatus.ERROR,
				endedAt = clock(),
				result = result,
				error = error,
			)
			runs[runId] = d
			d
		}
		setSessionStatus(done.sessionId, if (ok) "idle" else "error")
		val ended = done.endedAt ?: clock()
		emit(AgentEvent.RunDone(runId, done.agentId, ok, ended - done.startedAt, result, error))
		drain()
	}

	/** 用户「停止」：该代理所有 running/queued 全停。 */
	fun abortAgent(agentId: String): Int = synchronized(lock) {
		var n = 0
		for (r in runs.values.toList()) {
			if (r.agentId == agentId && (r.status == RunStatus.RUNNING || r.status == RunStatus.QUEUED)) {
				if (r.status == RunStatus.QUEUED) queue.remove(r.id)
				runs[r.id] = r.copy(status = RunStatus.ERROR, error = "已停止", endedAt = clock())
				n += 1
			}
		}
		n
	}

	/** 等待某个 run 结束（测试与调用方便利；产品侧通常订阅 observe）。 */
	suspend fun awaitRun(runId: String): Run? {
		observe.filter { e -> e is AgentEvent.RunDone && e.runId == runId }.first()
		return getRun(runId)
	}
}
