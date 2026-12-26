package io.github.m0use001.planability.desktop.core.tools

/**
 * 跨端 repeat 契约（PC Kotlin 版，逐分支移植 `desktop/src/main/ai/recurrence.ts`；
 * 手机真源 data/Recurrence.kt）。**语法是契约，逐字一致**：
 *   daily / weekly:1,3（1=周一…7=周日，逗号分隔多选）/ biweekly:1,3（每两周）/
 *   monthly（每月按锚点日号）/ monthlyW:2:3（每月第 2 个周三）/ yearly（按锚点月日）/
 *   interval:14（每 14 天）；可跟 `;until:<epochDay>` 段（缺省=永久）。
 * 锚点 = 记录自身的 date。展开相位从锚点起算（INTERVAL 整周期、biweekly 周序、
 * MONTHLY 钳月末、YEARLY 钳 2/29）。纯函数无 IO。
 */
object Repeat {

	const val SYNTAX =
		"可用：daily / weekly:1,3（1=周一…7=周日）/ biweekly:1,3（每两周）/ monthly（每月按日号）/ " +
			"monthlyW:2:3（每月第2个周三）/ yearly / interval:14（每14天）"

	private const val WEEKDAY_CHARS = "一二三四五六日"

	data class Rule(
		val kind: Kind,
		val weekdays: List<Int> = emptyList(),
		val biweekly: Boolean = false,
		val intervalDays: Int = 1,
		val byWeekday: Boolean = false,
		val nth: Int = 0,
		val monthWeekday: Int = 1,
		/** yyyy-MM-dd；null = 永久。 */
		val until: String? = null,
	) {
		val repeats: Boolean get() = kind != Kind.NONE
	}

	enum class Kind { NONE, DAILY, WEEKLY, MONTHLY, YEARLY, INTERVAL }

	// ---- 纯日历算术（java.time；epochDay 语义与 JS Date.UTC 版等价——都是无时区日号） ----

	fun epochDay(dateStr: String): Long = java.time.LocalDate.parse(dateStr).toEpochDay()

	fun fromEpochDay(n: Long): String = java.time.LocalDate.ofEpochDay(n).toString()

	/** 1=周一..7=周日（ISO）。 */
	fun isoWeekday(dateStr: String): Int = java.time.LocalDate.parse(dateStr).dayOfWeek.value

	// ---- 解析（手机 parseScheduleRule 同语法） ----

	fun parse(raw: String): Rule? {
		val parts = raw.split(";").map { it.trim() }.filter { it.isNotEmpty() }
		val untilSeg = parts.firstOrNull { it.startsWith("until:") }
		val untilNum = untilSeg?.substring(6)?.toLongOrNull() ?: 0L
		val until = if (untilNum > 0) fromEpochDay(untilNum) else null
		val head = parts.firstOrNull { !it.startsWith("until:") } ?: ""
		val seg = head.split(":")
		val base = Rule(Kind.NONE, until = until)
		return when (seg[0]) {
			"daily" -> base.copy(kind = Kind.DAILY)
			"weekly" -> base.copy(kind = Kind.WEEKLY, weekdays = ints(seg.getOrNull(1)))
			"biweekly" -> base.copy(kind = Kind.WEEKLY, biweekly = true, weekdays = ints(seg.getOrNull(1)))
			"monthly" -> base.copy(kind = Kind.MONTHLY)
			"monthlyW" -> base.copy(kind = Kind.MONTHLY, byWeekday = true,
				nth = intOr(seg.getOrNull(1), 1), monthWeekday = intOr(seg.getOrNull(2), 1))
			"yearly" -> base.copy(kind = Kind.YEARLY)
			"interval" -> base.copy(kind = Kind.INTERVAL, intervalDays = maxOf(1, intOr(seg.getOrNull(1), 1)))
			else -> null // 看不懂 → 调用方报错（手机 repeatOf 同款）
		}
	}

	private fun ints(s: String?): List<Int> =
		(s ?: "").split(",").mapNotNull { it.trim().toIntOrNull() }.filter { it in 1..7 }

	private fun intOr(s: String?, dflt: Int): Int = s?.trim()?.toIntOrNull() ?: dflt

	/** 模型参数 → 落库规则串。三条出口：不改 / 取消 / 规则串 / 报错。 */
	data class RepeatParam(val rule: String? = null, val clear: Boolean = false, val error: String? = null)

	fun paramOf(repeat: String?, repeatUntil: String?): RepeatParam {
		if (repeat == null) return RepeatParam()
		val raw = repeat.trim().lowercase()
		if (raw.isEmpty() || raw == "none" || raw == "不重复") return RepeatParam(clear = true)
		val rec = parse(raw)
		if (rec == null || !rec.repeats) return RepeatParam(error = "看不懂的重复规则「$raw」：$SYNTAX")
		var rule = raw
		val untilRaw = (repeatUntil ?: "").trim()
		if (untilRaw.isNotEmpty()) {
			if (!Regex("""^\d{4}-\d{2}-\d{2}$""").matches(untilRaw)) {
				return RepeatParam(error = "截止日期看不懂：「$untilRaw」（要 yyyy-MM-dd）")
			}
			rule += ";until:" + epochDay(untilRaw)
		}
		return RepeatParam(rule = rule)
	}

	// ---- 展开（手机 occurrences() 同语义） ----

	private fun cmp(a: String, b: String): Int = a.compareTo(b)

