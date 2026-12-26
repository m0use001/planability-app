package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * P0 代表工具执行体（12 个），**行为与文案逐条对齐** Electron
 * `ai/tools.ts` 的同名工具（对账门见 `ToolParityTest`）。
 *
 * 选这 12 个的理由：覆盖「读（schedule/todo/memory/data）+ 写（schedule/todo/note/memory）
 * + 时间（now）+ 删除（软删）」四类语义，是工具层的最小完整切片。
 */
class CoreTools(private val store: JsonStore) {

	private val fDate = DateTimeFormatter.ofPattern("M月d日")

	private fun today(): String = LocalDate.now().toString()

	/**
	 * priority 归一：shared schema（唯一契约真源）声明为 string "high/normal/low"，
	 * 落库是 int 1/2/3——模型按 schema 传 "high" 曾被 [FAIL] 拒（契约漂移，2026-12-09
	 * 真模型 e2e 实锤：LFM2.5 两次重试同形同拒）。这里双收：int 1..3 直通，字符串映射。
	 * 返回 null = 两边都不认（真正非法输入仍显式 FAIL，不静默吞）。
	 */
	private fun priorityOf(args: org.json.JSONObject): Int? {
		if (args.has("priority") && args.opt("priority") is Number) {
			val n = args.optInt("priority", -1)
			return if (n in 1..3) n else null
		}
		return when (args.optString("priority").trim().lowercase()) {
			"high", "高", "重要", "1" -> 1
			"normal", "中", "一般", "2" -> 2
			"low", "低", "不急", "3" -> 3
			else -> null
		}
	}

	/** 与 Electron fmtDate 同文案（M月D日）。 */
	private fun fmtDate(d: String?): String =
		if (d.isNullOrBlank()) "" else runCatching { LocalDate.parse(d).format(fDate) }.getOrDefault(d)

	/** 与 Electron localDay 同语义（本地日期 yyyy-MM-dd）。 */
	private fun localDay(d: LocalDate = LocalDate.now()): String = d.toString()

	private fun parseIso(s: String): ZonedDateTime? =
		runCatching { ZonedDateTime.parse(s) }.getOrNull()
			?: runCatching { LocalDateTime.parse(s).atZone(java.time.ZoneId.systemDefault()) }.getOrNull()

	// ---------------- 注册 ----------------

