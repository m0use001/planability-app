package io.github.m0use001.planability.ui.notes

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * **LaTeX 环境（`\begin{…}`）支持矩阵探针**（2026-12-17 用户截图「渲染失败」）。
 *
 * 用户截图里模型原话写的是：
 * ```
 * \begin{gathered}u=\tan\frac x2 \longrightarrow \int\frac{du}{1-u^2} \longrightarrow \end{gathered}
 * ```
 * 屏上却是**等宽字体裸显**（`fallbackText` 的产物）——即渲染失败回退。
 *
 * 疑点：jlatexmath-android 0.2.0 的 `TeXFormulaSettings.xml` 里**搜不到 "gather"**
 * （连 `gather` 都零命中）——环境是动态注册的宏（`NewEnvironmentMacro`），
 * 到底哪些能用必须**实跑**，不能靠宏表猜。
 *
 * 本探针逐个环境实跑并打印结果，给「哪些环境能用」的**真实矩阵**。
 *
 * 真机禁跑（仪器化测试一律模拟器，见 AGENTS §4.2）。
 */
@RunWith(AndroidJUnit4::class)
class EnvSupportProbeTest {

    private val color = 0xFF000000.toInt()

    /**
     * **全链路探针**（2026-12-17 用户截图「渲染失败」）。
     *
     * 已实跑排除的可能：`LatexRender.bitmap()` 直接喂 latex **能渲**（连用户那条精确形态都 OK），
     * 所有 `\begin{…}` 环境（gathered/gather/aligned/align/cases/array/matrix/…）**全 OK**。
     * 所以失败在 **App 的预处理链路**：`splitMathSegments` → `normalizeLatex` 之后
     * 喂给渲染器的 latex 已经不是原来那条了。
     *
     * 本探针把「原文 → splitMathSegments → 产出的 latex → 渲染」整条链打印出来，
     * 看**哪一步把公式改坏了**。
     */
    @Test
    fun 全链路实跑() {
        val raw = "\\begin{gathered}u=\\tan\\frac x2 \\longrightarrow \\int\\frac{du}{1-u^2} \\longrightarrow \\end{gathered}"
        // 用户截图里这条是**带换行**的（\longrightarrow 后换行）——换行是新的变量，必须单测
        val withNewline = "\\begin{gathered}u=\\tan\\frac x2 \\longrightarrow\n\\int\\frac{du}{1-u^2} \\longrightarrow \\end{gathered}"
        listOf("无换行" to raw, "有换行" to withNewline).forEach { (nm, lx) ->
            val seg = splitMathSegments("$$$lx$$").filterIsInstance<MathSeg.Math>().firstOrNull()
            Log.i("EnvProbe", "NL $nm 分出=${seg != null}")
            if (seg != null) {
                Log.i("EnvProbe", "NL $nm latex = " + seg.latex.replace("\n", "\\n"))
                val ok = runCatching { LatexRender.bitmap(seg.latex, 40f, color) != null }
                    .getOrDefault(false)
                Log.i("EnvProbe", "NL $nm render = " + if (ok) "OK" else "FAIL")
            }
            // 直接喂渲染器（不经 split）
            val ok2 = runCatching { LatexRender.bitmap(lx, 40f, color) != null }.getOrDefault(false)
            Log.i("EnvProbe", "NL $nm direct = " + if (ok2) "OK" else "FAIL")
        }
        val segs = splitMathSegments("$$$raw$$")
        Log.i("EnvProbe", "RAW = " + raw)
        segs.forEach { seg ->
            when (seg) {
                is MathSeg.Math -> {
                    Log.i("EnvProbe", "MATH latex = " + seg.latex)
                    Log.i("EnvProbe", "MATH labels = " + seg.labels)
                    val ok = runCatching { LatexRender.bitmap(seg.latex, 40f, color) != null }
                        .getOrDefault(false)
                    Log.i("EnvProbe", "MATH render = " + if (ok) "OK" else "FAIL")
                }
                is MathSeg.Txt -> Log.i("EnvProbe", "TXT = " + seg.text)
                else -> Log.i("EnvProbe", "OTHER " + seg)
            }
        }
        // 分段（用户消息里公式是行内的，可能被 \n 或中文标点切开）
        val variants = listOf(
            "行内" to "$\\begin{gathered}u=\\tan\\frac x2 \\longrightarrow \\int\\frac{du}{1-u^2} \\longrightarrow \\end{gathered}$",
            "块级" to "$$\\begin{gathered}u=\\tan\\frac x2 \\longrightarrow \\int\\frac{du}{1-u^2} \\longrightarrow \\end{gathered}$$",
            "带前后文" to "前面文字\n\n$$\\begin{gathered}u=\\tan\\frac x2 \\longrightarrow \\int\\frac{du}{1-u^2} \\longrightarrow \\end{gathered}$$\n\n后面文字",
        )
        variants.forEach { (name, text) ->
            val segs2 = splitMathSegments(text)
            val maths = segs2.filterIsInstance<MathSeg.Math>()
            Log.i("EnvProbe", "VAR $name 段数=${segs2.size} 数学段=${maths.size}")
            maths.forEach { m ->
                Log.i("EnvProbe", "VAR $name latex = " + m.latex)
                val ok = runCatching { LatexRender.bitmap(m.latex, 40f, color) != null }
                    .getOrDefault(false)
                Log.i("EnvProbe", "VAR $name render = " + if (ok) "OK" else "FAIL")
            }
        }
    }

