package io.github.m0use001.planability.ai

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-12-20 用户指令：写作助手（智能体）编辑界面把原「文风示例」输入框换成
 * 「文风反面示例」按钮 → 点击跳专门页面，把觉得「AI 味」的反面教材一条一条粘贴进去。
 *
 * 本守卫钉三处接线（源码断言）：
 * 1. 编辑页（WorkbenchExtraScreens）：原 styleExamples 输入框已撤、「文风反面示例」按钮在、
 *    专门页 StyleAntiExamplesPage 在（逐条列表 + 添加/编辑/删除）；
 * 2. ContextEngine：反面示例逐条 sanitize + 【文风反面示例（禁止模仿）】注入块在；
 * 3. AgentCard：styleAntiExamples 往返/宏展开（行为由 AgentCardTest 覆盖）。
 */
class AgentAntiExamplesWiringTest {

    private fun src(rel: String): String {
        val a = File("app/src/main/java/io/github/m0use001/planability/$rel")
        val b = File("src/main/java/io/github/m0use001/planability/$rel")
        val f = if (a.isFile) a else b
        assertTrue("源码不在了：${a.path} / ${b.path}", f.isFile)
        return f.readText(Charsets.UTF_8)
    }

    @Test
    fun `agent editor replaces styleExamples field with anti-example page entry`() {
        val s = src("ui/info/WorkbenchExtraScreens.kt")
        // 旧输入框已撤（value = card.styleExamples ... 的 OutlinedTextField 不在了）
        assertTrue(
            "原「文风示例」输入框还在——用户要求替换成「文风反面示例」按钮/专门页",
            "value = card.styleExamples" !in s,
        )
        // 按钮入口在 CardSections 内
        val cardSections = s.substringAfter("private fun CardSections(").substringBefore("/** 设定卡（世界书）管理")
        assertTrue("缺「文风反面示例」按钮", "\"文风反面示例\"" in cardSections)
        assertTrue("按钮未接专门页入口", "onOpenAntiExamples" in cardSections && "onOpenAntiExamples = { showAntiExamples = true }" in s)
        // 专门页：列表 + 逐条添加/编辑/删除 + 存回 card.styleAntiExamples
        val page = s.substringAfter("private fun StyleAntiExamplesPage(").substringBefore("private fun CardSections(")
        assertTrue("专门页缺添加按钮", "＋ 添加反面示例" in page)
        assertTrue("专门页缺逐条编辑", "\"编辑\"" in page && "editingIndex = i" in page)
        assertTrue("专门页缺逐条删除+确认", "确定删除第" in page)
        assertTrue("专门页缺空态指引", "还没有反面示例" in page)
        assertTrue(
            "专门页改动未写回 card.styleAntiExamples",
            "card = card.copy(styleAntiExamples = it)" in s,
        )
        assertTrue("专门页缺标题", "title = \"文风反面示例\"" in page || "title = \"文风反面示例\"" in s)
    }

    @Test
    fun `context engine injects anti examples block with sanitize`() {
        val ctx = src("ai/ContextEngine.kt")
        assertTrue("反面示例没进 prompt 注入块", "【文风反面示例（禁止模仿）】" in ctx)
        assertTrue("反面示例没逐条 sanitize", "styleAntiExamples = c.styleAntiExamples.take(12)" in ctx)
        assertTrue("反面示例没 append 到 sb", "card.styleAntiExamples.forEachIndexed" in ctx)
        // 注入位置：在【文风示例】块之后、工具段之前
        val styleIdx = ctx.indexOf("【文风示例】")
        val antiIdx = ctx.indexOf("【文风反面示例（禁止模仿）】")
        assertTrue("块序不对", styleIdx in 0 until antiIdx)
    }
}
