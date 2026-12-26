package io.github.m0use001.planability.ui.plan

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 2026-12-21 用户「5分钟吸附开关应该放在我的页面的更多设置，同时检查日历界面时间轴
 * 拖动5分钟吸附是否正常」防回归钉：
 * - 时间选择器**不再**自带局部开关，改为读全局 SettingsRepo.dragSnap5Min
 *   （就是「我的 → 更多设置 → 计划 → 拖时间按 5 分钟吸附」，默认开）。
 * - 日历时间轴（CalendarView）与选择器共用同一处开关。
 * - 吸附落点都落到 5 分钟刻度且不越界 1440。
 */
class TimeRangePickerSnap5Test {

    private fun src(rel: String): String {
        val root = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "app/src/main/java/io/github/m0use001/planability").isDirectory }
        assertTrue("找不到仓库根", root != null)
        val f = File(root!!, "app/src/main/java/io/github/m0use001/planability/$rel")
        assertTrue("$rel 不在了", f.isFile)
        return f.readText(Charsets.UTF_8)
    }

    @Test
    fun `时间选择器读全局dragSnap5Min且不自带开关`() {
        val code = src("ui/edit/TimeRangePicker.kt")
        assertTrue("时间选择器未读全局 dragSnap5Min",
            code.contains("val snap5 = settings.dragSnap5Min"))
        assertTrue("时间选择器仍有局部开关残迹（顶栏 FilterChip）",
            !code.contains("FilterChip") && !code.contains("\"5分钟吸附\""))
        assertTrue("未 collectAsState 设置快照",
            code.contains("Graph.settings.snapshot.collectAsState()"))
    }

    @Test
    fun `全局开关在更多设置里且默认开`() {
        val repo = src("data/SettingsRepo.kt")
        assertTrue("SettingsRepo 无 dragSnap5Min 字段",
            repo.contains("val dragSnap5Min: Boolean = true"))
        val profile = src("ui/profile/ProfileScreens.kt")
        assertTrue("更多设置里没有「拖时间按 5 分钟吸附」行",
            profile.contains("拖时间按 5 分钟吸附"))
        assertTrue("更多设置开关未写回 dragSnap5Min",
            profile.contains("it.copy(dragSnap5Min = !it.dragSnap5Min)"))
    }

    @Test
    fun `日历时间轴拖动也走全局5分钟吸附`() {
        val cal = src("ui/home/CalendarView.kt")
        assertTrue("日历落库未读全局 dragSnap5Min",
            cal.contains("if (Graph.settings.snapshot.value.dragSnap5Min) 5 else 0"))
        assertTrue("日历缺 snapMinute 吸附纯函数", cal.contains("fun snapMinute"))
        assertTrue("日历拖动预览未走吸附",
            cal.contains("snapMinute(rawMinute.toLong(), if (planSettings.dragSnap5Min) 5 else 0)"))
    }

    @Test
    fun `整块平移和把手都消费snap5且不越界`() {
        val code = src("ui/edit/TimeRangePicker.kt")
        assertTrue("整块平移未消费 snap5", code.contains("if (snap5Drag) ns = ((ns + 2) / 5) * 5"))
        assertTrue("把手未消费 snap5", code.contains("if (snap5Now) ((raw + 2) / 5) * 5 else raw"))
        assertTrue("整块平移吸附后未收敛", code.contains("ns = ns.coerceIn(0, 24 * 60 - dur)"))
        assertTrue("把手吸附后未收敛", code.contains("val next = target.coerceIn(range.first, range.last)"))
        assertTrue("1440 收口防线没了", code.contains("LocalTime.of(23, 59)"))
    }
}
