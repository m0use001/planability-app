package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 生活/系统域工具执行体（第二批，逐条对齐 Electron `ai/life-tools.ts` + `plan-tools.ts`）。
 *
 * 10 个：`focus_query` `focus_add` `checkin_query` `checkin_add` `weekly_query`
 * `trash_query` `trash_restore` `notebook_list` `notebook_create` `note_edit` `note_delete`。
 *
 * 数据面：
 * - `focus.json`：`[{at, seconds, completed?}]`，与主进程专注计时器**共用同一份**
 *   （IPC.focusLog 同形状；旧记录无 completed 字段按完成计）；
 * - `checkins.json`：打卡记录（todoId/at/kind/value/text/tags/unit）；
 * - 其余走 JsonStore 的 11 集合。
 *
 * 与手机的有意分歧（Electron 已记，本端照抄）：`weekly_query` 在桌面端是**按库统计口径**
 * （没有 LLM 周小结存档），回复里必须标明这一点——不能假装有。
 */
class LifeTools(private val store: JsonStore, private val dataDir: File) {

	private val focusFile: File get() = File(dataDir, "focus.json")
	private val checkinFile: File get() = File(dataDir, "checkins.json")

	private val fDate = DateTimeFormatter.ofPattern("M月d日")
	private fun fmtDate(d: String?): String =
		if (d.isNullOrBlank()) "" else runCatching { LocalDate.parse(d).format(fDate) }.getOrDefault(d)

	private fun localDayOf(atMs: Long): String =
		Instant.ofEpochMilli(atMs).atZone(ZoneId.systemDefault()).toLocalDate().toString()

	private fun today(): String = LocalDate.now().toString()

	// ---------------- focus.json ----------------

