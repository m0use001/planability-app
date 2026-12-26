package io.github.m0use001.planability.desktop.core.agents

import io.github.m0use001.planability.desktop.core.context.ContextBudget
import io.github.m0use001.planability.desktop.core.db.AgentEntity
import io.github.m0use001.planability.desktop.core.model.DualSlotProvider
import io.github.m0use001.planability.desktop.core.model.SlotConfig
import io.github.m0use001.planability.desktop.core.model.StreamEvent
import io.github.m0use001.planability.desktop.core.model.ToolCall
import io.github.m0use001.planability.desktop.core.store.JsonStore
import io.github.m0use001.planability.desktop.core.tools.ApprovalPolicy
import io.github.m0use001.planability.desktop.core.tools.CoreTools
import io.github.m0use001.planability.desktop.core.tools.ToolExecutor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import io.github.m0use001.planability.desktop.core.model.ProviderClient
import org.json.JSONObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * ToolLoop 验收门（全部会红）—— **用可编排的假 provider** 驱动，不起网络。
 *
 * 覆盖：
 * 1. 先说要做工具 → 工具真执行 → 第二轮说话收尾（完整两轮回合）；
 * 2. **循环防护**：模型一直要同一个工具 → 必须熔断，且**用不带 tools 的收尾轮**结束；
 * 3. 工具返回 `[FAIL]` 不炸回合，结果原样回到 history；
 * 4. **审批拒**时工具不执行、拒的结果也回到 history（模型能看见）；
 * 5. 轮次上限到了如实说明。
 */
class ToolLoopTest {

	private fun tmpStore(): JsonStore = JsonStore(Files.createTempDirectory("toolloop").toFile())

	/** 按剧本吐事件的假 provider：每个剧本项是「这一轮要说什么/要调什么」。 */
	private fun fakeProvider(script: MutableList<Flow<StreamEvent>>): DualSlotProvider =
		object : DualSlotProvider(ProviderClient(), SlotConfig("https://x/v1", "m", key = "k")) {
			override fun streamMain(body: JSONObject): Flow<StreamEvent> {
				return if (script.isEmpty()) flowOf(StreamEvent.Finished(null)) else script.removeAt(0)
			}
		}

	private fun toolsRound(vararg calls: ToolCall, text: String = ""): Flow<StreamEvent> = flow {
		if (text.isNotEmpty()) emit(StreamEvent.Text(text))
		calls.forEach { emit(StreamEvent.Tools(listOf(it))) }
		emit(StreamEvent.Finished("tool_calls"))
	}

	private fun textRound(text: String): Flow<StreamEvent> = flow {
		emit(StreamEvent.Text(text))
		emit(StreamEvent.Finished(null))
	}

	private fun agent(id: String = "ag1") = AgentEntity(
		id = id, name = "测试助手", color = "#4C8DFF", systemPrompt = "",
		tools = "[]", memoryScope = "[]", permMode = "auto", maxTurns = 10, builtin = 0,
		createdAt = 0, updatedAt = 0,
	)

	private fun executor(
		store: JsonStore,
		tier: String = "full",
		handler: ToolExecutor.ApprovalHandler? = null,
	) = ToolExecutor(store, ApprovalPolicy(tier)).also { ex ->
		CoreTools(store).registerAll(ex)
		ex.setApprovalHandler(handler)
	}

	@Test
	fun `two round turn - tool really executes then model answers`() = runBlocking {
		val store = tmpStore()
		val ex = executor(store) { ToolExecutor.Decision.ALLOW_ONCE }
		val script = mutableListOf<Flow<StreamEvent>>(
			toolsRound(ToolCall("c1", "todo_create", """{"title":"买牛奶"}""")),
			textRound("建好了"),
		)
		val loop = ToolLoop(fakeProvider(script), ex)
		val events = mutableListOf<ToolLoop.TurnEvent>()
		val final = StringBuilder()
		loop.run(agent(), "s1", "帮我建个待办").collect { ev ->
			events += ev
			if (ev is ToolLoop.TurnEvent.Text) final.append(ev.value)
		}
		assertTrue(store.live("todos").any { it.optString("title") == "买牛奶" }, "工具必须真的落库")
		assertTrue(events.any { it is ToolLoop.TurnEvent.ToolStarted && it.name == "todo_create" })
		assertTrue(events.any { it is ToolLoop.TurnEvent.ToolFinished && it.ok })
		assertTrue(final.contains("建好了"), "最终文本要有模型的收尾")
		assertTrue(events.last() is ToolLoop.TurnEvent.Done)
	}

