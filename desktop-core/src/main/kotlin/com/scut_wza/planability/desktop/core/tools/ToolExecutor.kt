package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import io.github.m0use001.planability.shared.Risk
import org.json.JSONObject

/**
 * 工具执行器骨架（桌面 Kotlin 版）。
 *
 * 设计要点（对照 Electron `ai/tools.ts` 的 ToolRegistry）：
 * - **契约来源**：工具的名字/描述/参数 schema 一律来自 shared 的 `ToolDefs`（108 个），
 *   执行体在这里逐个补——schema 与执行体分离，防止「模型看见的定义」和「实际能跑的」漂移。
 * - **风险两套并存**：shared 的 [Risk] 是三档（AUTO/CONFIRM/DANGER，跨端契约），
 *   审批档位是 four-tier（ro/confirm/auto/full，见 PermPolicy）。执行器只认 Risk，
 *   档位 → 放行决策的映射由 [ApprovalPolicy] 做（与手机 PermPolicy 同源）。
 * - **审批是回调**：确认档在真正执行前 `await` 一次 [ApprovalHandler]；UI 弹卡、
 *   用户点完返回决策。没有 handler 时**一律拒**（fail closed，绝不静默放行写操作）。
 * - **审计**：每次执行（含被拒）都写 JsonStore.audit，与 Electron tools_audit.jsonl 同格式。
 */
