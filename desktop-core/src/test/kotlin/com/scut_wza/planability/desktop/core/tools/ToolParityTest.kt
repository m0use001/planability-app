package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * 工具层验收门（全部会红）：
 * 1. **契约对齐**：12 个代表工具都必须存在于 shared ToolDefs（契约单源），风险档与 Electron 一致；
 * 2. **同输入同输出**：同一批 fixture 数据上，12 个工具的返回与 Electron 版语义一致
 *    （关键文案/顺序/校验失败话术逐条钉）；
 * 3. **审批四档 E2E**：ro 全拒 / confirm 弹卡 / auto 放行业务写但 danger 仍卡 / full 放行写但 danger 仍卡；
 * 4. **审计**：执行（含被拒）都落 tools_audit.jsonl。
 *
 * 数据 fixture 用临时目录（不碰用户数据）。
 */
class ToolParityTest {

	private fun newStore(): JsonStore {
		val dir = Files.createTempDirectory("tool-parity").toFile()
		val store = JsonStore(dir)
		// fixture：两条日程（一条重复）、三条待办、一个笔记本、两条记忆
		store.upsert("schedules", JSONObject().put("title", "矩阵论").put("date", "2026-12-09").put("startIso", "2026-12-09T08:00:00+08:00"))
		store.upsert("schedules", JSONObject().put("title", "英语角").put("date", "2026-12-09").put("repeat", "weekly:3"))
		store.upsert("todos", JSONObject().put("title", "写作业").put("date", "2026-12-09").put("status", "open"))
		store.upsert("todos", JSONObject().put("title", "背单词").put("date", "2026-12-09").put("status", "done"))
		store.upsert("todos", JSONObject().put("title", "跑步").put("date", "2026-12-09").put("status", "open"))
		store.upsert("notebooks", JSONObject().put("name", "学习"))
		store.upsert("memories", JSONObject().put("name", "构建习惯").put("description", "用户偏好早上写代码").put("body", "早上效率高").put("type", "feedback").put("importance", 2))
		store.upsert("memories", JSONObject().put("name", "项目背景").put("description", "Planability 是本地优先").put("body", "离线").put("type", "project").put("importance", 3))
		return store
	}

	private fun executor(store: JsonStore, tier: String = "confirm", handler: ToolExecutor.ApprovalHandler? = null) =
		ToolExecutor(store, ApprovalPolicy(tier)).also { ex ->
			CoreTools(store).registerAll(ex)
			ex.setApprovalHandler(handler)
		}

	@Test
	fun `all twelve tools exist in shared contract with expected risk`() = runBlocking {
		val expected = mapOf(
			"now" to io.github.m0use001.planability.shared.Risk.AUTO,
			"schedule_query" to io.github.m0use001.planability.shared.Risk.AUTO,
			"schedule_create" to io.github.m0use001.planability.shared.Risk.CONFIRM,
			"schedule_delete" to io.github.m0use001.planability.shared.Risk.DANGER,
			"todo_query" to io.github.m0use001.planability.shared.Risk.AUTO,
			"todo_create" to io.github.m0use001.planability.shared.Risk.CONFIRM,
			"todo_edit" to io.github.m0use001.planability.shared.Risk.CONFIRM,
			"todo_complete" to io.github.m0use001.planability.shared.Risk.CONFIRM,
			"todo_delete" to io.github.m0use001.planability.shared.Risk.DANGER,
			"note_create" to io.github.m0use001.planability.shared.Risk.CONFIRM,
			"memory_search" to io.github.m0use001.planability.shared.Risk.AUTO,
			"memory_add" to io.github.m0use001.planability.shared.Risk.CONFIRM,
			"data_history" to io.github.m0use001.planability.shared.Risk.AUTO,
		)
		val store = newStore()
		val ex = executor(store)
		for ((name, risk) in expected) {
			val def = ToolCatalog.byName(name)
				?: throw AssertionError("工具 $name 不在 shared ToolDefs 里（契约单源被破坏）")
			assertEquals(risk, def.risk, "$name 风险档与 Electron/shared 不一致")
			assertTrue(name in ex.registeredNames(), "$name 缺执行体")
		}
		println("CONTRACT_OK registered=${ex.registeredNames().size} contract=${ex.contractNames().size} missing=${ex.missingImpls().size}")
	}

