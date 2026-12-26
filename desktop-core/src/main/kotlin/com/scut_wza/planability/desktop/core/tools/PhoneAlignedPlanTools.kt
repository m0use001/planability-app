package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import io.github.m0use001.planability.shared.TextWindows
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * 手机端 v79 语义对齐批（第五批）：`timeline_query` `schedule_delete_today`。
 *
 * **判据翻转**：从这一批起，以**手机端**为准（用户 2026-12-09 拍板「手机端有什么才加什么」），
 * Electron 只作参照——Electron 有而手机没有的能力不做。
 *
 * ## timeline_query（手机 ai/ptl/PlanTools.kt 的 timelineQuery）
 * 手机端 2026-11-12 加 `days` 参数的原因记在原注释里：用户问「我的课表/这周安排」时，
 * 旧实现一次只能查一天，模型连打 6 轮工具逐日铺，而且它先拿 data_history（数主记录条数）
 * 答课表，得出「没有每周重复」的错误结论。所以：**一次展开一段，上限 31 天防刷屏**。
 * 输出形状：每天一块，首行是日期头 + 「共 N 项：」，其后每行 `起-止 类型 标题 [@地点]`。
 *
 * ## schedule_delete_today（手机 scheduleSkipDay）
 * 手机端叫「跳过这一天」——**不是删除**：原日程保留，只在这一天不出现（例外日）。
 * 名字里的 today 是历史包袱，实际支持任意 day（手机 2026-10-31 放开的）。
 */
class PhoneAlignedPlanTools(private val store: JsonStore) {

	private val fDay = DateTimeFormatter.ofPattern("M月d日")

	private fun fmtDay(d: String): String =
		runCatching { LocalDate.parse(d).format(fDay) }.getOrDefault(d)

	/** 手机 fmtDay 口径：M月d日（跨端回话一致，模型才认得）。 */
	private fun fmtTime(hm: String): String = hm

	fun registerAll(ex: ToolExecutor) {
		ex.register("timeline_query") { args, _ ->
			val dayRaw = args.optString("day").trim()
			val startDay = if (dayRaw.isEmpty()) {
				LocalDate.now()
			} else {
				parseDate(dayRaw) ?: return@register "[FAIL] 日期看不懂：$dayRaw"
			}
			val days = args.optInt("days", 1).let { if (it > 0) it else 1 }.coerceAtMost(31)

			val blocks = mutableListOf<String>()
			var itemCount = 0
			for (i in 0 until days) {
				val d = startDay.plusDays(i.toLong())
				val dayKey = d.toString()
				val lines = mutableListOf<String>()

				// 日程（含重复展开）
				store.live("schedules").forEach { s ->
					val baseDate = s.optString("date").ifBlank { s.optString("startIso").take(10) }
					if (baseDate.isBlank()) return@forEach
					val repeatStr = s.optString("repeat").ifBlank { null }
					val rule = repeatStr?.let { Repeat.parse(it) }
					val occurs = if (rule != null && rule.repeats) {
						Repeat.occurrences(rule, baseDate, dayKey, dayKey).isNotEmpty()
					} else {
						baseDate == dayKey
					}
					if (!occurs) return@forEach
					val startHm = s.optString("startIso").let { if (it.length >= 16) it.substring(11, 16) else "" }
					val endHm = s.optString("endIso").let { if (it.length >= 16) it.substring(11, 16) else "" }
					val place = s.optString("place").let { if (it.isNotBlank()) " @$it" else "" }
					lines += "$startHm-$endHm 日程 ${s.optString("title")}$place"
				}

				// 带时刻的待办（未完成）
				store.live("todos")
					.filter { it.optString("date") == dayKey && it.optString("status") != "done" }
					.filter { it.optString("time").isNotBlank() }
					.sortedBy { it.optString("time") }
					.forEach { t ->
						val due = t.optString("time")
						val endHm = runCatching {
							val start = LocalTime.parse(due)
							start.plusMinutes(30).format(DateTimeFormatter.ofPattern("HH:mm"))
						}.getOrDefault(due)
						val place = t.optString("place").let { if (it.isNotBlank()) " @$it" else "" }
						lines += "$due-$endHm 待办 ${t.optString("title")}$place"
					}

				if (lines.isEmpty()) {
					blocks += "${fmtDay(dayKey)} 没有已排的日程或带时刻的待办"
				} else {
					itemCount += lines.size
					blocks += "${fmtDay(dayKey)} 共 ${lines.size} 项：\n" + lines.joinToString("\n")
				}
			}

			if (itemCount <= 0) {
				return@register "${fmtDay(startDay.toString())} 起 $days 天内没有已排的日程或带时刻的待办"
			}
			blocks.joinToString("\n")
		}

		ex.register("schedule_delete_today") { args, _ ->
			val id = args.optString("id")
			val s = store.live("schedules").firstOrNull { it.optString("id") == id }
				?: return@register "[FAIL] 日程 id=$id 不存在（先用 schedule_query 查真实编号）"
			val dayRaw = args.optString("date").trim()
			val dayKey = if (dayRaw.isEmpty()) {
				LocalDate.now().toString()
			} else {
				parseDate(dayRaw)?.toString() ?: return@register "[FAIL] 日期看不懂：$dayRaw"
			}
			// 「跳过这一天」不是删除：原日程保留，只在这一天不出现（例外日）
			val exceptions = s.optJSONArray("exceptions") ?: org.json.JSONArray()
			val already = (0 until exceptions.length()).any { exceptions.optString(it) == dayKey }
			if (!already) exceptions.put(dayKey)
			val merged = JSONObject(s.toString()).put("exceptions", exceptions)
			store.upsert("schedules", merged)
			"已为日程「${s.optString("title")}」添加 ${fmtDay(dayKey)} 例外（原日程保留）"
		}
	}

	/** 手机 parseDateTime 的桌面等价：接受 yyyy-MM-dd / yyyy-MM-ddTHH:mm[:ss] / MM-dd / 今天 等。 */
	private fun parseDate(raw: String): LocalDate? {
		val s = raw.trim()
		runCatching { return LocalDate.parse(s) }
		runCatching { return LocalDateTime.parse(s).toLocalDate() }
		runCatching { return LocalDateTime.parse(s.replace(" ", "T")).toLocalDate() }
		// 「今天/明天/后天」这类相对词
		val now = LocalDate.now()
		when (s) {
			"今天", "今日" -> return now
			"明天", "明日" -> return now.plusDays(1)
			"后天" -> return now.plusDays(2)
			"昨天" -> return now.minusDays(1)
		}
		// M-d / M月d日
		runCatching {
			val m = Regex("""^(\d{1,2})[-月](\d{1,2})日?$""").find(s)
			if (m != null) {
				val mo = m.groupValues[1].toInt()
				val d = m.groupValues[2].toInt()
				return LocalDate.of(now.year, mo, d)
			}
		}
		return null
	}
}
