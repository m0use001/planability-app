package io.github.m0use001.planability.desktop.core.tools

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * 自动化域执行体（P3 批1，pc-b）—— Electron `automation.ts` + `automation-tools.ts` 直译，
 * **文案与校验规则逐条对齐**（同输入同输出，ToolParityTest 语义）。
 *
 * 数据真源 = `dataDir/automations.json`（Electron 同文件同形状，零迁移）；
 * 运行记录 = `dataDir/automation-logs/<id>.tasklog.json`（结构化）+ `<id>.md`（人读尾巴）。
 *
 * 本批只搬**数据面 + 工具**（引擎 sweep 归 P4）；`automation_actions/run/pin` 是手机端引擎特有
 * （契约有、Electron 也没有执行体），不在本批。`automation_edit` 收到 event/assistantKey 时
 * **显式拒绝**而不是静默存下——桌面引擎不认这两个字段，存了就是「看着启用、永不执行」的旧事故。
 *
 * 两条铁律（Electron 注释原话，事故换来的）：
 * 1. create 必须有触发（hasTrigger）——没有触发的任务会被存下来、列得出来、看着是启用的，但永不执行；
 * 2. update 的空白字符串 = 「没提这个字段」，数字/布尔在场即应用（含 0/false）——手机端同款。
 */
class AutomationTools(private val store: AutomationStore) {