	@Test
	fun `context manifest is emitted each round and UI toggles take effect`() = runBlocking {
		val store = tmpStore()
		val ex = executor(store) { ToolExecutor.Decision.ALLOW_ONCE }
		val loop = ToolLoop(fakeProvider(mutableListOf(textRound("好"))), ex)
		// 面板关掉历史段：下一轮 build 的 manifest 该行 enabled=false
		loop.contextToggles[ContextBudget.PartKey.HISTORY] = false
		val events = mutableListOf<ToolLoop.TurnEvent>()
		loop.run(agent(), "s1", "聊一句").collect { events += it }
		val ctx = events.filterIsInstance<ToolLoop.TurnEvent.Context>()
		assertTrue(ctx.isNotEmpty(), "每轮必须发 Context 事件供面板显示")
		val historyRow = ctx.first().manifest.rows.first { it.key == ContextBudget.PartKey.HISTORY }
		assertTrue(!historyRow.enabled, "面板开关必须传到 ContextBudget.build")
		assertTrue(ctx.first().manifest.rows.any { it.key == ContextBudget.PartKey.TOOLS }, "工具段也要在清单里")
	}

	@Test
	fun `loop guard trips and closing round has no tools`() = runBlocking {
		closingSeen = false
		val store = tmpStore()
		val ex = executor(store) { ToolExecutor.Decision.ALLOW_ONCE }
		var rounds = 0
		// 无限要同一个工具（同参数）——必须熔断
		val script = mutableListOf<Flow<StreamEvent>>()
		repeat(20) {
			script += toolsRound(ToolCall("c$it", "todo_query", "{}"))
		}
		val provider = object : DualSlotProvider(
			ProviderClient(),
			SlotConfig("https://x/v1", "m", key = "k"),
		) {
			override fun streamMain(body: JSONObject): Flow<StreamEvent> {
				rounds++
				// 收尾轮没有 tools 字段 —— 用它判定
				if (!body.has("tools")) {
					return textRound("我已经停下了，抱歉。").also { closingSeen = true }
				}
				val next = if (script.isEmpty()) textRound("无") else script.removeAt(0)
				return next
			}
		}
		val loop = ToolLoop(provider, ex)
		val events = mutableListOf<ToolLoop.TurnEvent>()
		loop.run(agent(), "s1", "查待办", maxTurns = 20).collect { events += it }
		assertTrue(closingSeen, "熔断后必须发一轮**不带 tools** 的收尾请求")
		assertTrue(events.any { it is ToolLoop.TurnEvent.Text && it.value.contains("判定为死循环") },
			"熔断原因必须说给用户：${events.filterIsInstance<ToolLoop.TurnEvent.Text>().map { it.value }}")
		assertTrue(events.last() is ToolLoop.TurnEvent.Done)
		println("LOOP_GUARD_OK rounds=$rounds")
	}

	@Volatile private var closingSeen = false

	@Test
	fun `tool FAIL text flows back into history and turn continues`() = runBlocking {
		val store = tmpStore()
		val ex = executor(store, tier = "full")
		val script = mutableListOf(
			// 缺 startIso 的创建 → [FAIL]
			toolsRound(ToolCall("c1", "schedule_create", """{"title":"开会"}""")),
			textRound("抱歉，需要时间"),
		)
		val loop = ToolLoop(fakeProvider(script), ex)
		val finished = mutableListOf<ToolLoop.TurnEvent.ToolFinished>()
		loop.run(agent(), "s1", "建日程").collect { ev -> if (ev is ToolLoop.TurnEvent.ToolFinished) finished += ev }
		assertEquals(1, finished.size)
		assertEquals(false, finished[0].ok, "FAIL 必须是 ok=false")
		assertTrue(finished[0].text.contains("[FAIL] 需要 startIso"), finished[0].text)
		assertTrue(store.live("schedules").none { it.optString("title") == "开会" }, "失败不能落库")
	}

