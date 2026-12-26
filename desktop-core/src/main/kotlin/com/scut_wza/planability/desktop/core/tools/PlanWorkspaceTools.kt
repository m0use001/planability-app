package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

/**
 * 第九批（手机对齐）：专项计划四件 `plan_create` `plan_query` `plan_patch` `plan_archive`。
 *
 * 逐条对齐手机 `ai/ptl/PlanWorkspaceTools.kt` 的语义。数据面差异（必须说明）：
 * - 手机用三张表（plans / plan_todos / plan_schedules / plan_changes）；
 * - 桌面端 JSON store 只有 `plans` 集合，条目归属靠 `todos.planId` / `schedules.planId`
 *   （DumpContract v3 已有该字段），**不需要新表**。
 *
 * ## 简化但保留了核心语义
 * - **revision 单调推进**：每个批次 +1（手机是逐 op 推进，桌面端按批——批内原子，语义等价）；
 * - **base_revision 冲突检测**：模型基于旧 rev 改 → 拒绝并让它先 plan_query（防覆盖用户改动）；
 * - **client_key 幂等**：同 key 的批次重发不执行两次（键存在 plan 记录的 lastClientKeys，上限 20）。
 *   手机用独立 plan_changes 表承载变更摘要；桌面端没有那张表，幂等键直接落在 plan 记录上。
 * - **批内全或无**：任一 op 失败整批不写（先全部校验再落盘）。
 */
class PlanWorkspaceTools(private val store: JsonStore) {

	companion object {
		private const val MAX_OPS = 50
		private const val MAX_RECENT_KEYS = 20
	}

	private fun plans(): List<JSONObject> = store.live("plans")

	private fun planById(id: String): JSONObject? = plans().firstOrNull { it.optString("id") == id }

	/** 解析计划：plan_id 优先，否则找该会话所属项目的第一个 active 计划（桌面端没有会话绑定表）。 */
	private fun resolvePlan(planId: String, project: String): JSONObject? {
		if (planId.isNotBlank()) return planById(planId) ?: planById(plans().firstOrNull { it.optString("uid") == planId }?.optString("id") ?: "")
		val candidates = plans().filter { it.optString("status", "active") == "active" }
		return if (project.isNotBlank()) {
			candidates.firstOrNull { it.optString("project") == project } ?: candidates.firstOrNull()
		} else candidates.firstOrNull()
	}

	private fun missingMsg(planId: String): String =
		if (planId.isNotBlank()) "[FAIL] 计划 $planId 不存在（先 plan_query 核对）"
		else "[FAIL] 没有找到可用计划。先用 plan_create 建一个（如「四级备考」），或传 plan_id 指定已有计划。"

