package io.github.m0use001.planability.ui.home

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 5 分钟吸附开关接线门（2026-12-21 用户「计划调时间改成按每 5 分钟自动吸附，默认打开，
 * 可在更多设置关掉」）。每条都钉构造性判据（不钉中文词），植入故障会红。
 */
class DragSnap5MinWiringTest {

    private fun src(rel: String): String {
        val a = File("app/src/main/java/io/github/m0use001/planability/$rel")
        val b = File("src/main/java/io/github/m0use001/planability/$rel")
        val f = if (a.isFile) a else b
        assertTrue("源码不在：${a.path}/${b.path}", f.isFile)
        return f.readText(Charsets.UTF_8)
    }

    @Test
    fun `snap default 5 minutes and can be turned off`() {
        val cal = src("ui/home/CalendarView.kt")
        assertTrue("computeDropMillis 默认吸附步长必须是 5", "snapStep: Int = 5" in cal)
        assertTrue("拖动落点读开关（开=5/关=0）", "snapStep = if (planSettings.dragSnap5Min) 5 else 0" in cal)
        assertTrue("预览框与落库同开关", "if (planSettings.dragSnap5Min) 5 else 0" in cal && "snapMinute(rawMinute" in cal)
        assertTrue("commitDrop 也读开关（suspend 非 Composable 走 snapshot.value）",
            "Graph.settings.snapshot.value.dragSnap5Min" in cal)
    }

    @Test
    fun `setting defaults on and persists off`() {
        val repo = src("data/SettingsRepo.kt")
        assertTrue("字段默认必须开", "val dragSnap5Min: Boolean = true" in repo)
        assertTrue("KV 缺省=开（只有显式 '0' 才关）", "dragSnap5Min = all[\"toggle.dragSnap5Min\"] != \"0\"" in repo)
        assertTrue("关掉要落盘", "putRaw(\"toggle.dragSnap5Min\", if (new.dragSnap5Min) \"1\" else \"0\")" in repo)
        val more = src("ui/profile/ProfileScreens.kt")
        assertTrue("更多设置要有开关 UI 且可翻转",
            "settings.dragSnap5Min" in more && "it.copy(dragSnap5Min = !it.dragSnap5Min)" in more)
    }
}