	@Test
	fun `denied tool is visible to the model`() = runBlocking {
		val store = tmpStore()
		// confirm 档 + 用户拒绝
		val ex = executor(store, tier = "confirm") { ToolExecutor.Decision.DENY }
		val script = mutableListOf<Flow<StreamEvent>>(
			toolsRound(ToolCall("c1", "todo_create", """{"title":"别写"}""")),
			textRound("好的，不建了"),
		)
		val loop = ToolLoop(fakeProvider(script), ex)
		val done = mutableListOf<ToolLoop.TurnEvent.ToolFinished>()
		loop.run(agent(), "s1", "建待办").collect { ev -> if (ev is ToolLoop.TurnEvent.ToolFinished) done += ev }
		assertEquals(1, done.size)
		assertTrue(done[0].denied, "拒绝必须标 denied")
		assertTrue(done[0].text.contains("[DENIED]"), done[0].text)
		assertTrue(store.live("todos").none { it.optString("title") == "别写" }, "被拒不能落库")
	}

	@Test
	fun `turn budget exhaustion is reported honestly`() = runBlocking {
		val store = tmpStore()
		val ex = executor(store) { ToolExecutor.Decision.ALLOW_ONCE }
		// 每轮都换工具（不触发签名熔断），但轮次只有 2
		val script = mutableListOf<Flow<StreamEvent>>(
			toolsRound(ToolCall("c1", "now", "{}")),
			toolsRound(ToolCall("c2", "todo_query", """{"status":"all"}""")),
			toolsRound(ToolCall("c3", "data_history", "{}")),
		)
		val loop = ToolLoop(fakeProvider(script), ex)
		val texts = mutableListOf<String>()
		loop.run(agent(), "s1", "一直查", maxTurns = 2).collect { ev ->
			if (ev is ToolLoop.TurnEvent.Text) texts += ev.value
		}
		assertTrue(texts.any { it.contains("工具轮次达到上限 2") }, "轮次用尽要如实说：$texts")
	}

	@Test
	fun `abort check stops the turn`() = runBlocking {
		val store = tmpStore()
		val ex = executor(store)
		val loop = ToolLoop(fakeProvider(mutableListOf()), ex)
		val events = mutableListOf<ToolLoop.TurnEvent>()
		// 一开始就已是中止态（真实语义：用户点了停止 / 已超预算）
		loop.run(agent(), "s1", "x", isAborted = { true }).collect { events += it }
		assertTrue(events.any { it is ToolLoop.TurnEvent.Aborted }, "中止必须给出 Aborted 事件")
	}

	@Test
	fun `system prompt carries agent persona`() = runBlocking {
		val store = tmpStore()
		val ex = executor(store)
		var seenSystem: String? = null
		val provider = object : DualSlotProvider(
			ProviderClient(),
			SlotConfig("https://x/v1", "m", key = "k"),
		) {
			override fun streamMain(body: JSONObject): Flow<StreamEvent> {
				val msgs = body.getJSONArray("messages")
				seenSystem = msgs.getJSONObject(0).getString("content")
				return textRound("好")
			}
		}
		val a = agent().copy(name = "◆", systemPrompt = "你是温柔的学习助手")
		ToolLoop(provider, ex).run(a, "s1", "hi").collect { }
		assertTrue(seenSystem!!.contains("# 当前助手：◆"), "人格段必须进 system：$seenSystem")
		assertTrue(seenSystem!!.contains("你是温柔的学习助手"))
	}