    @Test
    fun 环境支持矩阵实跑() {
        val samples = mapOf(
            "gathered" to "\\begin{gathered}u=\\tan\\frac x2 \\longrightarrow \\int\\frac{du}{1-u^2}\\end{gathered}",
            "gather" to "\\begin{gather}u=\\tan\\frac x2 \\end{gather}",
            "aligned" to "\\begin{aligned}u&=\\tan\\frac x2\\\\v&=\\int\\frac{du}{1-u^2}\\end{aligned}",
            "align" to "\\begin{align}u&=\\tan\\frac x2\\end{align}",
            "cases" to "\\begin{cases}x&x>0\\\\-x&x\\le0\\end{cases}",
            "array" to "\\begin{array}{cc}a&b\\\\c&d\\end{array}",
            "matrix" to "\\begin{matrix}a&b\\\\c&d\\end{matrix}",
            "bmatrix" to "\\begin{bmatrix}a&b\\\\c&d\\end{bmatrix}",
            "pmatrix" to "\\begin{pmatrix}a&b\\\\c&d\\end{pmatrix}",
            "split" to "\\begin{split}a&=b\\end{split}",
            "eqnarray" to "\\begin{eqnarray}a&=&b\\end{eqnarray}",
            "multline" to "\\begin{multline}a=b\\end{multline}",
            // ↓ 用户截图那条的**逐段拆解**：定位到底是哪个命令让整块失败
            "cmd_tan" to "u=\\tan\\frac x2",
            "cmd_longrightarrow" to "a \\longrightarrow b",
            "cmd_int_frac" to "\\int\\frac{du}{1-u^2}",
            "cmd_tan_frac" to "\\tan\\frac x2",
            "seg1" to "\\begin{gathered}u=\\tan\\frac x2\\end{gathered}",
            "seg2" to "\\begin{gathered}u=\\tan\\frac x2 \\longrightarrow b\\end{gathered}",
            "seg3" to "\\begin{gathered}u=a \\longrightarrow \\int\\frac{du}{1-u^2}\\end{gathered}",
            "seg4" to "\\begin{gathered}u=\\tan\\frac x2 \\longrightarrow \\int\\frac{du}{1-u^2} \\longrightarrow c\\end{gathered}",
            "trailing_arrow" to "\\begin{gathered}a \\longrightarrow \\end{gathered}",
            // 用户截图那条的**精确形态**：末尾箭头后直接接 \end{gathered}（箭头无内容）
            "user_exact" to "\\begin{gathered}u=\\tan\\frac x2 \\longrightarrow \\int\\frac{du}{1-u^2} \\longrightarrow \\end{gathered}",
            "user_exact_no_space" to "\\begin{gathered}u=\\tan\\frac x2\\longrightarrow\\int\\frac{du}{1-u^2}\\longrightarrow\\end{gathered}",
            "int_then_trailing_arrow" to "\\begin{gathered}\\int\\frac{du}{1-u^2} \\longrightarrow \\end{gathered}",
            "user_exact_plain" to "u=\\tan\\frac x2 \\longrightarrow \\int\\frac{du}{1-u^2} \\longrightarrow",
            "longrightarrow_alone" to "\\longrightarrow",
            "longrightarrow_after_frac" to "\\frac x2 \\longrightarrow b",
            "int_frac_alone" to "\\int\\frac{du}{1-u^2}",
            "int_then_frac" to "\\int\\frac{du}{1-u^2}\\longrightarrow c",
        )
        val sb = StringBuilder()
        samples.forEach { (name, latex) ->
            val ok: Boolean = runCatching { LatexRender.bitmap(latex, 40f, color) != null }
                .getOrDefault(false)
            sb.append(name).append(" = ").append(if (ok) "OK" else "FAIL").append('\n')
            Log.i("EnvProbe", "$name = " + if (ok) "OK" else "FAIL")
        }
        Log.i("EnvProbe", "MATRIX\n" + sb.toString())
        assertTrue("探针没跑出任何结果", sb.contains("="))
    }
}