class ToolExecutor(
	private val store: JsonStore,
	val approvalPolicy: ApprovalPolicy = ApprovalPolicy(),
) {
	/** 已注册执行体：name → 执行函数。schema 不在这里（在 shared ToolDefs）。 */
	private val impls = LinkedHashMap<String, ToolImpl>()

	data class ToolContext(
		val sessionId: String? = null,
		val agentId: String? = null,
		/** 由 execute 注入：工具实现体写成功后用它登记撤销动作；仅在执行成功时才真正入栈。 */
		internal val undoSink: ((UndoEntry) -> Unit)? = null,
	)

	/** 一次可撤销的写操作：action 执行即回滚。 */
	data class UndoEntry(
		val tool: String,
		val collection: String,
		val restored: Int,
		val action: suspend () -> Unit,
	)

	/** 撤销栈（上限 50，FIFO 淘汰）。线程安全靠 execute 的调用串行性 + lock。 */
	private val undoStack = ArrayDeque<UndoEntry>()
	private val undoLock = Any()
	private val undoStackCap = 50

	fun pushUndo(e: UndoEntry) = synchronized(undoLock) {
		undoStack.addLast(e)
		if (undoStack.size > undoStackCap) undoStack.removeFirst()
	}

	/** 弹出最近一次写操作并执行回滚；没有可撤销项返回 null。 */
	suspend fun undoLastWrite(): UndoEntry? {
		val e = synchronized(undoLock) { undoStack.removeLastOrNull() } ?: return null
		e.action()
		return e
	}

	fun undoDepthForTest(): Int = synchronized(undoLock) { undoStack.size }

	data class ToolResult(
		val ok: Boolean,
		val content: String,
		val denied: Boolean = false,
		val ms: Long = 0,
	)

	/** 执行的函数式接口；接收已校验的 JSON 参数。 */
	fun interface ToolImpl {
		suspend fun invoke(args: JSONObject, ctx: ToolContext): String
	}

	/** 审批请求（UI 弹卡用）。danger 必弹，confirm 档看 policy。 */
	data class ApprovalRequest(
		val tool: String,
		val title: String,
		val preview: String,
		val danger: Boolean,
	)

	enum class Decision { ALLOW_ONCE, ALLOW_SESSION, DENY }

	/** 审批回调；UI 侧 await 用户点击后返回。 */
	fun interface ApprovalHandler {
		suspend fun ask(req: ApprovalRequest): Decision
	}

	private var handler: ApprovalHandler? = null
	/** 本会话内「总是允许」的工具集合（ALLOW_SESSION 落到这里）。 */
	private val sessionAllowed = mutableSetOf<String>()

	fun setApprovalHandler(h: ApprovalHandler?) { handler = h }

	/**
	 * 专家委托通道（`ask_expert` / `deep_plan`）：壳层注入，把自包含的问题交给内置专家智能体
	 * 跑一轮并返回最终文本。null = 未接入，工具返回可读 `[FAIL]`（fail closed，不静默假答）。
	 */
	private var expertRunner: (suspend (agent: String, question: String) -> String)? = null
	fun setExpertRunner(r: (suspend (agent: String, question: String) -> String)?) { expertRunner = r }
	/** 供工具实现体调用；未接入返回 null。 */
	suspend fun runExpert(agent: String, question: String): String? = expertRunner?.invoke(agent, question)

	/**
	 * 自动化执行通道（`automation_run` / 调度器触发）：壳层注入，把一条自动化任务的 prompt
	 * 当一轮 AI 回合跑（绑定会话 = `auto-<id>`，与契约「追加在当前对话」同语义）。
	 * null = 未接入，调用方（引擎）写失败运行记录——**失败也要留痕**（v35 log 工具存在的意义）。
	 */
	private var automationRunner: (suspend (automation: JSONObject, prompt: String) -> String)? = null
	fun setAutomationRunner(r: (suspend (automation: JSONObject, prompt: String) -> String)?) { automationRunner = r }
	/** 供引擎调用；未接入返回 null。 */
	suspend fun runAutomation(automation: JSONObject, prompt: String): String? =
		automationRunner?.invoke(automation, prompt)

	// ---------------- 注册 ----------------

	/** 注册执行体；risk 从 shared ToolDefs 查（查不到直接抛——新工具必须先过契约）。 */
	fun register(name: String, impl: ToolImpl) {
		val def = ToolCatalog.byName(name)
			?: throw IllegalArgumentException("工具 $name 不在 shared ToolDefs 里（先加契约再补执行体）")
		require(def.name == name)
		impls[name] = impl
	}

	/**
	 * 能力开关：关掉的**域**与**插件**里的工具不对外可用。
	 *
	 * 与手机 ToolRegistry 的 domain/plugin 过滤同语义：
	 * - **system 域常开**（关掉系统工具等于关掉 now/data_history，模型连日期都问不到）；
	 * - 未登记到任何域/插件的工具按 system 处理（宁可常开，不可误关）。
	 */
	@Volatile private var enabledDomains: Set<String>? = null   // null = 全开
	@Volatile private var enabledPlugins: Set<String>? = null   // null = 全开

	fun setEnabledDomains(v: Set<String>?) { enabledDomains = v }
	fun setEnabledPlugins(v: Set<String>?) { enabledPlugins = v }
	fun enabledDomainsSnapshot(): Set<String>? = enabledDomains
	fun enabledPluginsSnapshot(): Set<String>? = enabledPlugins

	/** 该工具当前是否可用（被关掉的域/插件里的工具不可用）。 */
	fun isToolEnabled(name: String): Boolean {
		val domains = ToolCatalog.domains()
		val plugins = ToolCatalog.pluginGroups()
		val domainOf = domains.entries.firstOrNull { name in it.value }?.key
		val pluginOf = plugins.entries.firstOrNull { name in it.value }?.key

		// plugin 优先：一个工具若在插件包里，插件关掉就不可用
		if (pluginOf != null) {
			val on = enabledPlugins
			if (on != null && pluginOf !in on) return false
		}
		if (domainOf != null && domainOf != "system") {
			val on = enabledDomains
			if (on != null && domainOf !in on) return false
		}
		return true
	}

	/** 已注册的工具名（对账用）。 */
	fun registeredNames(): Set<String> = impls.keys.toSet()

	/** shared ToolDefs 全量名单（108 个，对账基准）。 */
	fun contractNames(): Set<String> = ToolCatalog.allNames()

	/** 缺执行体的工具（启动自检用：允许为空但必须能报出来）。 */
	fun missingImpls(): List<String> = contractNames().filter { it !in impls }.sorted()

	// ---------------- 执行 ----------------

	suspend fun execute(name: String, args: JSONObject, ctx: ToolContext = ToolContext()): ToolResult {
		val started = System.currentTimeMillis()
		val def = ToolCatalog.byName(name)
			?: return finish(name, args, ToolResult(false, "[FAIL] 未知工具 $name"), started)

		val impl = impls[name]
			?: return finish(name, args, ToolResult(false, "[FAIL] 工具 $name 没有执行体（契约有、实现缺）"), started)

		// 能力开关：被关掉的域/插件里的工具不可用（回可读话术，指路怎么打开）
		if (!isToolEnabled(name)) {
			return finish(name, args, ToolResult(false, "[DENIED] 工具 $name 所属能力已关闭，可在设置里重新开启", denied = true), started)
		}

		// ro（计划模式）：写类直接拒，不弹卡
		if (approvalPolicy.shouldRejectOutright(name, def.risk)) {
			return finish(name, args, ToolResult(false, "[DENIED] 计划模式（只读）不允许写操作 $name", denied = true), started)
		}

		// 审批闸：danger 必弹；其余看档位策略
		val need = approvalPolicy.requiresUserApproval(name, def.risk, sessionAllowed.contains(name))
		if (need) {
			val h = handler
			if (h == null) {
				// fail closed：没有审批通道时写操作一律拒（绝不静默放行）
				return finish(name, args, ToolResult(false, "[DENIED] 需要审批但当前没有审批通道", denied = true), started)
			}
			val decision = h.ask(
				ApprovalRequest(
					tool = name,
					title = def.cnDescription,
					preview = buildPreview(name, args),
					danger = def.risk == Risk.DANGER,
				)
			)
			when (decision) {
				Decision.DENY -> return finish(name, args, ToolResult(false, "[DENIED] 用户拒绝执行 $name", denied = true), started)
				Decision.ALLOW_SESSION -> sessionAllowed += name
				Decision.ALLOW_ONCE -> Unit
			}
		}

		return try {
			// 注入 undoSink：实现体登记的撤销动作先收集，**只有本次执行成功才入栈**（失败的写不许产生可撤销项）
			val pending = mutableListOf<UndoEntry>()
			val effCtx = ctx.copy(undoSink = { pending += it })
			val out = impl.invoke(args, effCtx)
			// 失败约定：工具用 `[FAIL] ...` 回话表示业务校验失败（Electron 同款前缀）。
			// 执行体不抛异常也能失败，所以 ok 必须由前缀判定，否则统计/UI 会把失败当成功。
			val failed = out.startsWith("[FAIL]")
			if (!failed) pending.forEach { pushUndo(it) }
			finish(name, args, ToolResult(!failed, out), started)
		} catch (e: Exception) {
			// 失败契约：工具永远返回一句可读的话，不把异常抛进 agent 循环
			finish(name, args, ToolResult(false, "[FAIL] $name 执行出错：${e.message ?: e::class.simpleName}"), started)
		}
	}

	private fun finish(name: String, args: JSONObject, result: ToolResult, started: Long): ToolResult {
		val ms = System.currentTimeMillis() - started
		val final = result.copy(ms = ms)
		// 审计与 Electron 同格式（ok/denied/ms 都在），失败也不吞
		runCatching { store.audit(name, args.toString(), final.ok && !final.denied, ms) }
		return final
	}

	private fun buildPreview(name: String, args: JSONObject): String {
		val keys = args.keys().asSequence().toList().sorted()
		if (keys.isEmpty()) return "$name（无参数）"
		return "$name：" + keys.joinToString(", ") { k -> "$k=${args.opt(k)}" }
	}

	/** 清会话内「总是允许」记录（换会话/切档位时调）。 */
	fun clearSessionAllowances() { sessionAllowed.clear() }
}