	@Test
	fun `default system carries the four component protocols`() {
		// 视觉验收轮实锤：缺协议提示时 lfm2.5-vl-3b 自由生成四次全跑偏（裸 JSON / 围栏名 json / 漏反引号）。
		// 协议段是「提示层」这一半，渲染层 classifyByShape 是「兜底」那一半——两半都要有门：
		// 否则以后谁删了协议段，四卡自由生成会无声退化回代码块，没有任何测试会红。
		val s = ToolLoop.DEFAULT_SYSTEM
		listOf("plan", "qa", "schedule", "checklist").forEach {
			assertTrue(s.contains("```$it {"), "协议必须给出 $it 的围栏写法（含 JSON）：$s")
		}
		// 各卡 schema 的关键字段：模型照抄这些字段，缺一个就渲染不出对应卡
		assertTrue(s.contains("\"questions\""), "qa schema 字段")
		assertTrue(s.contains("\"options\""), "qa schema 字段")
		assertTrue(s.contains("\"steps\""), "plan schema 字段")
		assertTrue(s.contains("\"items\""), "schedule/checklist schema 字段")
		assertTrue(s.contains("\"start\""), "schedule schema 字段")
		// 三条踩坑防线（手机端同款；缺一条模型就会往对应方向跑偏）
		assertTrue(s.contains("不是工具调用"), "必须明说这不是工具调用（否则模型拿组件名发起函数调用）")
		assertTrue(s.contains("围栏必须闭合"), "必须要求围栏闭合")
		assertTrue(s.contains("DSML"), "必须禁止 DSML 标签写法（手机端 2026-11-04 事故）")
	}

	@Test
	fun `loop guard unit behaviors`() {
		val g = LoopGuard(maxRepeat = 3, ringSize = 4, maxCallsPerRound = 3)
		// 同签名第 4 次触发
		assertTrue(!g.observe("t", "{}")); assertTrue(!g.observe("t", "{}")); assertTrue(!g.observe("t", "{}"))
		assertTrue(g.observe("t", "{}"), "第 4 次必须熔断")
		assertTrue(g.tripReason.contains("死循环"))

		// 签名规范化：键序与空白不影响判同
		assertEquals(LoopGuard.signature("t", """{"a":1,"b":2}"""), LoopGuard.signature("t", """{ "b":2 , "a":1 }"""))

		// 单轮超限
		val g2 = LoopGuard(maxRepeat = 99, ringSize = 99, maxCallsPerRound = 3)
		g2.beginRound()
		repeat(3) { g2.observe("a$it", "{}") }
		assertTrue(g2.observe("a9", "{}"), "单轮第 4 次必须熔断")
		assertTrue(g2.tripReason.contains("失控循环"))

		// 空转：整个环窗口全是同一工具
		val g3 = LoopGuard(maxRepeat = 99, ringSize = 4, maxCallsPerRound = 99)
		repeat(3) { g3.observe("only", """{"i":$it}""") }
		assertTrue(g3.observe("only", """{"i":99}"""), "整环同工具必须熔断")
		assertTrue(g3.tripReason.contains("空转"))
	}

	@Test
	fun `session history seeds prior turns into request and persists the new turn`() = runBlocking {
		val store = tmpStore()
		val ex = executor(store)
		val db = io.github.m0use001.planability.desktop.core.db.AiDbFactory.open(
			Files.createTempDirectory("seshist-loop").resolve("ai.db")
		)
		val sh = SessionHistory(db)
		sh.append(
			"s_mem", listOf(
				ContextBudget.Message(role = "user", content = "之前的话"),
				ContextBudget.Message(role = "assistant", content = "之前的回答"),
			)
		)
		val bodies = mutableListOf<JSONObject>()
		val script = mutableListOf<Flow<StreamEvent>>(textRound("收到"))
		val provider = object : DualSlotProvider(ProviderClient(), SlotConfig("https://x/v1", "m", key = "k")) {
			override fun streamMain(body: JSONObject): Flow<StreamEvent> {
				bodies += body
				return if (script.isEmpty()) flowOf(StreamEvent.Finished(null)) else script.removeAt(0)
			}
		}
		// 之前每轮只带一句 instruction（模型对同会话前文全然不知）——sessionHistory 必须把它回灌
		val loop = ToolLoop(provider, ex, sessionHistory = sh)
		loop.run(agent(), "s_mem", "新一句").collect {}
		val msgs = bodies.first().getJSONArray("messages")
		val contents = (0 until msgs.length()).map { msgs.getJSONObject(it).optString("content") }
		assertTrue("之前的话" in contents && "之前的回答" in contents, "会话记忆必须回灌进请求：$contents")
		assertTrue("新一句" in contents)
		// 回合结束 transcript 落库（前文 2 条 + 本轮 user/assistant = 4）
		val transcript = sh.load("s_mem")
		assertEquals(4, transcript.size, "本轮新消息必须落库：${transcript.map { it.role + ':' + it.content }}")
		assertEquals("收到", transcript.last().content)
	}

