package io.github.m0use001.planability.desktop.core.agents

import io.github.m0use001.planability.desktop.core.context.ContextBudget
import io.github.m0use001.planability.desktop.core.db.AgentEntity
import io.github.m0use001.planability.desktop.core.model.DualSlotProvider
import io.github.m0use001.planability.desktop.core.model.StreamEvent
import io.github.m0use001.planability.desktop.core.model.ToolCall
import io.github.m0use001.planability.desktop.core.tools.ToolCatalog
import io.github.m0use001.planability.desktop.core.tools.ToolExecutor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.json.JSONArray
import org.json.JSONObject

/**
 * ToolLoop：`TurnRunner` 的生产实现——把六层串成一条真正的对话回合。
 *
 * `AgentManager`（调度）→ [ToolLoop]（一次 turn）→ 模型层（SSE）→ 上下文预算 → 工具执行 → 循环。
 *
 * ## 回合结构（与 Electron `ChatAgent.runTurn` 同构）
 * ```
 * for (round in 1..maxTurns) {
 *   budget = ContextBudget.build(history, system, parts, toolTokens)
 *   stream = provider.streamMain(messages = system + budget.messages, tools = ...)
 *   collect: Text/Reasoning → 事件流；Tools → 收集
 *   无工具调用 → 结束
 *   有工具调用 → LoopGuard.observe（熔断则终止）→ ToolExecutor.execute（审批在此弹卡）
 *                → 工具结果进 history → 下一轮
 * }
 * ```
 *
 * ## 三条硬约束
 * 1. **熔断即终止**：同签名超限/单轮超限/空转，任何一条触发就**停止调用工具**并让模型
 *    向用户说明（不是静默继续，也不是直接抛错）；
 * 2. **工具失败不炸回合**：`[FAIL]` 作为工具结果原样回给模型，模型自己决定怎么补救；
 * 3. **预算墙钟**：`isAborted()` 每轮检查，超时立刻收尾。
 */
