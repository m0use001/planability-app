package io.github.m0use001.planability.ui.notes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **绝对值竖线 `|` 的解析修复**（2026-12-17 用户截图 + 用户原话「绝对值丨的解析是不是有问题」
 * 「右边那个积分号一边两竖线一边没有」）。
 *
 * ## 现象（真机，◆ 消息 8953）
 * 源公式（模型原文）：
 * ```
 * $$\int_0^\pi|\sin x-\cos x|\,dx=\int_0^{\pi/4}(...)\,dx+\int_{\pi/4}^{\pi}(...)\,dx$$
 * ```
 * 屏上渲染成：`|∫| ≤ ∫|` 这种**竖线与积分号错位**的形态——
 * 右边那个积分号**一边两竖线、一边没有**。
 *
 * ## 根因（jlatexmath-android 0.2.0 宏表实锤）
 * AAR 内 `assets/org/scilab/forge/jlatexmath/TeXSymbols.xml`：
 * ```xml
 * <Symbol name="|" type="ord"/>            <!-- 裸竖线：普通符号，不参与定界 -->
 * <Symbol name="vert" type="ord" del="true"/>   <!-- \vert：可伸缩定界符 -->
 * ```
 * 裸 `|` 是 **ord**（普通字符），不是 **del**（定界符）。于是 `\int_0^\pi|…|` 里，
 * 紧贴积分号的 `|` 只是按基线排的普通字形，**不参与积分号上下限的边界计算**——
 * 积分号的「上标域」在 `|` 处被截断，`|` 落到积分号右侧基线，
 * 视觉上就成了「积分号一边两竖线、一边没有」。
 *
 * ## 修法
 * 把**成对的顶层裸 `|`** 改写成 `\left| … \right|`（del 定界符），
 * 让 jlatexmath 走定界符路径——与已有的 `\lvert`/`\rvert` → `\vert` 改写同一思路
 * （见 [normalizeLatex] 里的 2026-11-12 那条先例）。
 *
 * ## 为什么必须**成对才改**
 * 裸 `|` 还有别的含义：
 * - 整除 `a | b`（**不成对**，不能改）
 * - 条件概率 `P(A|B)`（不成对）
 * - 嵌套在 `{}`/`()`/`\left…\right` 内部的竖线（已在别的分组里）
 * 所以只改**同一公式内能配成对**的顶层竖线；奇数个整条不动。
 *
 * 实现见生产代码 [normalizeAbsBars]（本测试直接引用它，不复制实现——
 * 复制就会漂，改生产代码时测试不响 = 假门）。
 */
class AbsoluteBarDelimTest {

    @Test
    fun 用户实录_积分号旁裸竖线改成定界符() {
        val src = "\\int_0^\\pi|\\sin x-\\cos x|\\,dx"
        val out = normalizeAbsBars(src)
        assertTrue("裸竖线没改写成定界符：$out", out.contains("\\left|"))
        assertTrue("闭竖线没改写成定界符：$out", out.contains("\\right|"))
        // 关键：定界符必须包住被取绝对值的**整体**
        assertEquals(
            "\\int_0^\\pi\\left|\\sin x-\\cos x\\right|\\,dx",
            out
        )
    }

    @Test
    fun 成对竖线全部改写() {
        assertEquals(
            "\\left|a+b\\right|",
            normalizeAbsBars("|a+b|")
        )
    }

    @Test
    fun 奇数竖线不改_整除语义不能破() {
        // a | b（整除）：不成对，绝不能改
        assertEquals("a | b", normalizeAbsBars("a | b"))
        // 条件概率 P(A|B)：不成对
        assertEquals("P(A|B)", normalizeAbsBars("P(A|B)"))
    }

    @Test
    fun 花括号内的竖线不动() {
        // 嵌套在 {} 里的裸竖线不是绝对值
        assertEquals("\\frac{a|b}{c}", normalizeAbsBars("\\frac{a|b}{c}"))
    }

    @Test
    fun 已有定界符不动() {
        assertEquals("\\left|a\\right|", normalizeAbsBars("\\left|a\\right|"))
    }

    @Test
    fun 真机实录_三段积分整式逐段正确() {
        // 用户截图里那条长公式：只有**第一段**带绝对值，后两段是去绝对值后的分段积分
        val src = "\\int_0^\\pi|\\sin x-\\cos x|\\,dx=\\int_0^{\\pi/4}(\\cos x-\\sin x)\\,dx" +
            "+\\int_{\\pi/4}^{\\pi}(\\sin x-\\cos x)\\,dx"
        val out = normalizeAbsBars(src)
        // 一对 → 一个 \left| + 一个 \right|
        assertEquals("开定界符数量不对：$out", 1, Regex("\\\\left\\|").findAll(out).count())
        assertEquals("闭定界符数量不对：$out", 1, Regex("\\\\right\\|").findAll(out).count())
        // 关键：绝对值只包住 sin-cos 那段，不能把整个公式吞进去
        assertTrue("绝对值范围错了：$out", out.contains("\\left|\\sin x-\\cos x\\right|"))
        // 后两段的积分号旁不能凭空多出竖线
        assertEquals("总竖线数不对：$out", 2, Regex("\\\\(?:left|right)\\|").findAll(out).count())
    }
}