	@Test
	fun `expert style skip transcript leaves no orphan rows`() = runBlocking {
		// agentA 12-12 查证：expert-* 一次性会话若无条件落 SessionHistory 会留孤儿 transcript。
		// 拍板①豁免（skipTranscript）：不写不回灌；正常会话照旧——两条方向都要钉住
		val store = tmpStore()
		val ex = executor(store)
		val db = io.github.m0use001.planability.desktop.core.db.AiDbFactory.open(
			Files.createTempDirectory("skip-seshist").resolve("ai.db")
		)
		val sh = SessionHistory(db)
		val script = mutableListOf<Flow<StreamEvent>>(textRound("ok"))
		val provider = object : DualSlotProvider(ProviderClient(), SlotConfig("https://x/v1", "m", key = "k")) {
			override fun streamMain(body: JSONObject): Flow<StreamEvent> =
				if (script.isEmpty()) flowOf(StreamEvent.Finished(null)) else script.removeAt(0)
		}
		val loop = ToolLoop(provider, ex, sessionHistory = sh)
		loop.run(agent(), "s_norm", "hi").collect {}
		assertTrue(sh.load("s_norm").isNotEmpty(), "正常会话必须照落：${sh.load("s_norm")}")
		loop.run(agent(), "expert-x-1", "hi", skipTranscript = true).collect {}
		assertTrue(sh.load("expert-x-1").isEmpty(), "expert 型一次性回合不得留孤儿 transcript：${sh.load("expert-x-1")}")
	}

	@Test
	fun `memory injection hint enters system and toggles off cleanly`() = runBlocking {
		// 捕获请求体的假 provider（同 fakeProvider，多记一份 body）
		fun capturing(bodies: MutableList<JSONObject>, script: MutableList<Flow<StreamEvent>>) =
			object : DualSlotProvider(ProviderClient(), SlotConfig("https://x/v1", "m", key = "k")) {
				override fun streamMain(body: JSONObject): Flow<StreamEvent> {
					bodies += body
					return if (script.isEmpty()) flowOf(StreamEvent.Finished(null)) else script.removeAt(0)
				}
			}
		val store = tmpStore()
		val ex = executor(store)

		// 开（默认，Electron `memInject !== false`）：system 带检索纪律 + manifest 记忆段非零
		val bodiesOn = mutableListOf<JSONObject>()
		val loopOn = ToolLoop(capturing(bodiesOn, mutableListOf(textRound("好"))), ex, memInjectEnabled = { true })
		val eventsOn = mutableListOf<ToolLoop.TurnEvent>()
		loopOn.run(agent(), "s1", "聊一句").collect { eventsOn += it }
		val sysOn = bodiesOn.first().getJSONArray("messages").getJSONObject(0).optString("content")
		assertTrue(sysOn.contains("memory_search"), "记忆注入必须把检索纪律写进 system：$sysOn")
		val memOn = eventsOn.filterIsInstance<ToolLoop.TurnEvent.Context>().first().manifest.rows
			.first { it.key == ContextBudget.PartKey.MEMORY }
		assertTrue(memOn.tokens > 0 && memOn.enabled, "manifest 记忆段必须非零且默认开：$memOn")

		// 关：整句从 system 移除（parts 扣除），manifest 记忆段归零——不许谎报删除
		val bodiesOff = mutableListOf<JSONObject>()
		val loopOff = ToolLoop(capturing(bodiesOff, mutableListOf(textRound("好"))), ex, memInjectEnabled = { false })
		val eventsOff = mutableListOf<ToolLoop.TurnEvent>()
		loopOff.run(agent(), "s1", "聊一句").collect { eventsOff += it }
		val sysOff = bodiesOff.first().getJSONArray("messages").getJSONObject(0).optString("content")
		assertTrue(!sysOff.contains("memory_search"), "关掉记忆注入必须整句移除：$sysOff")
		val memOff = eventsOff.filterIsInstance<ToolLoop.TurnEvent.Context>().first().manifest.rows
			.first { it.key == ContextBudget.PartKey.MEMORY }
		assertEquals(0, memOff.tokens, "关闭后 manifest 记忆段必须归零")
	}