	@Test
	fun `read tools produce electron-identical output`() = runBlocking {
		val store = newStore()
		val ex = executor(store)

		// now：今天 日期 + 周X
		val now = ex.execute("now", JSONObject()).content
		assertTrue(Regex("""^\d{4}-\d{2}-\d{2} 周[一二三四五六日]$""").matches(now), "now 格式不对：$now")

		// schedule_query all：两条都在，格式 "M月D日 HH:MM 标题 [id]"
		val sq = ex.execute("schedule_query", JSONObject().put("range", "all")).content
		assertTrue(sq.contains("矩阵论") && sq.contains("英语角"), "all 视图要列全部日程：$sq")
		assertTrue(sq.contains("12月9日"), "日期要 fmtDate 成 M月D日：$sq")
		assertTrue(sq.contains("[重复:每周三]"), "重复日程要带重复短语：$sq")

		// todo_query open：只出未完成，✓ 只给 done（open 视图不含背单词）
		val tq = ex.execute("todo_query", JSONObject().put("status", "open")).content
		assertFalse(tq.contains("背单词"), "open 视图不该含已完成：$tq")
		assertTrue(tq.contains("写作业") && tq.contains("跑步"))
		val tqDone = ex.execute("todo_query", JSONObject().put("status", "done")).content
		assertTrue(tqDone.contains("✓ 12月9日 背单词"), "done 视图要 ✓ 前缀：$tqDone")

		// memory_search：关键词命中排序（name/desc/body 任一）
		val ms = ex.execute("memory_search", JSONObject().put("query", "习惯")).content
		assertTrue(ms.contains("构建习惯"), "命中记忆必须出现：$ms")
		// Electron 的公式是 relevance*0.6+freshness*0.25+importance*0.15，非零即入选
		// （重要性高的无关记忆也会以低分出现）——这里钉「命中项必须排第一」，不是「无关项必须消失」
		assertTrue(ms.lines().first().contains("构建习惯"), "命中项必须排第一：$ms")

		// data_history：计数如实
		val dh = ex.execute("data_history", JSONObject()).content
		assertTrue(dh.contains("日程 2 条") && dh.contains("待办 3 条"), "统计条数要如实：$dh")

		// 空态文案
		val empty = JsonStore(Files.createTempDirectory("tool-empty").toFile())
		val ex2 = executor(empty)
		assertEquals("（无日程）", ex2.execute("schedule_query", JSONObject()).content)
		assertEquals("（无待办）", ex2.execute("todo_query", JSONObject()).content)
	}

	@Test
	fun `write tools validate like electron and persist`() = runBlocking {
		val store = newStore()
		val ex = executor(store, tier = "full") // full：写免确认（danger 仍卡，本测试不删）

		// schedule_create 校验：缺 startIso 且非 allDay → FAIL
		val bad = ex.execute("schedule_create", JSONObject().put("title", "开会"))
		assertFalse(bad.ok); assertTrue(bad.content.contains("[FAIL] 需要 startIso"), bad.content)

		// allDay 需要合法 date
		val bad2 = ex.execute("schedule_create", JSONObject().put("title", "开会").put("allDay", true).put("date", "12/09"))
		assertTrue(bad2.content.contains("[FAIL] allDay=true 需要 date"), bad2.content)

		// 正常创建
		val ok = ex.execute(
			"schedule_create",
			JSONObject().put("title", "组会").put("allDay", true).put("date", "2026-12-11"),
		)
		assertTrue(ok.ok, ok.content)
		assertTrue(store.live("schedules").any { it.optString("title") == "组会" }, "必须真落库")

		// todo_create：priority 越界要 FAIL
		val badP = ex.execute("todo_create", JSONObject().put("title", "x").put("priority", 9))
		assertTrue(badP.content.contains("[FAIL] priority 要 1"), badP.content)

		// todo_edit：无字段可改要 FAIL
		val badE = ex.execute("todo_edit", JSONObject().put("id", store.live("todos").first().getString("id")))
		assertTrue(badE.content.contains("[FAIL] 没有任何要改的字段"), badE.content)

		// todo_complete：状态真的变 done
		val todoId = store.live("todos").first { it.optString("status") == "open" }.getString("id")
		val cmp = ex.execute("todo_complete", JSONObject().put("id", todoId))
		assertTrue(cmp.ok, cmp.content)
		assertEquals("done", store.load("todos").first { it.getString("id") == todoId }.optString("status"))

		// note_create：不存在的笔记本要 FAIL 且指出工具名
		val badNb = ex.execute("note_create", JSONObject().put("title", "x").put("notebook", "没有这本"))
		assertTrue(badNb.content.contains("notebook_list"), badNb.content)

		// memory_add：同 name 更新而不是新增
		val before = store.live("memories").size
		ex.execute("memory_add", JSONObject().put("name", "构建习惯").put("description", "已改").put("body", "b"))
		assertEquals(before, store.live("memories").size, "同 name 必须是更新不是新增")
		assertEquals("已改", store.live("memories").first { it.optString("name") == "构建习惯" }.optString("description"))
	}

