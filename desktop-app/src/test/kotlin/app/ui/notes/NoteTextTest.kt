package app.ui.notes

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * NoteText 纯函数门（第七批，2026-12-20 phone-c）：钉住与手机 NotePreview / MarkdownMarkers
 * 同口径的行为。边界用例来自手机真机实锤教训（splitHeading 的 "amma" 事故、
 * marker transform 的 OffsetMapping.Identity 约束）。
 */
class NoteTextTest {

    @Test
    fun `stripLine washes markdown structure`() {
        assertEquals("Alpha", NoteText.stripLine("# Alpha"))
        assertEquals("二、第一组", NoteText.stripLine("## 二、第一组"))
        assertEquals("买菜", NoteText.stripLine("- [ ] 买菜"))
        assertEquals("买菜", NoteText.stripLine("- [x] 买菜"))
        assertEquals("· 项", NoteText.stripLine("- 项"))
        assertEquals("x", NoteText.stripLine("1. x"))
        assertEquals("引用", NoteText.stripLine("> 引用"))
        assertEquals("粗 斜", NoteText.stripLine("**粗** `斜`"))
        assertEquals("B", NoteText.stripLine("[[A|B]]"))
        assertEquals("A", NoteText.stripLine("[[A#节]]"))
        assertEquals("文字", NoteText.stripLine("[文字](http://x)"))
        assertEquals("", NoteText.stripLine("![img](x)"))
        assertEquals("a · b", NoteText.stripLine("| a | b |"))
    }

    @Test
    fun `flatten washes list preview like phone`() {
        // 手机真机教训：列表行直接 take(content) 把原始 # 与 [[ ]] 糊到脸上
        assertEquals("二、第一组 内容", NoteText.flatten("# 二、第一组\n二、第一组 内容", title = "二、第一组"))
        assertEquals("· 甲 · 乙", NoteText.flatten("- 甲\n- 乙"))
        assertEquals("（还没有正文）", NoteText.flatten(""))
        assertEquals("see 别名", NoteText.flatten("see [[A|别名]]"))
    }

    @Test
    fun `wordCount counts CJK per char and latin per word`() {
        assertEquals(2, NoteText.wordCount("你好"))
        assertEquals(2, NoteText.wordCount("hello world"))
        assertEquals(4, NoteText.wordCount("你好 hello world"))
        assertEquals(0, NoteText.wordCount("   "))
    }

    @Test
    fun `firstLineTitle derives title like phone saveDraft`() {
        assertEquals("标题", NoteText.firstLineTitle("# 标题\n\n正文"))
        assertEquals("", NoteText.firstLineTitle(""))
        assertEquals("", NoteText.firstLineTitle("   \n  "))
        // 30 字截断（手机同口径）
        assertEquals("一".repeat(30), NoteText.firstLineTitle("一".repeat(40)))
    }

    @Test
    fun `splitHeading does not eat the first char`() {
        // 真机教训：按匹配长度截会把首字切掉（"# Gamma" → "amma"）
        assertEquals(1 to "Gamma", NoteText.splitHeading("# Gamma"))
        assertEquals(2 to "二、组", NoteText.splitHeading("##  二、组"))
        assertEquals(null, NoteText.splitHeading("###"))
        assertEquals(null, NoteText.splitHeading("no"))
    }

    @Test
    fun `marker ranges merge overlapping hits`() {
        assertTrue(0..0 in MarkdownMarkers.ranges("# t"), "标题符要弱化")
        assertTrue(0..0 in MarkdownMarkers.ranges("- item"), "列表符要弱化")
        assertTrue(0..0 in MarkdownMarkers.ranges("> quote"), "引用符要弱化")
        // ** 两处打点各自成段（正文 'b' 不染）
        assertEquals(listOf(0..1, 3..4), MarkdownMarkers.ranges("**b**"))
        // 围栏行整段合并（``` + 语言名连续打点 → 一段）
        assertEquals(listOf(0..8), MarkdownMarkers.ranges("```kotlin\nval x"))
    }

    @Test
    fun `marker transform keeps text identity`() {
        val t = MarkdownMarkerTransform(Color.Gray)
        val input = AnnotatedString("```x\ny```")
        val out = t.filter(input)
        assertEquals(input.text, out.text.text, "只着色不改字（手机 OffsetMapping.Identity 约束）")
    }
}