	@Test
	fun `linked context enters system and can be toggled off`() = runBlocking {
		// 勾连注入（手机端 v8 @勾连语义）：用户勾选的条目内容**直接进 system**，不指望模型自己检索
		fun capturing(bodies: MutableList<JSONObject>) =
			object : DualSlotProvider(ProviderClient(), SlotConfig("https://x/v1", "m", key = "k")) {
				override fun streamMain(body: JSONObject): Flow<StreamEvent> {
					bodies += body
					return textRound("好")
				}
			}
		val store = tmpStore()
		val ex = executor(store)
		val resolver: (List<LinkedRef>) -> List<LinkedItem> = { refs -> LinkedResolver.resolve(store, refs) }
		store.upsert("memories", JSONObject().put("id", "m1").put("name", "偏好").put("type", "feedback").put("body", "喜欢早上写代码"))

		// 有勾连：条目内容进 system + manifest 勾选段非零且默认开
		val bodiesOn = mutableListOf<JSONObject>()
		val loopOn = ToolLoop(capturing(bodiesOn), ex, linkedResolver = resolver)
		val eventsOn = mutableListOf<ToolLoop.TurnEvent>()
		loopOn.run(agent(), "s1", "按这个偏好来", linked = listOf(LinkedRef("memory", "m1"))).collect { eventsOn += it }
		val sysOn = bodiesOn.first().getJSONArray("messages").getJSONObject(0).optString("content")
		assertTrue(sysOn.contains("【本轮勾选的上下文】"), "勾选段标题必须在：$sysOn")
		assertTrue(sysOn.contains("喜欢早上写代码"), "勾选条目内容必须进 system：$sysOn")
		val ctxOn = eventsOn.filter { it is ToolLoop.TurnEvent.Context }.first() as ToolLoop.TurnEvent.Context
		val rowOn = ctxOn.manifest.rows.first { it.key == ContextBudget.PartKey.LINKED }
		assertTrue(rowOn.tokens > 0 && rowOn.enabled, "manifest 勾选段必须非零且默认开：$rowOn")

		// 面板关掉：整段从 system 移除、manifest 归零（不许谎报删除）
		val bodiesOff = mutableListOf<JSONObject>()
		val loopOff = ToolLoop(capturing(bodiesOff), ex, linkedResolver = resolver)
		loopOff.contextToggles[ContextBudget.PartKey.LINKED] = false
		val eventsOff = mutableListOf<ToolLoop.TurnEvent>()
		loopOff.run(agent(), "s1", "按这个偏好来", linked = listOf(LinkedRef("memory", "m1"))).collect { eventsOff += it }
		val sysOff = bodiesOff.first().getJSONArray("messages").getJSONObject(0).optString("content")
		assertTrue(!sysOff.contains("喜欢早上写代码"), "关掉勾选段必须整段移除：$sysOff")
		val ctxOff = eventsOff.filter { it is ToolLoop.TurnEvent.Context }.first() as ToolLoop.TurnEvent.Context
		val rowOff = ctxOff.manifest.rows.first { it.key == ContextBudget.PartKey.LINKED }
		assertEquals(0, rowOff.tokens, "关闭后 manifest 勾选段必须归零")

		// 没有勾连 / 条目已删：整段不出现（绝不塞占位文本）
		val bodiesNone = mutableListOf<JSONObject>()
		val loopNone = ToolLoop(capturing(bodiesNone), ex, linkedResolver = resolver)
		loopNone.run(agent(), "s1", "随便聊聊", linked = listOf(LinkedRef("memory", "已删除的"))).collect { }
		val sysNone = bodiesNone.first().getJSONArray("messages").getJSONObject(0).optString("content")
		assertTrue(!sysNone.contains("本轮勾选的上下文"), "解析不到时不能出现勾选段：$sysNone")
	}