class ToolLoop(
	private val provider: DualSlotProvider,
	private val executor: ToolExecutor,
	private val budgetConfig: ContextBudget.Config = ContextBudget.Config(),
	/** 系统提示（与 Electron SYSTEM_PROMPT 语义一致：角色/规则/工具使用纪律）。 */
	private val baseSystem: String = DEFAULT_SYSTEM,
	/** 每轮检查用的挂起点（事件出口）。 */
	private val onEvent: (suspend (TurnEvent) -> Unit)? = null,
	/** 会话 transcript 真源（P2.5）：回合开头读记忆、结束落库。null = 无会话记忆（旧行为）。 */
	private val sessionHistory: SessionHistory? = null,
	/** 记忆注入开关（Electron memInject 同款，config.json `memInject !== false` 默认开；每轮读，切档即热生效）。 */
	private val memInjectEnabled: () -> Boolean = { true },
	/** worker 槽摘要器（P3；Electron makeSummarizer 同款，失败/空串由 budget 回落折叠层）。null = 无摘要层走 fold。 */
	private val summarizer: (suspend (List<ContextBudget.Message>) -> String)? = null,
	/**
	 * 勾连解析器（手机端 v8 @勾连语义直译）：把本轮用户显式勾选的条目解析成注入文本。
	 * null = 无勾连能力（解析不到就不注入，绝不编内容）。
	 */
	private val linkedResolver: ((List<LinkedRef>) -> List<LinkedItem>)? = null,
	/**
	 * 待办提醒提供者（PartKey.TODO 生产者，2026-12-18 C2 补死段）：每轮现读，返回 null/空=整段不出现。
	 * 文本由 [TodoReminder.text] 生成；预算面板的「待办提醒」行与实际注入自此同源，不再挂假账。
	 */
	private val todoProvider: (() -> String?)? = null,
) {
	/** 上下文面板逐项开关（UI 改这里，下一轮 build 生效；缺省=开，缺项=开）。 */
	val contextToggles = java.util.concurrent.ConcurrentHashMap<ContextBudget.PartKey, Boolean>()
	companion object {
		// 手机端 ContextEngine【内嵌组件协议】直译（只搬桌面渲染的四卡；file/image/svg/html
		// 桌面 ChatSegments.TYPES 认但无渲染面，先不教）。动机=视觉验收轮实锤：
		// lfm2.5-vl-3b 自由生成四次全跑偏（裸 JSON/围栏名 json/漏反引号），协议提示缺失是桌面侧根因之一。
		val DEFAULT_SYSTEM = """
你是 Planability 的桌面 AI 工作台助手。你可以调用工具读写用户的日程、待办、笔记与记忆。

纪律：
1. 涉及相对日期（今天/明天/下周）时先调用 now，不要猜日期。
2. 写操作前想清楚要写什么；工具返回 [FAIL] 时按提示修正再试，不要重复同样的调用。
3. 不要编造数据——查不到就说查不到。
4. 完成后简要说明做了什么。

【内嵌组件协议】回答适合结构化展示时，输出独立的完整围栏块（语言槽写组件名，正文为合法 JSON，围栏前后各留一个空行）：
注意：以下是【正文里的文本块】，不是工具调用——不要用 plan/qa/schedule/checklist 当作工具名发起函数调用。
```plan {"title":"标题","goal":"目标","steps":[{"name":"步骤名","detail":"说明"}],"note":"备注可空"}``` —— 多步计划/路线图/排期用
```qa {"questions":[{"q":"问题","options":["选项A","选项B"]}]}``` —— 需要用户在明确选项中做决策时用，最多 3 题、每题 2-4 个选项
```schedule {"items":[{"title":"事件","start":"明天 15:00","end":"16:00","location":"地点可空"}]}``` —— 提出日程方案供用户一键转创建请求
```checklist {"title":"标题","items":["条目1","条目2"]}``` —— 可勾选的执行清单，用户可一键转待办
plan/qa/schedule/checklist 的围栏必须闭合且 JSON 合法；每条必须含全部字段（缺字段的整条作废，宁可不输出）。
JSON 字符串值内的英文双引号必须写成 \" 或改用「」——未转义内层引号会直接导致卡片解析失败。
plan 的 steps[].name 只写步骤名本身，不要自带「1 」「1. 」等序号——界面会自动编号，自带序号会出现两组数字。
plan/qa/schedule/checklist 是给结构化信息用的内嵌组件，普通叙述和闲聊不要套它们。
禁止使用 <｜DSML｜> 这类 XML 标签写法，也不要自造组件标签——组件只能用上面 ``` 围栏的形式输出。
""".trimIndent()
	}

	/** 回合内事件（UI 直接渲染）。 */
	sealed interface TurnEvent {
		data class Text(val value: String) : TurnEvent
		data class Reasoning(val value: String) : TurnEvent
		data class ToolStarted(val name: String, val argsJson: String) : TurnEvent
		data class ToolFinished(val name: String, val ok: Boolean, val denied: Boolean, val text: String) : TurnEvent
		data class Compacted(val tier: String, val savedTokens: Int) : TurnEvent
		/** 本轮上下文清单（UI 面板直读；与手机 ContextEngine.Manifest 同语义）。 */
		data class Context(val manifest: io.github.m0use001.planability.desktop.core.context.ContextBudget.Manifest) : TurnEvent
		data class Aborted(val reason: String) : TurnEvent
		data class Done(val finalText: String) : TurnEvent
	}

	/**
	 * 跑一个完整回合（多轮工具循环）。返回最终助手文本。
	 *
	 * 实现为 `Flow` 以便 UI 边跑边渲染；`TurnRunner` 的适配见 [asTurnRunner]。
	 */
	fun run(
		agent: AgentEntity,
		sessionId: String,
		instruction: String,
		maxTurns: Int = 10,
		maxMs: Long = 5 * 60 * 1000,
		isAborted: () -> Boolean = { false },
		/** 本轮勾连引用（@勾选条目）；空 = 无勾连。 */
		linked: List<LinkedRef> = emptyList(),
		/** expert 型一次性回合（ask_expert/deep_plan）豁免落库：回答已随工具结果带回主会话
		 *  transcript，再写 SessionHistory 只留无会话归属的孤儿行（pc-a 12-12 查证）；缺省 false = 正常会话照落。 */
		skipTranscript: Boolean = false,
	): Flow<TurnEvent> = flow {
		val started = System.currentTimeMillis()
		val history = mutableListOf<ContextBudget.Message>()
		// 会话记忆（P2.5）：先回灌本会话之前的 transcript，再放当前指令——
		// 之前每轮只带一句 instruction，模型对同一会话的前文全然不知（checkpoint/rewind 也无从谈起）。
		val prior = if (skipTranscript) emptyList() else sessionHistory?.load(sessionId) ?: emptyList()
		history += prior
		history += ContextBudget.Message(role = "user", content = instruction)
		val priorSize = prior.size

		/** 回合终态落库：只 append 本轮新增，且只落「完整前缀」（孤儿 assistant(tool_calls) 回放会 400）。 */
		suspend fun persistTurn() {
			if (skipTranscript) return
			val sh = sessionHistory ?: return
			sh.append(sessionId, SessionHistory.completePrefix(history.drop(priorSize)))
		}

		val loopGuard = LoopGuard()
		// 系统提示：agent 自带 persona 追加（与 Electron「# 当前助手：名字 + 提示词」同款）
		val personaPart = agent.systemPrompt
			.takeIf { it.isNotBlank() }
			?.let { "# 当前助手：${agent.name}\n$it" }
		var fullSystem = if (personaPart != null) "$baseSystem\n\n$personaPart" else baseSystem
		// systemParts 要逐段记住哪段文字属于哪个开关（M19-1）：关掉时 ContextBudget 才能如实扣除，
		// 不然要么谎报删除、要么把文字留在请求里。
		val systemParts = buildMap {
			if (personaPart != null) put(ContextBudget.PartKey.PERSONA, personaPart)
			// 记忆注入（Electron agent.ts memInject 同款）：不搬记忆内容，注入一句检索纪律；
			// 模型要靠 memory_search 工具查，而不是靠系统提示里塞的记忆文本。
			if (memInjectEnabled()) {
				val hint = "涉及长期记忆/历史经验时，先调用 memory_search 检索相关条目再回答。"
				fullSystem = "$fullSystem\n$hint"
				put(ContextBudget.PartKey.MEMORY, hint)
			}
			// 待办提醒（手机端 ContextEngine 同款段，2026-12-18 补死段）：今天+逾期的未完成待办；
			// 无账=整段不出现（不塞占位噪音），面板的 TODO 行与实际注入同源。
			val todoText = todoProvider?.invoke()?.takeIf { it.isNotBlank() }
			if (todoText != null) {
				fullSystem = "$fullSystem\n$todoText"
				put(ContextBudget.PartKey.TODO, todoText)
			}
			// 勾连注入（手机端 v8 @勾连语义）：用户显式勾选的条目内容**直接进 system**，
			// 不指望模型自己去检索——这是「我已经把材料递到手上了」的语义，与 memory_search 互为补充。
			// 解析不到（条目已删）→ 整段不出现，绝不塞占位文本。
			val linkedItems = linkedResolver?.invoke(linked).orEmpty()
			if (linkedItems.isNotEmpty()) {
				val text = "【本轮勾选的上下文】\n" + linkedItems.joinToString("\n") { it.text }
				fullSystem = "$fullSystem\n$text"
				put(ContextBudget.PartKey.LINKED, text)
			}
		}

		// 工具定义（发给模型的 schema）——取自 shared ToolDefs，只发有执行体的。
		// P3 工具路由（手机端 v55 拍板同款，shared ToolRouter 单源直用）：
		// 词法 top-K + 召回地板 + 弱信号不窄化。动机是 e2e 实锤（2026-12-09）：
		// 64 个 schema 全量塞给本地 3B 模型，13 个就让它输出空（CAT 探针 Finished-only、
		// loop finalText 空 239ms 返回）——"模型看不见工具"比崩溃更伤。
		// 路由只改"模型看得见谁"，执行仍按名走 ToolExecutor（被筛掉的没法调，与手机同语义）。
		val toolDefs = JSONArray()
		run {
			val registered = executor.registeredNames()
			val full = JSONArray()
			ToolCatalog.all().filter { it.name in registered }.forEach { d -> full.put(JSONObject(d.toJsonSchema().toString())) }
			val routed = io.github.m0use001.planability.shared.ToolRouter.route(full, instruction)
			for (i in 0 until routed.length()) routed.optJSONObject(i)?.let { toolDefs.put(it) }
		}
		val toolTokens = (toolDefs.toString().length + 3) / 4

		val finalText = StringBuilder()
		var round = 0

		while (round < maxTurns) {
			if (isAborted()) {
				persistTurn()
				emit(TurnEvent.Aborted("已停止"))
				return@flow
			}
			if (System.currentTimeMillis() - started > maxMs) {
				persistTurn()
				emit(TurnEvent.Aborted("超出本轮时间预算"))
				return@flow
			}
			round++
			loopGuard.beginRound()

			// ---- 上下文预算 ----
			val budgeted = ContextBudget.build(
				ContextBudget.Input(
					history = history.toList(),
					system = fullSystem,
					systemParts = systemParts,
					toolTokens = toolTokens,
					summarizer = summarizer, // worker 槽摘要（P3 接入）；null = 无摘要层走 fold
					toggles = contextToggles.toMap(), // 上下文面板开关（下一轮生效）
				),
				budgetConfig,
			)
			emit(TurnEvent.Context(budgeted.manifest))
			if (budgeted.manifest.compacted) {
				emit(TurnEvent.Compacted(budgeted.manifest.tier.name.lowercase(), budgeted.manifest.savedTokens))
			}

			// ---- 发请求 ----
			val messages = JSONArray()
			messages.put(JSONObject().put("role", "system").put("content", budgeted.system))
			budgeted.messages.forEach { m -> messages.put(toApiMessage(m)) }
			val body = JSONObject()
				.put("messages", messages)
				.put("tools", toolDefs)

			val textAcc = StringBuilder()
			val toolCalls = mutableListOf<ToolCall>()
			var failure: String? = null

			provider.streamMain(body).collect { ev ->
				when (ev) {
					is StreamEvent.Text -> {
						textAcc.append(ev.value)
						emit(TurnEvent.Text(ev.value))
					}
					is StreamEvent.Reasoning -> emit(TurnEvent.Reasoning(ev.value))
					is StreamEvent.Tools -> toolCalls += ev.calls
					is StreamEvent.Finished -> Unit
					is StreamEvent.Failed -> failure = ev.message
				}
			}
			if (failure != null) {
				// 模型层失败：把已收到的文本收尾，并如实说明失败（不丢用户已看到的内容）
				if (textAcc.isNotEmpty()) finalText.append(textAcc)
				persistTurn()
				emit(TurnEvent.Aborted(failure!!))
				emit(TurnEvent.Done(finalText.toString()))
				return@flow
			}

			val roundText = textAcc.toString()
			if (roundText.isNotEmpty()) {
				history += ContextBudget.Message(role = "assistant", content = roundText)
			}

			// 没有工具调用 = 模型说完了，回合结束
			if (toolCalls.isEmpty()) {
				finalText.append(roundText)
				persistTurn()
				emit(TurnEvent.Done(finalText.toString()))
				return@flow
			}

			// ---- 有工具调用：先记 assistant 消息（带 tool_calls，OpenAI 格式要求成对） ----
			history += ContextBudget.Message(
				role = "assistant",
				content = roundText,
				toolCallsJson = toolCallsJson(toolCalls),
			)
			if (roundText.isNotEmpty()) finalText.append(roundText)

			// ---- 逐个执行 ----
			var tripped = false
			for (call in toolCalls) {
				if (loopGuard.observe(call.name, call.arguments)) {
					tripped = true
					break
				}
				emit(TurnEvent.ToolStarted(call.name, call.arguments))
				val args = runCatching { JSONObject(call.arguments.ifBlank { "{}" }) }.getOrNull() ?: JSONObject()
				val result = executor.execute(call.name, args, ToolExecutor.ToolContext(sessionId = sessionId, agentId = agent.id))
				emit(TurnEvent.ToolFinished(call.name, result.ok, result.denied, result.content))
			history += ContextBudget.Message(
				role = "tool",
				content = result.content,
				toolName = call.name,
				// OpenAI tool result 契约：必须带回 assistant.tool_calls[].id，
				// 否则严格端点（云网关/LiteLLM）400 `missing field tool_call_id`（本地 llama-server 宽松）
				toolCallId = call.id,
			)
			}

			if (tripped) {
				// 熔断：让模型收尾而不是硬停（用户能看到一句解释，而不是空白）
				val note = "[loop guard] ${loopGuard.tripReason}。停止调用工具，直接向用户说明你已完成的部分与遇到的问题。"
				history += ContextBudget.Message(role = "user", content = note)
				emit(TurnEvent.Text("\n\n（${loopGuard.tripReason}，已中止工具调用。）"))
				finalText.append("\n\n（${loopGuard.tripReason}，已中止工具调用。）")
				// 再给模型一轮收尾机会，然后无论有无工具调用都结束
				val closing = runClosingRound(history, fullSystem, systemParts, toolTokens, isAborted)
				if (closing.isNotEmpty()) {
					emit(TurnEvent.Text(closing))
					finalText.append(closing)
				}
				persistTurn()
				emit(TurnEvent.Done(finalText.toString()))
				return@flow
			}
		}

		// 轮次用尽
		val note = "（工具轮次达到上限 $maxTurns，先停在这里。）"
		emit(TurnEvent.Text(note))
		finalText.append(note)
		persistTurn()
		emit(TurnEvent.Done(finalText.toString()))
	}

	/** 熔断后的收尾轮：**不带 tools**（模型无法再调用，只能说话）。 */
	private suspend fun runClosingRound(
		history: List<ContextBudget.Message>,
		system: String,
		systemParts: Map<ContextBudget.PartKey, String>,
		toolTokens: Int,
		isAborted: () -> Boolean,
	): String {
		if (isAborted()) return ""
		val budgeted = ContextBudget.build(
			ContextBudget.Input(history = history, system = system, systemParts = systemParts, toolTokens = toolTokens),
			budgetConfig,
		)
		val messages = JSONArray()
		messages.put(JSONObject().put("role", "system").put("content", budgeted.system))
		budgeted.messages.forEach { m -> messages.put(toApiMessage(m)) }
		// 关键：不传 tools —— 收尾轮必须无法再调用工具
		val body = JSONObject().put("messages", messages)
		val sb = StringBuilder()
		provider.streamMain(body).collect { ev ->
			if (ev is StreamEvent.Text) sb.append(ev.value)
		}
		return sb.toString()
	}

	private fun toApiMessage(m: ContextBudget.Message): JSONObject = toApiMessageJson(m)

	private fun toolCallsJson(calls: List<ToolCall>): String {
		val arr = JSONArray()
		calls.forEach { c ->
			arr.put(
				JSONObject()
					.put("id", c.id)
					.put("type", "function")
					.put("function", JSONObject().put("name", c.name).put("arguments", c.arguments)),
			)
		}
		return arr.toString()
	}

	/** 适配成 `AgentManager.TurnRunner`（调度层只要最终文本与取消信号）。 */
	fun asTurnRunner(skipTranscript: Boolean = false): TurnRunner = TurnRunner { agent, sessionId, budget, _ /* depth */, instruction, isAborted, linked ->
		val sb = StringBuilder()
		run(
			agent, sessionId, instruction,
			maxTurns = budget.maxTurns, maxMs = budget.maxMs, isAborted = isAborted, linked = linked,
			skipTranscript = skipTranscript,
		)
			.collect { ev ->
				when (ev) {
					is TurnEvent.Text -> sb.append(ev.value)
					is TurnEvent.Done -> Unit
					else -> Unit
				}
				onEvent?.invoke(ev)
			}
		sb.toString()
	}
}

/**
 * API 消息序列化（pc-b 12-14 根修提到顶层纯函数，门 ToolCallIdGateTest 直打）：
 * OpenAI 兼容契约下 `role=tool` 的结果消息**必须**带 `tool_call_id` = 对应
 * `assistant.tool_calls[].id`，否则严格端点（云网关/LiteLLM）400 `missing field tool_call_id`
 * ——本地 llama-server 宽松从不校验，所以这条只在接云端时暴露。
 * 缺省 null（旧调用点/无工具回合）= 不写字段，保持本地宽松端点兼容。
 */
internal fun toApiMessageJson(m: ContextBudget.Message): JSONObject {
	val o = JSONObject().put("role", m.role).put("content", m.content)
	if (m.role == "tool" && m.toolCallId != null) {
		o.put("tool_call_id", m.toolCallId)
	}
	if (m.toolCallsJson != null) {
		o.put("tool_calls", JSONArray(m.toolCallsJson))
	}
	return o
}