	/** [from, to]（含端点）内的出现日；跳过锚点之前；截至 until。 */
	fun occurrences(rule: Rule, anchor: String, from: String, to: String): List<String> {
		if (!rule.repeats) return emptyList()
		val start = if (cmp(from, anchor) < 0) anchor else from
		if (cmp(start, to) > 0) return emptyList()
		val out = mutableListOf<String>()
		fun push(d: String): Boolean {
			if (cmp(d, to) <= 0 && (rule.until == null || cmp(d, rule.until) <= 0)) { out.add(d); return true }
			return false
		}
		val aEd = epochDay(anchor)
		val sEd = epochDay(start)
		val tEd = epochDay(to)
		when (rule.kind) {
			Kind.DAILY, Kind.INTERVAL -> {
				val step = if (rule.kind == Kind.DAILY) 1L else maxOf(1, rule.intervalDays).toLong()
				val diff = sEd - aEd
				var ed = aEd + (if (diff > 0) (diff + step - 1) / step * step else 0L)
				while (ed <= tEd) { if (!push(fromEpochDay(ed))) break; ed += step }
			}
			Kind.WEEKLY -> {
				val days = rule.weekdays.ifEmpty { listOf(isoWeekday(anchor)) }
				var ed = sEd
				while (ed <= tEd) {
					val d = fromEpochDay(ed)
					if (isoWeekday(d) in days) {
						if (!(rule.biweekly && ((ed - aEd) / 7) % 2 != 0L)) {
							if (!push(d)) break
						}
					}
					ed++
				}
			}
			Kind.MONTHLY -> {
				var (y, m) = start.split("-").map { it.toInt() }
				val (ty, tm) = to.split("-").map { it.toInt() }
				while (y < ty || (y == ty && m <= tm)) {
					val len = java.time.YearMonth.of(y, m).lengthOfMonth()
					val day = if (rule.byWeekday) {
						nthWeekdayOfMonth(y, m, rule.nth.coerceIn(1, 5), rule.monthWeekday.coerceIn(1, 7))
					} else {
						minOf(if (rule.nth >= 1) rule.nth else anchor.substring(8, 10).toInt(), len)
					}
					if (day != null) {
						val d = "%04d-%02d-%02d".format(y, m, day)
						if (cmp(d, anchor) >= 0 && cmp(d, start) >= 0) push(d)
					}
					m++
					if (m > 12) { m = 1; y++ }
				}
			}
			Kind.YEARLY -> {
				val am = anchor.substring(5, 7).toInt()
				val ad = anchor.substring(8, 10).toInt()
				for (y in start.substring(0, 4).toInt()..to.substring(0, 4).toInt()) {
					val d = "%04d-%02d-%02d".format(y, am, minOf(ad, java.time.YearMonth.of(y, am).lengthOfMonth()))
					if (cmp(d, anchor) >= 0 && cmp(d, start) >= 0) push(d)
				}
			}
			Kind.NONE -> return emptyList()
		}
		return out
	}

	private fun nthWeekdayOfMonth(y: Int, m: Int, nth: Int, weekday: Int): Int? {
		val len = java.time.YearMonth.of(y, m).lengthOfMonth()
		val firstWd = isoWeekday("%04d-%02d-01".format(y, m))
		val lastWd = isoWeekday("%04d-%02d-%02d".format(y, m, len))
		return if (nth <= 4) {
			val day = 1 + ((weekday - firstWd + 7) % 7) + (nth - 1) * 7
			if (day <= len) day else null
		} else {
			len - ((lastWd - weekday + 7) % 7) // nth=5 → 最后一个
		}
	}

	// ---- 描述（手机 describeCompact 同文案） ----

	fun describeCompact(rule: Rule, anchor: String): String {
		val base = when (rule.kind) {
			Kind.NONE -> "不重复"
			Kind.DAILY -> "每天"
			Kind.WEEKLY -> {
				val days = (rule.weekdays.ifEmpty { listOf(isoWeekday(anchor)) }).sorted()
				val names = days.joinToString("、") { WEEKDAY_CHARS[it - 1].toString() }
				if (rule.biweekly) "每两周 周$names" else "每周$names"
			}
			Kind.MONTHLY ->
				if (rule.byWeekday) {
					val nthText = if (rule.nth in 1..4) "第${rule.nth}个" else "最后一个"
					"每月${nthText}周${WEEKDAY_CHARS[rule.monthWeekday - 1]}"
				} else "每月 ${if (rule.nth >= 1) rule.nth else anchor.substring(8, 10).toInt()} 日"
			Kind.YEARLY -> "每年 ${anchor.substring(5, 7).toInt()}/${anchor.substring(8, 10).toInt()}"
			Kind.INTERVAL -> "每 ${rule.intervalDays} 天"
		}
		val until = rule.until ?: return base
		val endY = until.substring(0, 4).toInt()
		val startText = "${anchor.substring(5, 7).toInt()}/${anchor.substring(8, 10).toInt()}"
		val endText = if (endY == anchor.substring(0, 4).toInt()) {
			"${until.substring(5, 7).toInt()}/${until.substring(8, 10).toInt()}"
		} else {
			"$endY/${until.substring(5, 7).toInt()}/${until.substring(8, 10).toInt()}"
		}
		return "$base · $startText–$endText"
	}

	/** 行内重复短语（无重复 = 空串）。 */
	fun text(ruleStr: String?, anchor: String?): String {
		if (ruleStr.isNullOrEmpty() || anchor.isNullOrEmpty()) return ""
		val rec = parse(ruleStr) ?: return ""
		if (!rec.repeats) return ""
		return " [重复:${describeCompact(rec, anchor)}]"
	}
}