	fun registerAll(ex: ToolExecutor) {
		// ---- 时间：模型算相对日期前必须先查 ----
		ex.register("now") { _, _ ->
			val d = LocalDate.now()
			val week = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")[d.dayOfWeek.value - 1]
			"$d $week"
		}

		// ---- 日程读 ----
		ex.register("schedule_query") { args, _ ->
			val all = store.live("schedules")
			val t = today()
			val weekEnd = LocalDate.now().plusDays(7).toString()
			val range = args.optString("range", "today")
			val limit = args.optInt("limit", 50)
			val rows = mutableListOf<Pair<String, JSONObject>>()
			val bound = if (range == "today") t else weekEnd
			for (s in all) {
				val d = s.optString("date").ifBlank { s.optString("startIso").take(10) }
				if (range == "all") { rows += d to s; continue }
				val repeatStr = s.optString("repeat").ifBlank { null }
				val rule = repeatStr?.let { Repeat.parse(it) }
				if (rule != null && rule.repeats && d.isNotBlank()) {
					Repeat.occurrences(rule, d, t, bound).forEach { od -> rows += od to s }
					continue
				}
				val hit = if (range == "today") d == t else d >= t && d <= weekEnd
				if (hit) rows += d to s
			}
			rows.sortedBy { it.first }.take(limit).joinToString("\n") { (d, s) ->
				val hm = if (s.optString("startIso").isNotEmpty()) s.optString("startIso").drop(11).take(5) else ""
				val note = s.optString("note").let { if (it.isNotBlank()) "（$it）" else "" }
				"${fmtDate(d)} $hm ${s.optString("title")}${Repeat.text(s.optString("repeat").ifBlank { null }, s.optString("date").ifBlank { null })}$note [${s.optString("id")}]"
			}.ifEmpty { "（无日程）" }
		}

		// ---- 日程写 ----
		ex.register("schedule_create") { args, ctx ->
			val allDay = args.optBoolean("allDay", false)
			val date = args.optString("date").trim()
			val startIso = args.optString("startIso").trim()
			if (allDay) {
				if (!Regex("""^\d{4}-\d{2}-\d{2}$""").matches(date)) return@register "[FAIL] allDay=true 需要 date（YYYY-MM-DD）。"
			} else {
				if (startIso.isEmpty()) return@register "[FAIL] 需要 startIso（完整 ISO，如 2026-11-04T15:00:00+08:00）；全天日程请传 allDay=true + date。"
				if (parseIso(startIso) == null) return@register "[FAIL] startIso 不是合法时间。"
			}
			val rep = Repeat.paramOf(
				args.optString("repeat").ifBlank { null },
				args.optString("repeat_until").ifBlank { null },
			)
			rep.error?.let { return@register "[FAIL] $it" }

			val obj = JSONObject()
				.put("title", args.optString("title"))
				.put("date", if (allDay) date else date.ifBlank { startIso.take(10) })
			if (!allDay) obj.put("startIso", startIso)
			if (!allDay && args.has("endIso") && args.optString("endIso").isNotBlank()) obj.put("endIso", args.optString("endIso"))
			args.optString("note").takeIf { it.isNotBlank() }?.let { obj.put("note", it) }
			args.optString("tag").takeIf { it.isNotBlank() }?.let { obj.put("tag", it) }
			args.optString("labels").takeIf { it.isNotBlank() }?.let { obj.put("labels", it) }
			rep.rule?.let { obj.put("repeat", it) }

			val snap = store.snapshot("schedules")
			val rec = store.upsert("schedules", obj)
			ctx.recordCollectionUndo(store, "schedule_create", "schedules", snap)
			val day = rec.optString("date").ifBlank { rec.optString("startIso").take(10) }
			"已创建${if (allDay) "全天" else ""}日程 ${rec.getString("id")}：${fmtDate(day)} ${rec.optString("title")}" +
				Repeat.text(rec.optString("repeat").ifBlank { null }, rec.optString("date").ifBlank { null })
		}

		// ---- 日程删 ----
		ex.register("schedule_delete") { args, ctx ->
			val id = args.optString("id")
			// 软删会原地给 JSONObject 打墓碑，快照必须在软删**之前**拍（recordCollectionUndo 内部会深拷贝）
			val snap = store.snapshot("schedules")
			if (store.softDelete("schedules", id)) {
				ctx.recordCollectionUndo(store, "schedule_delete", "schedules", snap)
				"已删除日程 $id"
			} else return@register "[FAIL] 未找到日程 $id（先用 schedule_query 拿真实编号）"
		}

		// ---- 待办读 ----
		ex.register("todo_query") { args, _ ->
			val all = store.live("todos")
			val status = args.optString("status", "open")
			val limit = args.optInt("limit", 50)
			all.filter {
				when (status) {
					"all" -> true
					"done" -> it.optString("status") == "done"
					else -> it.optString("status") != "done"
				}
			}.take(limit).joinToString("\n") { t ->
				val mark = if (t.optString("status") == "done") "✓" else "·"
				"$mark ${fmtDate(t.optString("date"))} ${t.optString("title")}" +
					Repeat.text(t.optString("repeat").ifBlank { null }, t.optString("date").ifBlank { null }) +
					" [${t.optString("id")}]"
			}.ifEmpty { "（无待办）" }
		}

		// ---- 待办写 ----
		ex.register("todo_create") { args, ctx ->
			val title = args.optString("title").trim()
			if (title.isEmpty()) return@register "[FAIL] 标题为空"
			val dateRaw = args.optString("date").trim()
			val date = if (Regex("""^\d{4}-\d{2}-\d{2}$""").matches(dateRaw)) dateRaw else today()
			val rep = Repeat.paramOf(
				args.optString("repeat").ifBlank { null },
				args.optString("repeat_until").ifBlank { null },
			)
			rep.error?.let { return@register "[FAIL] $it" }

			var time: String? = null
			val due = args.optString("due").trim()
			if (due.isNotEmpty()) {
				time = when {
					Regex("""^\d{1,2}:\d{2}$""").matches(due) -> due
					due.startsWith("T", ignoreCase = false).not() && Regex("""^\d{4}-\d{2}-\d{2}T""").containsMatchIn(due) -> due.drop(11).take(5)
					else -> null
				}
				if (time == null) return@register "[FAIL] due 要 HH:MM 或完整 ISO 时间。"
			}

			val obj = JSONObject().put("title", title).put("date", date).put("status", "open")
			time?.let { obj.put("time", it) }
			if (args.has("priority") && !args.isNull("priority")) {
				val p = priorityOf(args)
				if (p == null) return@register "[FAIL] priority 要 1（高）/2（中）/3（低），或 high/normal/low。"
				obj.put("priority", p)
			}
			for (k in listOf("note", "place", "tag", "labels")) {
				args.optString(k).takeIf { it.isNotBlank() }?.let { obj.put(k, it) }
			}
			rep.rule?.let { obj.put("repeat", it) }

			val snap = store.snapshot("todos")
			val rec = store.upsert("todos", obj)
			ctx.recordCollectionUndo(store, "todo_create", "todos", snap)
			"已创建待办 ${rec.getString("id")}：${fmtDate(rec.optString("date"))} ${rec.optString("title")}" +
				Repeat.text(rec.optString("repeat").ifBlank { null }, rec.optString("date").ifBlank { null })
		}

		// ---- 待办改 ----
		ex.register("todo_edit") { args, ctx ->
			val id = args.optString("id")
			val cur = store.live("todos").firstOrNull { it.optString("id") == id }
				?: return@register "[FAIL] 待办 id=$id 不存在"
			val rep = Repeat.paramOf(
				args.optString("repeat").ifBlank { null },
				args.optString("repeat_until").ifBlank { null },
			)
			rep.error?.let { return@register "[FAIL] $it" }
			val patch = JSONObject()
			for (k in listOf("title", "note", "place", "tag", "labels", "time")) {
				args.optString(k).takeIf { it.isNotBlank() }?.let { patch.put(k, it) }
			}
			val dateRaw = args.optString("date").trim()
			if (dateRaw.isNotEmpty()) {
				if (!Regex("""^\d{4}-\d{2}-\d{2}$""").matches(dateRaw)) {
					return@register "[FAIL] 日期要 YYYY-MM-DD（相对日期先用 now 换算）。"
				}
				patch.put("date", dateRaw)
			}
			val due = args.optString("due").trim()
			if (due.isNotEmpty()) {
				val hm = when {
					Regex("""^\d{1,2}:\d{2}$""").matches(due) -> due
					Regex("""^\d{4}-\d{2}-\d{2}T""").containsMatchIn(due) -> due.drop(11).take(5)
					else -> null
				} ?: return@register "[FAIL] due 要 HH:MM 或完整 ISO 时间。"
				patch.put("time", hm)
			}
			if (args.has("priority") && !args.isNull("priority") && args.optString("priority").isNotEmpty()) {
				val p = priorityOf(args)
				if (p == null) return@register "[FAIL] priority 要 1（高）/2（中）/3（低），或 high/normal/low。"
				patch.put("priority", p)
			}
			if (patch.length() == 0 && rep.rule == null && !rep.clear) {
				return@register "[FAIL] 没有任何要改的字段（至少传一个）。"
			}
			val merged = JSONObject(cur.toString())
			patch.keys().forEach { k -> merged.put(k, patch.get(k)) }
			rep.rule?.let { merged.put("repeat", it) }
			if (rep.clear) merged.remove("repeat")
			val snap = store.snapshot("todos")
			val rec = store.upsert("todos", merged)
			ctx.recordCollectionUndo(store, "todo_edit", "todos", snap)
			"已修改待办「${rec.optString("title")}」（编号 ${rec.getString("id")}）" +
				Repeat.text(rec.optString("repeat").ifBlank { null }, rec.optString("date").ifBlank { null })
		}

		// ---- 待办完成 ----
		ex.register("todo_complete") { args, ctx ->
			val id = args.optString("id")
			val cur = store.live("todos").firstOrNull { it.optString("id") == id }
				?: return@register "[FAIL] 待办 id=$id 不存在"
			val snap = store.snapshot("todos")
			val merged = JSONObject(cur.toString()).put("status", "done")
			store.upsert("todos", merged)
			ctx.recordCollectionUndo(store, "todo_complete", "todos", snap)
			"已完成待办「${cur.optString("title")}」"
		}

		// ---- 待办删 ----
		ex.register("todo_delete") { args, ctx ->
			val id = args.optString("id")
			val snap = store.snapshot("todos")
			if (store.softDelete("todos", id)) {
				ctx.recordCollectionUndo(store, "todo_delete", "todos", snap)
				"已删除待办 $id"
			} else return@register "[FAIL] 未找到待办 $id（先用 todo_query 拿真实编号）"
		}

		// ---- 笔记写 ----
		ex.register("note_create") { args, ctx ->
			val title = args.optString("title")
			val notebook = args.optString("notebook").trim()
			var notebookId: String? = null
			if (notebook.isNotEmpty()) {
				val nb = store.live("notebooks").firstOrNull { it.optString("name") == notebook }
					?: return@register "[FAIL] 没有叫「$notebook」的笔记本（用 notebook_list 查）"
				notebookId = nb.optString("id")
			}
			val obj = JSONObject()
				.put("title", title)
				.put("body", args.optString("body"))
			notebookId?.let { obj.put("notebookId", it) }
			val snap = store.snapshot("notes")
			val rec = store.upsert("notes", obj)
			ctx.recordCollectionUndo(store, "note_create", "notes", snap)
			"已创建笔记 ${rec.getString("id")}：${rec.optString("title")}"
		}

		// ---- 记忆读（打分：主题相关 + 新鲜度 + 重要度，与 Electron 同公式） ----
		ex.register("memory_search") { args, _ ->
			val q = args.optString("query").trim()
			if (q.isEmpty()) return@register "[FAIL] query 为空"
			val limit = args.optInt("limit", 5)
			val nowMs = System.currentTimeMillis()
			val terms = q.lowercase().split(Regex("""\s+""")).filter { it.isNotBlank() }
			val scored = store.live("memories").mapNotNull { m ->
				// 失效不删但不可见：memory_invalidate 打了 invalidAt 的条目不出现在搜索结果里
				if (m.has("invalidAt") && !m.isNull("invalidAt")) return@mapNotNull null
				val name = m.optString("name")
				val desc = m.optString("description")
				val body = m.optString("body")
				val hay = "$name $desc $body".lowercase()
				val hits = terms.count { hay.contains(it) }
				val relevance = if (terms.isEmpty()) 0.0 else hits.toDouble() / terms.size
				// 新鲜度：30 天半衰
				val updated = m.optLong("updatedAt", m.optLong("createdAt", 0))
				val ageDays = if (updated > 0) (nowMs - updated) / 86_400_000.0 else 365.0
				val freshness = 1.0 / (1.0 + ageDays / 30.0)
				val importance = m.optInt("importance", 1).coerceIn(1, 3) / 3.0
				val score = relevance * 0.6 + freshness * 0.25 + importance * 0.15
				if (score <= 0.0) null else Triple(m, score, relevance)
			}.sortedByDescending { it.second }.take(limit)
			if (scored.isEmpty()) return@register "（没有匹配的记忆）"
			scored.joinToString("\n") { (m, score, _) ->
				"${m.optString("name")}［${m.optString("type", "note")}］${score.toString().take(4)} ${m.optString("description")} [${m.optString("id")}]"
			}
		}

		// ---- 记忆写（同 name 即更新） ----
		ex.register("memory_add") { args, ctx ->
			val name = args.optString("name").trim()
			if (name.isEmpty()) return@register "[FAIL] name 为空"
			val existing = store.live("memories").firstOrNull { it.optString("name") == name }
			val obj = JSONObject()
				.put("name", name)
				.put("description", args.optString("description"))
				.put("body", args.optString("body"))
				.put("type", args.optString("type", "project"))
			existing?.let { obj.put("id", it.optString("id")); obj.put("createdAt", it.optLong("createdAt")) }
			val snap = store.snapshot("memories")
			val rec = store.upsert("memories", obj)
			ctx.recordCollectionUndo(store, "memory_add", "memories", snap)
			if (existing != null) "已更新记忆「$name」（编号 ${rec.getString("id")}）"
			else "已写入记忆「$name」（编号 ${rec.getString("id")}）"
		}

		// ---- 数据统计（D2：days 过滤 inited 于 updatedAt/createdAt） ----
		ex.register("data_history") { args, _ ->
			val type = args.optString("type", "all")
			val daysRaw = args.optInt("days", 0)
			val days: Int? = if (daysRaw >= 1) daysRaw.coerceAtMost(365) else null
			val cutoff = if (days == null) 0L else System.currentTimeMillis() - days * 86_400_000L
			fun recent(list: List<JSONObject>): List<JSONObject> =
				if (days == null) list else list.filter { x ->
					val t = x.optLong("updatedAt", x.optLong("createdAt", 0))
					t >= cutoff
				}
			val lines = mutableListOf<String>()
			if (days != null) lines += "只看最近 $days 天有更新的记录（缺省=全部历史）"
			if (type == "all" || type == "schedule") {
				val s = recent(store.live("schedules"))
				lines += "日程 ${s.size} 条，最近：${s.takeLast(3).joinToString("、") { it.optString("title") }.ifEmpty { "无" }}"
			}
			if (type == "all" || type == "todo") {
				val t = recent(store.live("todos"))
				lines += "待办 ${t.size} 条，最近：${t.takeLast(3).joinToString("、") { it.optString("title") }.ifEmpty { "无" }}"
			}
			if (type == "all" || type == "note") {
				val n = recent(store.live("notes"))
				lines += "笔记 ${n.size} 篇，最近：${n.takeLast(3).joinToString("、") { it.optString("title") }.ifEmpty { "无" }}"
			}
			if (type == "all" || type == "memory") {
				val m = recent(store.live("memories"))
				lines += "记忆 ${m.size} 条"
			}
			if (type == "all" || type == "project") {
				val p = recent(store.live("projects"))
				lines += "项目 ${p.size} 个"
			}
			lines.joinToString("\n")
		}
	}
}
