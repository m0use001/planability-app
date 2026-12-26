package io.github.m0use001.planability.ui.info

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **前缀缓存命中率的显示位置**（2026-12-19 用户拍板）。
 *
 * 12-18 修「AI输出时掉帧」（工具子集打穿 DeepSeek 前缀缓存，96.5%→18.5%）时，
 * 命中率被摆到会话顶栏最显眼处。用户后来反馈顶栏太挤：
 * 「放进上下文菜单」→ 顶栏胶囊与输入区信息行两处都撤，只在**上下文面板头部**
 * 显示（「当前总上下文 ≈ N tokens · 缓存 X%」）。
 *
 * 钉三件事（源码级守卫）：
 * 1. 顶栏/信息行的旧胶囊必须已删（`"缓存 ${state.cacheHitPct}"` 不许再出现）；
 * 2. 上下文面板头部必须接上（读 `uiState.cacheHitPct`）；
 * 3. 端点没上报（-1）必须不显示——绝不显示假 0。
 */
class CacheHitPanelGuardTest {

    /** 单测工作目录是模块目录（app/），双候选找源码；找不到直接红，绝不静默跳过。 */
    private fun source(moduleRel: String): String {
        val cands = listOf(File(moduleRel), File("app", moduleRel))
        val f = cands.firstOrNull { it.isFile }
        assertTrue("源码不在了：$moduleRel（候选：${cands.map { it.path }}）", f != null)
        return f!!.readText(Charsets.UTF_8).replace("\r\n", "\n")
    }

    @Test
    fun `顶栏与信息行的缓存胶囊必须已删`() {
        val s = source("src/main/java/io/github/m0use001/planability/ui/info/ChatScreen.kt")
        assertFalse(
            "顶栏/信息行旧胶囊（state.cacheHitPct）还在——缓存命中率应只在上下文面板显示",
            s.contains("缓存 \${state.cacheHitPct}")
        )
    }

    @Test
    fun `上下文面板头部接上缓存命中率`() {
        val s = source("src/main/java/io/github/m0use001/planability/ui/info/ChatScreen.kt")
        assertTrue("上下文面板头部没显示缓存命中率", s.contains("· 缓存 \${uiState.cacheHitPct}%"))
        assertTrue("面板没按「没上报就不显示」判空", s.contains("uiState.cacheHitPct >= 0"))
    }

    @Test
    fun `面板里单列一行显示最近一轮缓存命中且低命中标红`() {
        val s = source("src/main/java/io/github/m0use001/planability/ui/info/ChatScreen.kt")
        assertTrue("面板里没有「最近一轮缓存命中」单列行", s.contains("最近一轮缓存命中"))
        assertTrue("没按命中率 <30 标 error 色", s.contains("uiState.cacheHitPct in 0 until 30"))
        assertTrue("没保留「端点未上报就显示暂无数据」的口径", s.contains("暂无数据"))
    }
}