	@Test
	fun `worker summarizer produces summary tier event and rewritten request`() = runBlocking {
		val store = tmpStore()
		val ex = executor(store)
		val bodies = mutableListOf<JSONObject>()
		val script = mutableListOf<Flow<StreamEvent>>(textRound("收到"))
		val provider = object : DualSlotProvider(ProviderClient(), SlotConfig("https://x/v1", "m", key = "k")) {
			override fun streamMain(body: JSONObject): Flow<StreamEvent> {
				bodies += body
				return if (script.isEmpty()) flowOf(StreamEvent.Finished(null)) else script.removeAt(0)
			}
		}
		var summarizerInput: List<ContextBudget.Message>? = null
		// 小预算：12 条 1500 字消息（每条 < maxCharsPerTurn/2 → micro 压不动）必然越过 trig
		// 落到 SUMMARY 层——单条长消息会被 micro 先吃掉触发条件，测不到摘要层。
		// maxTokens=600：DEFAULT_SYSTEM 自 2026-12-11 起带【内嵌组件协议】(~600 字 ≈ 400+ tokens)，
		// 200 的预算会被 system 段直接吃爆、micro 把 middle 折掉 → 摘要层永远不触发（真回归抓过）。
		val tinyCfg = ContextBudget.Config(
			// 显式覆盖工具 schema tokens（否则默认注入上万 → 摘要后仍超 trig，Tier2 必然把摘要折掉）
			maxTokens = 600, triggerRatio = 0.95, minTokensBeforeCompaction = 10, head = 2, tail = 2,
			toolTokens = 1,
		)
		val db = io.github.m0use001.planability.desktop.core.db.AiDbFactory.open(
			java.nio.file.Files.createTempDirectory("seshist-sum").resolve("ai.db")
		)
		val sh = SessionHistory(db)
		// 头尾留短消息（head/tail=2 原样保留）：摘要后 total 必须落到 trig 以下，
		// 否则 Tier2 fold 会把【前情摘要】再折掉——这正是 FOLD 兜底的真实语义
		sh.append(
			"s_sum", (1..12).map { i ->
				val body = if (i in 3..10) "历".repeat(1500) else "短$i"
				ContextBudget.Message(role = "user", content = "轮次$i：$body")
			}
		)
		val loop = ToolLoop(
			provider, ex, budgetConfig = tinyCfg, sessionHistory = sh,
			summarizer = { middle -> summarizerInput = middle; "做过：问过长问题并收到确认" },
		)
		val events = mutableListOf<ToolLoop.TurnEvent>()
		loop.run(agent(), "s_sum", "新一句").collect { events += it }

		assertTrue(summarizerInput!!.isNotEmpty(), "摘要器必须拿到 middle 段（不是整个 history）")
		val compacted = events.filterIsInstance<ToolLoop.TurnEvent.Compacted>()
		assertTrue(compacted.any { it.tier == "summary" }, "必须发 SUMMARY 档压缩事件：${compacted.map { it.tier }}")
		val sysText = bodies.first().getJSONArray("messages").getJSONObject(0).optString("content")
		val userMsgs = (0 until bodies.first().getJSONArray("messages").length())
			.map { bodies.first().getJSONArray("messages").getJSONObject(it) }
			.filter { it.optString("role") != "system" }
		assertTrue(userMsgs.any { it.optString("content").contains("【前情摘要】做过：") },
			"请求里必须换成【前情摘要】消息：$userMsgs")
		assertTrue(events.last() is ToolLoop.TurnEvent.Done)
	}
}