	companion object {
		const val NAME_CHARS = 80
		const val PROMPT_CHARS = 4000
		const val LIST_LIMIT = 50
		const val HISTORY_LIMIT = 20

		/** 触发条件可读文案（Electron triggerText 同款）：读的人最关心「什么时候跑」。 */
		fun triggerText(a: JSONObject): String {
			if (a.optBoolean("manual", false)) return "手动（点运行）"
			val iv = a.optInt("intervalMinutes", 0)
			if (iv > 0) {
				return when {
					iv >= 1440 -> "每 ${Math.round(iv / 1440.0)} 天"
					iv >= 60 -> "每 ${fmtNum(iv / 60.0)} 小时"
					else -> "每 $iv 分钟"
				}
			}
			val h = a.optInt("dailyHour", -1)
			if (h in 0..23) {
				return "每天 %02d:%02d".format(h, a.optInt("dailyMinute", 0))
			}
			return "（没有触发条件）"
		}

		/** JS 数字到字符串的口径：60/60=1 显示 "1"，90/60=1.5 显示 "1.5"。 */
		private fun fmtNum(d: Double): String =
			if (d == Math.floor(d)) d.toLong().toString() else d.toString()

		/** 有没有触发条件：与手机端 hasTrigger、PC 端 isDue 同一个问题。 */
		fun hasTrigger(a: JSONObject): Boolean {
			val iv = a.optInt("intervalMinutes", 0)
			val h = a.optInt("dailyHour", -1)
			return iv > 0 || h in 0..23
		}

		fun rowOf(a: JSONObject): String {
			val on = if (a.optBoolean("enabled", true)) "启用" else "停用"
			val kind = if (a.optString("kind") == "agent") {
				"workflow=${a.optString("workflowId").ifBlank { "?" }}" +
					(if (a.optString("taskText").isNotBlank()) "（有自定义目标）" else "")
			} else "单次提问"
			return "${a.optLong("id")}  ${a.optString("name")}  [$on]  ${triggerText(a)}  $kind"
		}

		/** UTC `yyyy-MM-dd HH:mm`（Electron toISOString().slice(0,16) 同口径，对账测试钉这个）。 */
		private fun fmtAt(ms: Long): String =
			DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC))

		private fun clip(s: String, n: Int): String =
			if (s.length > n) s.take(n) + "…（已截断）" else s
	}

	// ---------- 数据面（Electron AutomationEngine 同款） ----------

	class AutomationStore(private val dataDir: File) {

		internal companion object {
			/**
			 * 撞号避让（pc-b 12-14 根修）：Electron id=Date.now() 同毫秒连建必撞——
			 * 撞号 = 两个任务共享 <id>.tasklog.json 互覆盖、edit/delete/log 按 id 打错目标。
			 * 仍保持「毫秒时间戳」形状（排序/展示语义不变），撞了才 +1。
			 * 门：AutomationToolsTest `nextId avoids collisions deterministically`（纯函数，必红）。
			 */
			fun nextId(existing: Collection<Long>, now: Long): Long {
				var id = now
				while (existing.contains(id)) id++
				return id
			}
		}

		private val file: File get() = File(dataDir, "automations.json")
		private val logDir: File get() = File(dataDir, "automation-logs")

		fun list(): List<JSONObject> = runCatching {
			val arr = JSONArray(file.readText(Charsets.UTF_8))
			(0 until arr.length()).map { arr.getJSONObject(it) }
		}.getOrDefault(emptyList())

		private fun persist(all: List<JSONObject>) {
			dataDir.mkdirs()
			val arr = JSONArray()
			all.forEach { arr.put(it) }
			file.writeText(arr.toString(1), Charsets.UTF_8)
		}

		/** Electron create：id=Date.now()，enabled 缺省 true。调用前工具层已做完全部校验。
		 *  pc-b 根修：同毫秒连建 id 会撞（编号撞 → `<id>.tasklog.json` 互覆盖、edit/delete 打错目标），
		 *  撞号递增一位避让——仍是「毫秒时间戳」形状，不改变排序语义。门：AutomationToolsTest id 唯一。 */
		fun create(draft: JSONObject): JSONObject {
			val all = list().toMutableList()
			val now = nextId(all.map { it.optLong("id") }, System.currentTimeMillis())
			val rec = JSONObject(draft.toString())
				.put("id", now)
				.put("createdAt", now)
				.put("lastRun", 0)
				.put("enabled", draft.optBoolean("enabled", true))
			all.add(rec)
			persist(all)
			return rec
		}

		/** 空白=没提；数字/布尔在场即应用（含 0/false）。没有这个 id 返回 null，调用方不得当成功。 */
		fun update(id: Long, patch: JSONObject): JSONObject? {
			val all = list()
			val cur = all.firstOrNull { it.optLong("id") == id } ?: return null
			patch.optString("name").trim().takeIf { it.isNotEmpty() }?.let { cur.put("name", it) }
			patch.optString("prompt").trim().takeIf { it.isNotEmpty() }?.let { cur.put("prompt", it) }
			if (patch.has("kind")) cur.put("kind", patch.optString("kind"))
			patch.optString("workflowId").trim().takeIf { it.isNotEmpty() }?.let { cur.put("workflowId", it) }
			patch.optString("taskText").trim().takeIf { it.isNotEmpty() }?.let { cur.put("taskText", it) }
			if (patch.has("intervalMinutes")) cur.put("intervalMinutes", patch.optLong("intervalMinutes"))
			if (patch.has("dailyHour")) cur.put("dailyHour", patch.optInt("dailyHour"))
			if (patch.has("dailyMinute")) cur.put("dailyMinute", patch.optInt("dailyMinute"))
			if (patch.has("timeoutMinutes")) cur.put("timeoutMinutes", patch.optLong("timeoutMinutes"))
			if (patch.has("enabled")) cur.put("enabled", patch.optBoolean("enabled"))
			persist(all)
			return cur
		}

		fun remove(id: Long): Boolean {
			val all = list()
			val after = all.filter { it.optLong("id") != id }
			if (after.size == all.size) return false
			persist(after)
			return true
		}

		/** 结构化运行记录（新在后，存取都由写方保证有序；n 已在工具层 sanitize）。 */
		fun taskHistory(id: Long, n: Int): List<JSONObject> {
			val f = File(logDir, "$id.tasklog.json")
			val arr = runCatching { JSONArray(f.readText(Charsets.UTF_8)) }.getOrNull() ?: return emptyList()
			val rows = (0 until arr.length()).mapNotNull { i ->
				arr.optJSONObject(i)?.takeIf { it.has("at") && it.has("ok") }
			}
			return rows.takeLast(n.coerceAtLeast(1))
		}

		/** 人读日志尾巴（最新在前读尾部 3000 字）。缺失/不可读都读作空。 */
		fun recentLog(id: Long): String = runCatching {
			File(logDir, "$id.md").readText(Charsets.UTF_8).takeLast(3000)
		}.getOrDefault("")

		// ---------- 引擎写入面（pc-a P4 调度半边追加） ----------

		/** 追加一条结构化运行记录（新在后）。行形状 = {at, ok, runId, error, summary}，与读取面同构。 */
		fun appendHistory(id: Long, row: JSONObject) {
			logDir.mkdirs()
			val f = File(logDir, "$id.tasklog.json")
			val arr = runCatching { JSONArray(f.readText(Charsets.UTF_8)) }.getOrElse { JSONArray() }
			arr.put(row)
			// 封顶 200 条（Electron 同量级；日志无限涨会撑爆磁盘——清单类按 10× 量设计的教训）
			while (arr.length() > 200) arr.remove(0)
			f.writeText(arr.toString(1), Charsets.UTF_8)
		}

		/** 人读日志追加一行（Electron automation-logs/<id>.md 同形状）。 */
		fun appendMd(id: Long, line: String) {
			logDir.mkdirs()
			File(logDir, "$id.md").appendText(line + "\n", Charsets.UTF_8)
		}

		/** 跑完推进 lastRun（调度判据的时间基线）。id 不存在静默跳过（任务可能刚被删，不炸循环）。 */
		fun touchLastRun(id: Long, at: Long) {
			val all = list()
			val cur = all.firstOrNull { it.optLong("id") == id } ?: return
			cur.put("lastRun", at)
			persist(all)
		}
	}

	// ---------- 工具层 ----------

	fun registerAll(ex: ToolExecutor) {
		// ---- automation_list（auto）----
		ex.register("automation_list") { _, _ ->
			val all = store.list()
			if (all.isEmpty()) return@register "（还没有自动化任务）"
			val shown = all.take(LIST_LIMIT)
			shown.joinToString("\n") { rowOf(it) } +
				if (all.size > shown.size) "\n\n（共 ${all.size} 个，只列前 ${shown.size} 个）" else ""
		}

		// ---- automation_create（confirm）----
		ex.register("automation_create") { args, _ ->
			val name = args.optString("name").trim()
			val prompt = args.optString("prompt").trim()
			// 两者都必填，与手机端拒绝空值的语义一致
			if (name.isEmpty() || prompt.isEmpty()) return@register "[FAIL] 名称与指令都不能为空。"
			if (name.length > NAME_CHARS) return@register "[FAIL] 名称过长（上限 $NAME_CHARS 字）。"
			if (prompt.length > PROMPT_CHARS) return@register "[FAIL] 指令过长（上限 $PROMPT_CHARS 字）。"

			val kind = args.optString("kind", "ask").ifBlank { "ask" }
			if (kind == "agent" && args.optString("workflowId").isBlank()) {
				// 引擎会收下它，然后每次运行都以「unknown workflow」失败——在创建时就拦下
				return@register "[FAIL] kind=agent 时必须给 workflowId（来自 workflow_list）。"
			}

			val draft = JSONObject()
				.put("name", name)
				.put("prompt", prompt)
				.put("kind", if (kind == "agent") "agent" else "ask")
			optNum(args, "intervalMinutes")?.let { draft.put("intervalMinutes", it) }
			optNum(args, "dailyHour")?.let { draft.put("dailyHour", it) }
			optNum(args, "dailyMinute")?.let { draft.put("dailyMinute", it) }
			if (args.optString("workflowId").isNotBlank()) draft.put("workflowId", args.optString("workflowId"))
			if (args.optString("taskText").isNotBlank()) draft.put("taskText", args.optString("taskText"))
			optNum(args, "timeoutMinutes")?.let { draft.put("timeoutMinutes", it) }

			// THE refusal that matters：无触发=存下来、列得出来、看着启用、永不执行，且 UI 里不可见
			// （pc-a 追加：契约的 manual=true 是**显式**「不自动触发」快捷指令，走 automation_run 点跑，
			//   不属于这条事故面；但必须与触发参数互斥，且只有 run 能执行它——引擎 isDue 恒排除 manual）
			if (args.optBoolean("manual", false)) {
				if (draft.has("intervalMinutes") || draft.has("dailyHour")) {
					return@register "[FAIL] manual=true 是「不自动触发」，别同时给 intervalMinutes/dailyHour。"
				}
				draft.put("manual", true)
			} else if (!hasTrigger(draft)) {
				return@register "[FAIL] 需要配置触发：给 intervalMinutes，或 dailyHour（0-23）+ dailyMinute。" +
					"没有触发条件的自动化会被存下来、列得出来、看着是启用的，但永远不会执行。"
			}
			// dailyHour 越界（Electron：先判触发、再判范围——25 也算「有触发」所以走到这里才被拒）
			if (draft.has("dailyHour") && draft.optInt("dailyHour", -1) !in 0..23) {
				return@register "[FAIL] dailyHour 必须在 0-23 之间。"
			}

			val rec = store.create(draft)
			"已创建自动化「${rec.optString("name")}」（编号 ${rec.optLong("id")}），${triggerText(rec)}，" +
				(if (rec.optString("kind") == "agent") "到点跑工作流 ${rec.optString("workflowId")}"
					else "到点执行一次 AI 提问") + "。"
		}

		// ---- automation_edit（confirm；Electron automation_update 同语义）----
		ex.register("automation_edit") { args, _ ->
			val id = args.optLong("id", -1)
			if (id <= 0) return@register "[FAIL] id 无效，先用 automation_list 看看编号。"
			if (args.has("event") || args.has("assistantKey")) {
				// 契约有、桌面引擎没有：诚实拒绝好过静默存下「看着启用、永不执行」
				return@register "[FAIL] 桌面自动化暂不支持 event/assistantKey（手机端能力）。"
			}
			val keys = listOf(
				"name", "prompt", "intervalMinutes", "dailyHour", "dailyMinute",
				"enabled", "kind", "workflowId", "taskText", "timeoutMinutes",
			)
			val patch = JSONObject()
			for (k in keys) if (args.has(k)) patch.put(k, args.opt(k))
			if (patch.length() == 0) return@register "[FAIL] 没有给出任何要改的字段。"
			val after = store.update(id, patch)
				?: return@register "[FAIL] 没有编号为 $id 的自动化任务（可能已删）。"
			"已修改自动化「${after.optString("name")}」（编号 $id）：${triggerText(after)}，" +
				(if (after.optBoolean("enabled", true)) "启用" else "停用") + "。" +
				(if (patch.has("prompt") && patch.optString("prompt").trim().isEmpty())
					"\n注意：这次没有清空指令 —— 空字符串算「没提这个字段」，要清得先在设置里手动改。" else "")
		}

		// ---- automation_delete（danger）----
		ex.register("automation_delete") { args, _ ->
			val id = args.optLong("id", -1)
			if (id <= 0) return@register "[FAIL] id 无效。"
			val hit = store.list().firstOrNull { it.optLong("id") == id }
				?: return@register "[FAIL] 没有编号为 $id 的自动化任务。"
			val ok = store.remove(id)
			if (ok) "已删除自动化「${hit.optString("name")}」（编号 $id）。它不再执行。"
			else "[FAIL] 删除 $id 失败。"
		}

		// ---- automation_log（auto；v35 起只读，ro 档也能查）----
		ex.register("automation_log") { args, _ ->
			val limit = (args.optLong("limit", HISTORY_LIMIT.toLong()).toInt()).coerceIn(1, 50)
			val all = store.list()
			if (args.has("id") && !args.isNull("id")) {
				val id = args.optLong("id", -1)
				if (id <= 0) return@register "[FAIL] id 无效。"
				if (all.none { it.optLong("id") == id }) return@register "[FAIL] 没有编号为 $id 的自动化任务。"
				// 两份历史：结构化的（runId 可机读）与 md 尾巴（人读），都给、互不替代
				val rows = store.taskHistory(id, limit)
				val structured = if (rows.isEmpty()) "（还没有结构化运行记录）"
				else "运行记录：\n" + rows.joinToString("\n") { fmtHistoryRow(it) }
				val md = runCatching { store.recentLog(id) }.getOrDefault("")
				return@register structured + (if (md.isNotBlank()) "\n\n日志尾部：\n" + clip(md, 2000) else "")
			}
			// 不传 id：合并全部任务的结构化记录，时间倒序（手机端同形状，跨端 D1 对齐）
			data class Merged(val at: Long, val name: String, val ok: Boolean, val runId: String, val error: String)
			val merged = mutableListOf<Merged>()
			for (a in all) {
				for (r in store.taskHistory(a.optLong("id"), limit)) {
					merged += Merged(
						r.optLong("at", 0), a.optString("name"), r.optBoolean("ok"),
						r.optString("runId"), r.optString("error"),
					)
				}
			}
			val top = merged.sortedByDescending { it.at }.take(limit)
			if (top.isEmpty()) return@register "（所有任务都还没有结构化运行记录）"
			"最近执行记录（${top.size} 条，全部任务，按时间倒序）：\n" + top.joinToString("\n") { r ->
				"  ${fmtAt(r.at)}  ${r.name}  ${if (r.ok) "成功" else "失败"}" +
					(if (r.runId.isNotBlank()) "  run=${r.runId}" else "") +
					(if (r.error.isNotBlank()) "  ${r.error}" else "")
			}
		}
	}

	private fun fmtHistoryRow(r: JSONObject): String =
		"  ${fmtAt(r.optLong("at", 0))}  ${if (r.optBoolean("ok")) "成功" else "失败"}" +
			(if (r.optString("runId").isNotBlank()) "  run=${r.optString("runId")}" else "") +
			(if (r.optString("error").isNotBlank()) "  ${r.optString("error")}" else "")

	/** 非数字字符串不许变成 NaN 落盘（Electron num() 同语义：数字或数字串，可解析才算）。 */
	private fun optNum(args: JSONObject, key: String): Long? {
		if (!args.has(key) || args.isNull(key)) return null
		val v = args.opt(key)
		return when (v) {
			is Number -> v.toLong()
			is String -> v.trim().toDoubleOrNull()?.toLong()
			else -> null
		}
	}
}
