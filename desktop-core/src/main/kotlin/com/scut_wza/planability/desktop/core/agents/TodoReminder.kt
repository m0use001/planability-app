package io.github.m0use001.planability.desktop.core.agents

import java.time.LocalDate
import org.json.JSONObject

/**
 * 待办提醒段（PartKey.TODO 的生产者，2026-12-18 打包冲刺 C2）。
 *
 * 背景：ContextBudget 的「待办提醒」预算行一直存在但**没人填**（TODO 死段挂账）——
 * 面板显示 0 tokens = 假账。手机端 ContextEngine 同段语义 = 今天+逾期的未完成待办注入系统提示。
 * 这里按同一语义实现纯函数：判定全在参数里（今天由调用方给），可确定性穷举测试。
 *
 * 口径：
 * - 只列 **status != done 且 date <= 今天** 的（未来待办不进系统提示，模型要查用 todo_query）；
 * - 上限 cap 条（按日期升序=先还最早的账），超出如实报剩余数；
 * - 无账 → 返回 null = **整段不出现**（绝不塞「今天没有待办」的占位噪音，与 @勾连同款纪律）。
 */
object TodoReminder {

	/** 宽松日期解析：yyyy-M-d / yyyy-MM-dd / 点分隔都吃；非法返回 null（脏数据不进提醒）。 */
	fun parseDate(raw: String): LocalDate? {
		val parts = raw.trim().split('-', '.')
		if (parts.size < 3) return null
		val y = parts[0].toIntOrNull() ?: return null
		val m = parts[1].toIntOrNull() ?: return null
		val d = parts[2].takeWhile { it.isDigit() }.toIntOrNull() ?: return null
		if (m !in 1..12 || d !in 1..31) return null
		return runCatching { LocalDate.of(y, m, d) }.getOrNull()
	}

	data class Row(val date: LocalDate, val title: String, val overdue: Boolean)

	fun rows(todos: List<JSONObject>, today: LocalDate): List<Row> =
		todos.mapNotNull { t ->
			if (t.optString("status") == "done") return@mapNotNull null
			val d = parseDate(t.optString("date")) ?: return@mapNotNull null
			if (d.isAfter(today)) return@mapNotNull null
			val title = t.optString("title").trim()
			if (title.isEmpty()) return@mapNotNull null
			Row(d, title, d.isBefore(today))
		}.sortedWith(compareBy({ it.date }, { it.title }))

	fun text(todos: List<JSONObject>, today: LocalDate, cap: Int = 8): String? {
		val list = rows(todos, today)
		if (list.isEmpty()) return null
		val overdue = list.count { it.overdue }
		val shown = list.take(cap)
		val sb = StringBuilder("【待办提醒】未完成且已到/过期 ${list.size} 件")
		if (overdue > 0) sb.append("（逾期 $overdue 件优先补）")
		sb.append("：\n")
		shown.forEach { r ->
			val day = if (r.date == today) "今天" else "${r.date.monthValue}月${r.date.dayOfMonth}日"
			sb.appendLine("- [${if (r.overdue) "逾期 $day" else day}] ${r.title.take(40)}")
		}
		val more = list.size - shown.size
		if (more > 0) sb.append("…另有 $more 件未列（todo_query 可查全）")
		return sb.toString().trimEnd()
	}
}
