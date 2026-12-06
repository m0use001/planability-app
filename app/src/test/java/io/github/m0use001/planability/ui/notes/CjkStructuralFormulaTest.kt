package io.github.m0use001.planability.ui.notes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-12-03 用户「又是汉字被挤出，还有异常换行」（消息 8231，◆「辅助学习微积分」）。
 *
 * 两条真实公式都是**单条公式 + 结构内 \text{CJK}**（下标/括号里），无顶层连接词：
 *  - A：`\sum_{I_j\text{ 这些段}}\omega_i\Delta x_i\le 2M\cdot\frac{\varepsilon}{8M}=\frac{\varepsilon}{4}`
 *        旧行为：中文剥成公式下方标签「这些段」→ 被挤出。
 *  - B：`\sum_{\text{剩余部分}}\omega_i\Delta x_i\le\eta\cdot(\text{剩余部分总长})\le\frac{\varepsilon}{2(b-a)}\cdot(b-a)=\frac{\varepsilon}{2}`
 *        旧行为：剥完留空下标触发 splitDisplayCjkInline → 拆成 5 段行内流式 → 按宽度换行把 `)` 甩下一行。
 *
 * 修法：v77 已注册 CJK 外部字体，字体在位时（cjkRenderable=true）整块当一条公式渲，CJK 留在原位。
 * 本测试用 [splitMathSegmentsForTest] 显式跑两条分支，钉住新行为 + 旧行为不回退。
 */
class CjkStructuralFormulaTest {

    private val bodyA = "\\sum_{I_j\\text{ 这些段}}\\omega_i\\Delta x_i\\ \\le\\ 2M\\cdot\\frac{\\varepsilon}{8M}=\\frac{\\varepsilon}{4}"
    private val bodyB = "\\sum_{\\text{剩余部分}}\\omega_i\\Delta x_i\\ \\le\\ \\eta\\cdot(\\text{剩余部分总长})\\ \\le\\ \\frac{\\varepsilon}{2(b-a)}\\cdot(b-a)=\\frac{\\varepsilon}{2}"

    private fun segs(body: String, cjkRenderable: Boolean) =
        splitMathSegmentsForTest("$$" + body + "$$", cjkRenderable)

    @Test
    fun 字体在位_下标中文A_整块渲不剥标签() {
        val s = segs(bodyA, cjkRenderable = true)
        assertEquals("字体在位应合成一条块级公式：$s", 1, s.size)
        val m = s[0] as MathSeg.Math
        assertTrue("必须 display 块级", m.display)
        assertEquals("中文不许再剥成下方标签", "", m.labels)
        assertTrue("「这些段」必须留在公式里：\n${m.latex}", m.latex.contains("\\text{ 这些段}"))
    }

    @Test
    fun 字体在位_下标括号中文B_整块渲不拆行内() {
        val s = segs(bodyB, cjkRenderable = true)
        assertEquals("字体在位应合成一条块级公式（不许拆成行内多段）：$s", 1, s.size)
        val m = s[0] as MathSeg.Math
        assertTrue("必须 display 块级", m.display)
        assertEquals("中文不许再剥成下方标签", "", m.labels)
        assertTrue("「剩余部分」必须留在公式里：\n${m.latex}", m.latex.contains("\\text{剩余部分}"))
        assertTrue("「剩余部分总长」必须留在公式里：\n${m.latex}", m.latex.contains("\\text{剩余部分总长}"))
    }

    @Test
    fun 字体不在位_旧行为不回退_A剥标签() {
        // 字体未注册（JVM 单测/极端情况）：A 仍走剥标签老路，行为与改前一致。
        val s = segs(bodyA, cjkRenderable = false)
        assertEquals(1, s.size)
        val m = s[0] as MathSeg.Math
        assertEquals("这些段", m.labels)
        assertTrue("剥完公式不该含 CJK：\n${m.latex}", !m.latex.contains("这些段"))
    }

    @Test
    fun 字体不在位_旧行为不回退_B拆行内() {
        val s = segs(bodyB, cjkRenderable = false)
        assertTrue("旧路径应拆成多段行内混排：$s", s.size > 1)
        assertTrue("旧路径无块级段", s.filterIsInstance<MathSeg.Math>().none { it.display })
    }

    @Test
    fun 说明行仍回正文_不被整块吞进公式() {
        // `$$` 里模型写了说明行（≥2 汉字、无反斜杠）——即便字体在位也必须拆成正文，不许整块当公式。
        val s = segs("a=b\n其中 x 表示人数", cjkRenderable = true)
        assertTrue(
            "说明行必须回正文：$s",
            s.any { it is MathSeg.Txt && it.text.contains("表示人数") }
        )
    }

    @Test
    fun 顶层连接词仍整句行内_不被整块吞() {
        // 有顶层 CJK 连接词（两处独立 run）仍走 splitDisplaySentence 行内混排，与字体在位无关。
        val s = splitMathSegmentsForTest("\$\$\\text{当 }x>1\\text{ 时，有 }f(x)>0\$\$", cjkRenderable = true)
        assertTrue("仍应拆成多段行内：$s", s.size > 1)
        assertTrue("无块级段", s.filterIsInstance<MathSeg.Math>().none { it.display })
    }
}