	private fun readFocus(): List<JSONObject> {
		if (!focusFile.exists()) return emptyList()
		return try {
			val arr = JSONArray(focusFile.readText(Charsets.UTF_8))
			(0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
		} catch (_: Exception) {
			emptyList()
		}
	}

	private fun writeFocus(entries: List<JSONObject>) {
		dataDir.mkdirs()
		val arr = JSONArray()
		// 上限 500 条（与 Electron slice(-500) 一致）
		entries.takeLast(500).forEach { arr.put(it) }
		focusFile.writeText(arr.toString(1), Charsets.UTF_8)
	}

	// ---------------- checkins.json ----------------

	private fun readCheckins(): List<JSONObject> {
		if (!checkinFile.exists()) return emptyList()
		return try {
			val arr = JSONArray(checkinFile.readText(Charsets.UTF_8))
			(0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
		} catch (_: Exception) {
			emptyList()
		}
	}

	private fun writeCheckins(rows: List<JSONObject>) {
		dataDir.mkdirs()
		val arr = JSONArray()
		rows.forEach { arr.put(it) }
		checkinFile.writeText(arr.toString(1), Charsets.UTF_8)
	}

	// ---------------- 注册 ----------------

	fun registerAll(ex: ToolExecutor) {
		// ---- focus ----
		ex.register("focus_query") { args, _ ->
			val days = (args.optInt("days", 7).takeIf { it > 0 } ?: 7).coerceIn(1, 90)
			val sessions = readFocus()
			val todayKey = today()
			val fromKey = LocalDate.now().minusDays((days - 1).toLong()).toString()
			val totalMin = Math.round(sessions.sumOf { (it.optDouble("seconds", 0.0)).toLong() } / 60.0).toInt()
			val completed = sessions.count { it.optBoolean("completed", true) }
			val inWindow = sessions.filter { s ->
				val dk = localDayOf(s.optLong("at", 0))
				dk >= fromKey && dk <= todayKey
			}
			if (inWindow.isEmpty()) {
				return@register "最近 $days 天没有专注记录（累计：$totalMin 分钟，完成 $completed 次）"
			}
			val byDay = inWindow.groupBy { localDayOf(it.optLong("at", 0)) }
			val lines = byDay.entries.sortedByDescending { it.key }.map { (dk, ss) ->
				val min = Math.round(ss.sumOf { it.optDouble("seconds", 0.0) } / 60.0).toInt()
				val done = ss.count { it.optBoolean("completed", true) }
				"  $dk：$min 分钟 × ${ss.size} 次（完成 $done）"
			}
			"最近 $days 天的专注：\n${lines.joinToString("\n")}\n累计 $totalMin 分钟，完成 $completed 次"
		}

		ex.register("focus_add") { args, _ ->
			val min = args.optInt("planned_min", 0)
			if (min <= 0 || min > 240) return@register "[FAIL] planned_min 要是 1-240 的分钟数"
			val completed = !(args.has("completed") && !args.optBoolean("completed", true))
			val sessions = readFocus().toMutableList()
			sessions += JSONObject()
				.put("at", System.currentTimeMillis())
				.put("seconds", min * 60)
				.put("completed", completed)
			writeFocus(sessions)
			"已补记一次专注：$min 分钟" + if (completed) "（完成）" else "（未完成）"
		}

		// ---- checkin ----
		ex.register("checkin_query") { args, _ ->
			val all = readCheckins()
			val tid = args.optString("todo_id").trim()
			if (tid.isNotEmpty()) {
				val todo = store.live("todos").firstOrNull { it.optString("id") == tid }
					?: return@register "[FAIL] 待办 id=$tid 不存在"
				val rows = all.filter { it.optString("todoId") == tid }.sortedByDescending { it.optLong("at", 0) }
				if (rows.isEmpty()) return@register "「${todo.optString("title")}」还没有打卡记录"
				return@register rows.take(30).joinToString("\n") { r ->
					val v = describeCheckinValue(r)
					"  ${localDayOf(r.optLong("at", 0))} $v"
				}
			}
			// 不带 id：按待办聚合
			if (all.isEmpty()) return@register "还没有任何打卡记录"
			val byTodo = all.groupBy { it.optString("todoId") }
			byTodo.entries.joinToString("\n") { (id, rows) ->
				val title = store.live("todos").firstOrNull { it.optString("id") == id }?.optString("title") ?: "（已删除的待办）"
				"「$title」：${rows.size} 条（最近 ${localDayOf(rows.maxOf { it.optLong("at", 0) })}）[编号 $id]"
			}
		}

		ex.register("checkin_add") { args, _ ->
			val todoId = args.optString("todo_id").trim()
			if (todoId.isEmpty()) return@register "[FAIL] 缺 todo_id"
			val todo = store.live("todos").firstOrNull { it.optString("id") == todoId }
				?: return@register "[FAIL] 待办 id=$todoId 不存在"
			val kind = args.optString("kind", "time").let {
				if (it in setOf("time", "number", "count", "text", "tags")) it else "time"
			}
			val dateRaw = args.optString("date").trim()
			val dateKey = if (Regex("""^\d{4}-\d{2}-\d{2}$""").matches(dateRaw)) dateRaw else today()
			val atMs = runCatching {
				LocalDate.parse(dateKey).atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
			}.getOrDefault(System.currentTimeMillis())

			val rec = JSONObject().put("todoId", todoId).put("at", atMs).put("kind", kind)
			when (kind) {
				"number", "count" -> {
					if (!args.has("value") || args.isNull("value")) {
						return@register "[FAIL] $kind 类型必须传 value"
					}
					rec.put("value", args.optDouble("value", 0.0))
				}
				"text" -> rec.put("text", args.optString("text"))
				"tags" -> rec.put("tags", args.optString("tags"))
				else -> rec.put("value", args.optDouble("value", 0.0))
			}
			args.optString("unit").takeIf { it.isNotBlank() }?.let { rec.put("unit", it) }

			val rows = readCheckins().toMutableList()
			rows += rec
			writeCheckins(rows)
			"已为「${todo.optString("title")}」补录一条打卡：${describeCheckinValue(rec)}"
		}

		// ---- weekly（桌面口径，必须标明） ----
		ex.register("weekly_query") { _, _ ->
			val cutoff = System.currentTimeMillis() - 7 * 86_400_000L
			fun recent(list: List<JSONObject>) = list.filter {
				it.optLong("updatedAt", it.optLong("createdAt", 0)) >= cutoff
			}
			val todos = recent(store.live("todos"))
			val done = todos.filter { it.optString("status") == "done" }
			val schedules = recent(store.live("schedules"))
			val notes = recent(store.live("notes"))
			val focus = readFocus().filter { it.optLong("at", 0) >= cutoff }
			val focusMin = Math.round(focus.sumOf { it.optDouble("seconds", 0.0) } / 60.0).toInt()
			listOf(
				"最近 7 天（统计口径；PC 端没有 LLM 周小结存档，手机端才有）：",
				"  待办：动了 ${todos.size} 条，其中完成 ${done.size} 条",
				"  日程：动了 ${schedules.size} 条" + if (schedules.isNotEmpty()) {
					"：" + schedules.takeLast(3).joinToString("、") { it.optString("title") }
				} else "",
				"  笔记：新建/更新 ${notes.size} 篇",
				"  专注：$focusMin 分钟（${focus.size} 次）",
			).joinToString("\n")
		}

		// ---- trash ----
		ex.register("trash_query") { _, _ ->
			fun trashed(name: String) = store.load(name).filter { it.has("deletedAt") && !it.isNull("deletedAt") }
			fun section(label: String, rows: List<JSONObject>, open: String, close: String): String? {
				if (rows.isEmpty()) return null
				return label + "：\n" + rows.takeLast(10).joinToString("\n") { r ->
					val day = localDayOf(r.optLong("deletedAt", 0))
					"  $open${r.optString("title")}$close（编号 ${r.optString("id")}，删于 $day）"
				}
			}
			val parts = listOfNotNull(
				section("待办", trashed("todos"), "「", "」"),
				section("日程", trashed("schedules"), "「", "」"),
				section("笔记", trashed("notes"), "《", "》"),
			)
			parts.joinToString("\n").ifEmpty { "回收站是空的" }
		}

		ex.register("trash_restore") { args, _ ->
			val kind = args.optString("kind").lowercase()
			val id = args.optString("id")
			val col = when (kind) {
				"todo" -> "todos"
				"schedule" -> "schedules"
				"note" -> "notes"
				else -> return@register "[FAIL] kind 要 todo/schedule/note。"
			}
			val item = store.load(col).firstOrNull { it.optString("id") == id }
				?: return@register "[FAIL] $kind id=$id 不存在"
			if (!item.has("deletedAt") || item.isNull("deletedAt")) {
				return@register "[FAIL]「${item.optString("title")}」不在回收站里（可能已恢复）"
			}
			// 去掉 deletedAt 即恢复（upsert 会重写整条）
			val restored = JSONObject(item.toString())
			restored.remove("deletedAt")
			store.upsert(col, restored)
			"已从回收站恢复（编号 $id）"
		}

		// ---- notebook ----
		ex.register("notebook_list") { _, _ ->
			val nbs = store.live("notebooks")
			val notes = store.live("notes")
			if (nbs.isEmpty()) return@register "还没有笔记本（notebook_create 建）"
			val lines = nbs.map { nb ->
				val count = notes.count { it.optString("notebookId") == nb.optString("id") }
				"「${nb.optString("name")}」：$count 篇（编号 ${nb.optString("id")}）"
			}.toMutableList()
			val loose = notes.count { it.optString("notebookId").isBlank() }
			if (loose > 0) lines += "（未归类 $loose 篇——note_edit 传 notebook=「...」可归入）"
			lines.joinToString("\n")
		}

		ex.register("notebook_create") { args, ctx ->
			val name = args.optString("name").trim()
			if (name.isEmpty()) return@register "[FAIL] 笔记本名字为空"
			if (store.live("notebooks").any { it.optString("name") == name }) {
				return@register "[FAIL] 已有同名笔记本「$name」"
			}
			val snap = store.snapshot("notebooks")
			val rec = store.upsert("notebooks", JSONObject().put("name", name))
			ctx.recordCollectionUndo(store, "notebook_create", "notebooks", snap)
			"已创建笔记本「$name」（编号 ${rec.getString("id")}），note_create 传 notebook=「$name」即可写进来"
		}

		// ---- note_edit / note_delete ----
		ex.register("note_edit") { args, ctx ->
			val id = args.optString("id")
			val cur = store.live("notes").firstOrNull { it.optString("id") == id }
				?: return@register "[FAIL] 笔记 id=$id 不存在"
			val patch = JSONObject()
			args.optString("title").takeIf { it.isNotBlank() }?.let { patch.put("title", it.trim()) }
			if (args.has("content") && args.optString("content").isNotBlank()) patch.put("body", args.optString("content"))
			var moveTo: String? = null
			val nbName = args.optString("notebook").trim()
			if (nbName.isNotEmpty()) {
				val nb = store.live("notebooks").firstOrNull { it.optString("name") == nbName }
					?: return@register "[FAIL] 没有叫「$nbName」的笔记本（用 notebook_list 查）"
				moveTo = nb.optString("id")
			}
			if (patch.length() == 0 && moveTo == null) {
				return@register "[FAIL] 没有任何要改的字段（至少传一个）"
			}
			val merged = JSONObject(cur.toString())
			patch.keys().forEach { k -> merged.put(k, patch.get(k)) }
			moveTo?.let { merged.put("notebookId", it) }
			val snap = store.snapshot("notes")
			val rec = store.upsert("notes", merged)
			ctx.recordCollectionUndo(store, "note_edit", "notes", snap)
			"已修改笔记《${rec.optString("title")}》（编号 $id）"
		}

		ex.register("note_delete") { args, ctx ->
			val id = args.optString("id")
			val cur = store.live("notes").firstOrNull { it.optString("id") == id }
				?: return@register "[FAIL] 笔记 id=$id 不存在"
			val snap = store.snapshot("notes")
			store.softDelete("notes", id)
			ctx.recordCollectionUndo(store, "note_delete", "notes", snap)
			"已删除笔记《${cur.optString("title")}》（进了回收站，可撤销）"
		}
	}

	private fun describeCheckinValue(r: JSONObject): String = when (r.optString("kind", "time")) {
		"number", "count" -> {
			val unit = r.optString("unit")
			val v = r.optDouble("value", 0.0)
			val num = if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()
			if (unit.isNotEmpty()) "$num $unit" else num
		}
		"text" -> r.optString("text")
		"tags" -> r.optString("tags").split(",").filter { it.isNotBlank() }.joinToString("、")
		else -> "已打卡"
	}
}