	/** 审批四档 E2E（用户要求：ro 全拒 / confirm 弹卡 / auto·full 放行写但 danger 仍卡）。 */
	@Test
	fun `four approval tiers behave as specified`() = runBlocking {
		// ---- ro：所有写都直接拒，连审批回调都不该被叫到 ----
		run {
			var asked = 0
			val store = newStore()
			val ex = executor(store, tier = "ro") { asked++; ToolExecutor.Decision.ALLOW_ONCE }
			val r = ex.execute("todo_create", JSONObject().put("title", "ro 不该写进去"))
			assertTrue(r.denied, "ro 档写操作必须拒：${r.content}")
			assertTrue(r.content.contains("计划模式（只读）"), r.content)
			assertEquals(0, asked, "ro 是拒绝不是弹卡")
			assertTrue(store.live("todos").none { it.optString("title") == "ro 不该写进去" }, "ro 档绝不能落库")
			// 读照常
			assertTrue(ex.execute("todo_query", JSONObject()).ok, "ro 档读操作必须放行")
		}

		// ---- confirm：写要弹卡；拒绝则不落库 ----
		run {
			var asked = 0
			val store = newStore()
			val ex = executor(store, tier = "confirm") { asked++; ToolExecutor.Decision.DENY }
			val r = ex.execute("todo_create", JSONObject().put("title", "confirm 拒绝掉"))
			assertTrue(r.denied, r.content)
			assertEquals(1, asked, "confirm 档写操作必须弹一次卡")
			assertTrue(store.live("todos").none { it.optString("title") == "confirm 拒绝掉" })
			// 用户允许后落库
			val ex2 = executor(store, tier = "confirm") { ToolExecutor.Decision.ALLOW_ONCE }
			val r2 = ex2.execute("todo_create", JSONObject().put("title", "confirm 允许了"))
			assertTrue(r2.ok, r2.content)
			assertTrue(store.live("todos").any { it.optString("title") == "confirm 允许了" })
		}

		// ---- auto：业务写免确认；danger 仍弹 ----
		run {
			var asked = 0
			val store = newStore()
			val ex = executor(store, tier = "auto") { asked++; ToolExecutor.Decision.DENY }
			// todo_create 在 auto 白名单 → 不弹卡直接过
			val r = ex.execute("todo_create", JSONObject().put("title", "auto 直接过"))
			assertTrue(r.ok, r.content)
			assertEquals(0, asked, "auto 档白名单内的业务写不该弹卡")
			// 白名单外的写 → 要弹。P0 的 12 个 confirm 写都在默认白名单里，
			// 所以这里用「空白名单」的 policy 直接验证机制本身（不依赖具体工具名单）。
			val exStrict = ToolExecutor(store, ApprovalPolicy("auto", emptySet())).also { e ->
				CoreTools(store).registerAll(e)
				e.setApprovalHandler { asked++; ToolExecutor.Decision.DENY }
			}
			exStrict.execute("note_create", JSONObject().put("title", "auto 要弹"))
			assertEquals(1, asked, "auto 档白名单外的写必须弹卡")
			// danger 必弹且拒绝后不删
			val id = store.live("todos").first().getString("id")
			val del = ex.execute("todo_delete", JSONObject().put("id", id))
			assertTrue(del.denied, "auto 档 danger 必须弹卡后才可能执行")
			assertEquals(2, asked, "danger 必须弹卡")
			assertTrue(store.live("todos").any { it.getString("id") == id }, "被拒的删除不能生效")
		}

		// ---- full：写免确认；danger 仍弹；且 danger 不吃「总是允许」----
		run {
			var asked = 0
			var lastDanger: Boolean? = null
			val store = newStore()
			val ex = executor(store, tier = "full") { req ->
				asked++; lastDanger = req.danger
				ToolExecutor.Decision.ALLOW_SESSION
			}
			assertTrue(ex.execute("note_create", JSONObject().put("title", "full 直接过")).ok)
			assertEquals(0, asked, "full 档普通写不该弹卡")
			val id = store.live("todos").first().getString("id")
			assertTrue(ex.execute("todo_delete", JSONObject().put("id", id)).ok, "允许后 danger 执行")
			assertEquals(1, asked, "full 档 danger 仍然必须弹卡")
			assertEquals(true, lastDanger, "danger 请求的 danger 标记必须是 true")
			// 第二条 danger 仍要弹（ALLOW_SESSION 不覆盖 danger）
			val id2 = store.live("todos").first().getString("id")
			ex.execute("todo_delete", JSONObject().put("id", id2))
			assertEquals(2, asked, "danger 不吃「本会话总是允许」")
		}
	}

	@Test
	fun `no handler fails closed and everything is audited`() = runBlocking {
		val store = newStore()
		val ex = executor(store, tier = "confirm", handler = null)
		val r = ex.execute("todo_create", JSONObject().put("title", "无审批通道"))
		assertTrue(r.denied, "没有审批通道时写操作必须 fail closed")
		assertTrue(r.content.contains("没有审批通道"), r.content)

		// 审计：成功与被拒都有行
		val auditFile = java.io.File(store.auditPathForTest())
		val lines = auditFile.readLines(Charsets.UTF_8)
		assertTrue(lines.isNotEmpty(), "审计文件必须有内容")
		val denied = lines.map { JSONObject(it) }.filter { it.getString("tool") == "todo_create" }
		assertTrue(denied.isNotEmpty() && denied.all { !it.getBoolean("ok") }, "被拒调用审计 ok=false：$lines")
	}
}
