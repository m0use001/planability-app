package io.github.m0use001.planability.core

import io.github.m0use001.planability.ai.ptl.ToolExecImpls
import java.time.LocalDate

/**
 * 采集/审核时间文本 → (start, end) 毫秒（2026-12-26）。
 *
 * 背景：`extractPendingFromRaw` 以前只把模型给的时间写进 `PendingItem.timeText` 展示，
 * `suggestedStart=0` / `payload=""`，于是审核页点 ✓ 直接调 `PendingImporter.commit` 时：
 * 日程必报「日程入库需要开始时间」，待办则丢掉原文日期退回今天。这里把 timeText
 * 归一成与 `PendingImporter` 契约一致的毫秒（并写进 payload），保证审核→入库不丢时间；
 * 审核页「编辑」保存时也走同一函数，用户改时间后同样不会与 payload 脱节。
 */
object CaptureTimeHints {

    fun parse(raw: String): Pair<Long, Long> {
        val t = raw.trim()
        if (t.isEmpty()) return 0L to 0L
        // 24:00 是中文「当天结束」口径，不是合法时刻 → 23:59
        val norm = t.replace("24:00", "23:59")
        val start = ToolExecImpls.parseDateTime(norm) ?: dateOnly(norm) ?: return 0L to 0L
        val hasClock = Regex("\\d{1,2}:\\d{2}").containsMatchIn(norm)
        if (!hasClock) return start to 0L
        val range = Regex("(\\d{1,2}):(\\d{2})\\s*[-–—~至到]\\s*(\\d{1,2}):(\\d{2})").find(norm)
        val end = if (range != null) {
            runCatching {
                AppTime.millisOf(start.toLocalDate(), range.groupValues[3].toInt(), range.groupValues[4].toInt())
            }.getOrDefault(0L)
        } else 0L
        return start to end
    }

    /** 补 parseDateTime 未覆盖的「2026年12月30日」「12月30日」「星期六」等纯日期写法 */
    private fun dateOnly(t: String): Long? {
        val ymd = Regex("(\\d{4})\\s*年\\s*(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*[日号]?").find(t)
        if (ymd != null) {
            val d = runCatching {
                LocalDate.of(ymd.groupValues[1].toInt(), ymd.groupValues[2].toInt(), ymd.groupValues[3].toInt())
            }.getOrNull() ?: return null
            return AppTime.dayKey(d)
        }
        val md = Regex("(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*[日号]").find(t)
        if (md != null) {
            val today = AppTime.today()
            val d = runCatching {
                LocalDate.of(today.year, md.groupValues[1].toInt(), md.groupValues[2].toInt())
            }.getOrNull() ?: return null
            return AppTime.dayKey(d)
        }
        val wd = Regex("(周|星期)([一二三四五六日天])").find(t) ?: return null
        return ToolExecImpls.parseDateTime(wd.value)
    }
}