/**
 * 工具实现体便捷登记撤销：在**写之前**拍整集合快照（`store.load(col)`），
 * 写成功后调本函数登记回滚动作（整集合 `replace` 回快照）。
 * 只有执行成功时才会真正入栈（见 execute 里 pending 的处理）。
 *
 * 用法：
 * ```
 * val snap = store.snapshot("todos")          // 写前
 * store.upsert("todos", item)             // 写
 * ctx.recordCollectionUndo(store, "todo_create", "todos", snap)  // 成功后登记
 * ```
 */
fun ToolExecutor.ToolContext.recordCollectionUndo(
	store: io.github.m0use001.planability.desktop.core.store.JsonStore,
	tool: String,
	collection: String,
	snapshot: List<JSONObject>,
) {
	// JsonStore.load 返回的是 cache 共享引用，softDelete 会原地给 JSONObject 打墓碑——
	// 快照不深拷贝就会被后续写污染成"撤销后数据还是新的"。登记时拷一次，回滚时再拷一次。
	val deep = snapshot.map { JSONObject(it.toString()) }
	undoSink?.invoke(
		ToolExecutor.UndoEntry(tool, collection, deep.size) {
			store.replace(collection, deep.map { JSONObject(it.toString()) })
		},
	)
}

/**
 * 多集合版本（plan_patch 这类一次写多个集合的批操作）：
 * `snapshots` = 写前各集合的快照，回滚时全部 replace 回去。
 */
fun ToolExecutor.ToolContext.recordMultiUndo(
	store: io.github.m0use001.planability.desktop.core.store.JsonStore,
	tool: String,
	snapshots: Map<String, List<JSONObject>>,
) {
	val deep = snapshots.mapValues { (_, v) -> v.map { JSONObject(it.toString()) } }
	undoSink?.invoke(
		ToolExecutor.UndoEntry(tool, deep.keys.joinToString(","), deep.values.sumOf { it.size }) {
			deep.forEach { (col, snap) ->
				store.replace(col, snap.map { JSONObject(it.toString()) })
			}
		},
	)
}
