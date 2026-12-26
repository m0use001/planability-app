package app.ui

import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** P2.5 门：四卡纯逻辑（渲染无关，单测直跑）——每条都做过植入故障验证。 */
class ChatCardsTest {

    @Test
    fun `step label keeps chapter numbers and strips list indices`() {
        // 手机 2026-11-19「3.8 反导数」被吃成「1. 8 反导数」的回归门
        val chapter = cardStepLabel("3.8 反导数：定义与公式表")
        assertFalse(chapter.showIndex, "章节号不套自动序号")
        assertEquals("3.8 反导数：定义与公式表", chapter.text)
        val list = cardStepLabel("1. 锁定范围")
        assertTrue(list.showIndex)
        assertEquals("锁定范围", list.text)
        assertEquals("2024 年的计划", cardStepLabel("2024 年的计划").text, "≥3 位数字不是序号")
    }

    @Test
    fun `qa options accept comma string from model`() {
        // mimo-v2.6 实测把 options 写成逗号分隔字符串
        val j = JSONObject("""{"questions":[{"q":"什么时候?","options":"今天,明天,\"明天\""}]}""")
        val opts = qaOptions(j)
        assertEquals(listOf("今天", "明天", "明天"), opts[0])
    }

    @Test
    fun `qa answer text prefers custom input over placeholder`() {
        val j = JSONObject("""{"questions":[{"q":"去哪?","options":["家里","学校"]}]}""")
        val normal = qaAnswerText(j, listOf(1))
        assertTrue(normal.contains("学校") && normal.contains("1. 去哪?"))
        val custom = qaAnswerText(j, listOf(ChatComp.CUSTOM_INDEX), mapOf(0 to "图书馆"))
        assertTrue(custom.contains("图书馆"), "自定义输入优先")
    }

    @Test
    fun `schedule and checklist request texts carry original items`() {
        val sched = JSONObject("""{"items":[{"title":"数学","start":"明天 21:00","end":"22:00","location":"图书馆"}]}""")
        val items = scheduleItems(sched)
        assertEquals("数学", items[0].first)
        assertTrue(items[0].second.contains("21:00"))
        assertTrue(scheduleRequestText(items).contains("schedule_create"))
        val check = JSONObject("""{"items":["买菜","复习"]}""")
        val text = checklistRequestText(check, listOf(1))
        assertTrue(text.contains("复习") && !text.contains("买菜"), "只送勾选项")
    }
}