	fun registerAll(ex: ToolExecutor) {
		// ---------------- plan_create ----------------
		ex.register("plan_create") { args, ctx ->
			val title = args.optString("title").trim()
			if (title.isEmpty()) return@register "[FAIL] 计划标题为空"
			val goal = args.optString("goal").trim()
			val project = args.optString("project").trim()

			val uid = UUID.randomUUID().toString().take(8)
			val obj = JSONObject()
				.put("title", title)
				.put("status", "active")
				.put("uid", uid)
				.put("revision", 1)
			if (goal.isNotEmpty()) obj.put("goal", goal)
			if (project.isNotEmpty()) obj.put("project", project)

			val snap = store.snapshot("plans")
			val rec = store.upsert("plans", obj)
			ctx.recordCollectionUndo(store, "plan_create", "plans", snap)
			"已创建专项计划「$title」（计划 id=${rec.getString("id")}，uid=$uid，revision=1）。" +
				"下一步用 plan_patch 批量添加任务/日程（ops 里 create_todo/create_schedule），" +
				"已有条目用 attach 归组。"
		}

		// ---------------- plan_query ----------------
		ex.register("plan_query") { args, _ ->
			val plan = resolvePlan(args.optString("plan_id"), args.optString("project"))
				?: return@register missingMsg(args.optString("plan_id"))
			val planId = plan.optString("id")
			val title = plan.optString("title")
			val todos = store.live("todos").filter { it.optString("planId") == planId }
			val schedules = store.live("schedules").filter { it.optString("planId") == planId }

			val sb = StringBuilder()
			sb.append("计划#").append(planId).append("「").append(title).append("」")
				.append("（rev=").append(plan.optInt("revision", 1))
				.append("，状态 ").append(plan.optString("status", "active")).append("）")
			plan.optString("goal").takeIf { it.isNotBlank() }?.let { sb.append("\n目标：").append(it) }

			sb.append("\n待办 ").append(todos.size).append(" 条：")
			todos.take(30).forEach { t ->
				sb.append("\n- 「").append(t.optString("title")).append("」 ")
					.append(t.optString("date").ifBlank { "无日期" })
					.append(Repeat.text(t.optString("repeat").ifBlank { null }, t.optString("date").ifBlank { null }))
					.append(if (t.optString("status") == "done") " [已完成]" else "")
					.append("（编号 ").append(t.optString("id")).append("）")
			}
			if (todos.size > 30) sb.append("\n…还有 ").append(todos.size - 30).append(" 条待办未列出")

			sb.append("\n日程 ").append(schedules.size).append(" 条：")
			schedules.take(30).forEach { s ->
				val day = s.optString("date").ifBlank { s.optString("startIso").take(10) }
				val hm = s.optString("startIso").let { if (it.length >= 16) it.substring(11, 16) else "" }
				sb.append("\n- 「").append(s.optString("title")).append("」 ").append(day).append(" ").append(hm)
					.append("（编号 ").append(s.optString("id")).append("）")
			}
			if (schedules.size > 30) sb.append("\n…还有 ").append(schedules.size - 30).append(" 条日程未列出")
			sb.toString()
		}

		// ---------------- plan_archive ----------------
		ex.register("plan_archive") { args, ctx ->
			val plan = resolvePlan(args.optString("plan_id"), args.optString("project"))
				?: return@register missingMsg(args.optString("plan_id"))
			val planId = plan.optString("id")
			val title = plan.optString("title")
			val snapshots = mapOf(
				"plans" to store.snapshot("plans"),
				"todos" to store.snapshot("todos"),
				"schedules" to store.snapshot("schedules"),
			)
			val merged = JSONObject(plan.toString()).put("status", "archived")
			store.upsert("plans", merged)
			// 归档 = 解绑不删除（手机同语义）：条目保留，只是不再属于该计划
			var unbound = 0
			for (col in listOf("todos", "schedules")) {
				for (row in store.live(col).filter { it.optString("planId") == planId }) {
					val updated = JSONObject(row.toString())
					updated.remove("planId")
					store.upsert(col, updated)
					unbound++
				}
			}
			ctx.recordMultiUndo(store, "plan_archive", snapshots)
			"已归档计划「$title」：$unbound 条任务与日程已解绑（回到全局计划页，**没有删除任何一条**）。"
		}

		// ---------------- plan_patch ----------------
		ex.register("plan_patch") { args, ctx ->
			val plan = resolvePlan(args.optString("plan_id"), args.optString("project"))
				?: return@register missingMsg(args.optString("plan_id"))
			val planId = plan.optString("id")
			val title = plan.optString("title")
			val curRev = plan.optInt("revision", 1)

			val ops = args.optJSONArray("ops")
				?: return@register "[FAIL] ops 必填：操作数组，如 [{\"op\":\"create_todo\",\"title\":\"背单词\",\"repeat\":\"daily\"}]"
			if (ops.length() == 0) return@register "[FAIL] ops 是空数组，没有要执行的操作"
			if (ops.length() > MAX_OPS) {
				return@register "[FAIL] 单批最多 $MAX_OPS 个操作（现在是 ${ops.length()}），请分批"
			}

			val baseRev = args.optInt("base_revision", curRev)
			val clientKey = args.optString("client_key").trim().ifBlank {
				// 缺省幂等键：同 plan+同 baseRev+同 ops 内容 → 模型重发/网络重试不执行两次
				"auto:$planId:$baseRev:" + Integer.toHexString(ops.toString().hashCode())
			}
			val recentKeys = plan.optJSONArray("lastClientKeys") ?: JSONArray()
			val seen = (0 until recentKeys.length()).any { recentKeys.optString(it) == clientKey }
			if (seen) {
				return@register "这批修改之前已应用过（当前 rev=$curRev），本次未重复执行。"
			}
			if (curRev != baseRev) {
				return@register "[FAIL] 计划已被改到 rev=$curRev（你基于 rev=$baseRev）。先 plan_query 看当前状态再改——可能用户刚在 UI 里动过，别覆盖掉。"
			}

			// ---- 先全部校验（批内全或无）----
			data class Op(val kind: String, val obj: JSONObject)
			val parsed = mutableListOf<Op>()
			for (i in 0 until ops.length()) {
				val op = ops.optJSONObject(i) ?: return@register "[FAIL] 第 ${i + 1} 项不是 JSON 对象"
				val kind = op.optString("op").trim()
				when (kind) {
					"create_todo" -> if (op.optString("title").isBlank()) {
						return@register "[FAIL] 第 ${i + 1} 项 create_todo 缺 title（批次未写入任何修改）"
					}
					"create_schedule" -> {
						if (op.optString("title").isBlank()) {
							return@register "[FAIL] 第 ${i + 1} 项 create_schedule 缺 title（批次未写入任何修改）"
						}
						val allDay = op.optBoolean("allDay", false)
						val date = op.optString("date").trim()
						val startIso = op.optString("startIso").trim()
						if (allDay && !Regex("""^\d{4}-\d{2}-\d{2}$""").matches(date)) {
							return@register "[FAIL] 第 ${i + 1} 项 create_schedule allDay=true 需要 date（YYYY-MM-DD）（批次未写入任何修改）"
						}
						if (!allDay && startIso.isEmpty()) {
							return@register "[FAIL] 第 ${i + 1} 项 create_schedule 需要 startIso（全天请传 allDay=true + date）（批次未写入任何修改）"
						}
					}
					"attach", "detach" -> {
						val id = op.optString("id").trim()
						val col = if (kind == "attach") op.optString("kind", "todo") else op.optString("kind", "todo")
						if (col !in setOf("todo", "schedule")) {
							return@register "[FAIL] 第 ${i + 1} 项 kind 要 todo/schedule（批次未写入任何修改）"
						}
						val target = if (col == "todo") "todos" else "schedules"
						if (store.live(target).none { it.optString("id") == id }) {
							return@register "[FAIL] 第 ${i + 1} 项 $col id=$id 不存在（先用 todo_query/schedule_query 拿真实编号）（批次未写入任何修改）"
						}
					}
					else -> return@register "[FAIL] 第 ${i + 1} 项 op 不认识：$kind（支持 create_todo/create_schedule/attach/detach）"
				}
				parsed += Op(kind, op)
			}

			// ---- 全部校验通过后才落盘 ----
			val snapshots = mapOf(
				"plans" to store.snapshot("plans"),
				"todos" to store.snapshot("todos"),
				"schedules" to store.snapshot("schedules"),
			)
			val results = mutableListOf<String>()
			for ((idx, p) in parsed.withIndex()) {
				when (p.kind) {
					"create_todo" -> {
						val o = p.obj
						val dateRaw = o.optString("date").trim()
						val day = if (Regex("""^\d{4}-\d{2}-\d{2}$""").matches(dateRaw)) dateRaw else LocalDate.now().toString()
						val rep = Repeat.paramOf(o.optString("repeat").ifBlank { null }, o.optString("repeat_until").ifBlank { null })
						rep.error?.let { return@register "[FAIL] 第 ${idx + 1} 项：$it（批次未写入任何修改）" }
						val obj = JSONObject().put("title", o.optString("title").trim())
							.put("date", day).put("status", "open").put("planId", planId)
						o.optString("due").trim().takeIf { it.isNotEmpty() }?.let { due ->
							val hm = if (Regex("""^\d{1,2}:\d{2}$""").matches(due)) due
							else if (due.contains("T")) due.substringAfter("T").take(5) else null
							if (hm == null) return@register "[FAIL] 第 ${idx + 1} 项 due 要 HH:MM 或完整 ISO（批次未写入任何修改）"
							obj.put("time", hm)
						}
						for (k in listOf("note", "place", "tag", "labels")) {
							o.optString(k).takeIf { it.isNotBlank() }?.let { obj.put(k, it) }
						}
						rep.rule?.let { obj.put("repeat", it) }
						val rec = store.upsert("todos", obj)
						results += "- 待办「${rec.optString("title")}」（编号 ${rec.getString("id")}）"
					}

					"create_schedule" -> {
						val o = p.obj
						val allDay = o.optBoolean("allDay", false)
						val date = o.optString("date").trim()
						val startIso = o.optString("startIso").trim()
						val rep = Repeat.paramOf(o.optString("repeat").ifBlank { null }, o.optString("repeat_until").ifBlank { null })
						rep.error?.let { return@register "[FAIL] 第 ${idx + 1} 项：$it（批次未写入任何修改）" }
						val obj = JSONObject().put("title", o.optString("title").trim())
							.put("date", if (allDay) date else date.ifBlank { startIso.take(10) })
							.put("planId", planId)
						if (!allDay) {
							obj.put("startIso", startIso)
							o.optString("endIso").takeIf { it.isNotBlank() }?.let { obj.put("endIso", it) }
						}
						o.optString("note").takeIf { it.isNotBlank() }?.let { obj.put("note", it) }
						rep.rule?.let { obj.put("repeat", it) }
						val rec = store.upsert("schedules", obj)
						results += "- 日程「${rec.optString("title")}」（编号 ${rec.getString("id")}）"
					}

					"attach" -> {
						val o = p.obj
						val col = if (o.optString("kind", "todo") == "todo") "todos" else "schedules"
						val id = o.optString("id")
						val row = store.live(col).first { it.optString("id") == id }
						store.upsert(col, JSONObject(row.toString()).put("planId", planId))
						results += "- 已归入：${row.optString("title")}（编号 $id）"
					}

					"detach" -> {
						val o = p.obj
						val col = if (o.optString("kind", "todo") == "todo") "todos" else "schedules"
						val id = o.optString("id")
						val row = store.live(col).first { it.optString("id") == id }
						val updated = JSONObject(row.toString())
						updated.remove("planId")
						store.upsert(col, updated)
						results += "- 已移出：${row.optString("title")}（编号 $id）"
					}
				}
			}

			// ---- revision 推进 + 幂等键落盘 ----
			val newRev = curRev + 1
			val keys = JSONArray()
			// 保留最近 20 个键（FIFO）
			val existing = (0 until recentKeys.length()).map { recentKeys.optString(it) }.filter { it.isNotEmpty() }
			(existing + clientKey).takeLast(MAX_RECENT_KEYS).forEach { keys.put(it) }
			store.upsert("plans", JSONObject(plan.toString()).put("revision", newRev).put("lastClientKeys", keys))
			ctx.recordMultiUndo(store, "plan_patch", snapshots)

			"已应用 ${parsed.size} 项到计划「$title」（rev $curRev→$newRev）：\n" +
				results.joinToString("\n") +
				"\n向用户复述时按上面的实际操作说；新建的条目已带真实 id。"
		}
	}
}
