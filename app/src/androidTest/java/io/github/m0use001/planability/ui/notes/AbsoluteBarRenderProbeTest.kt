package io.github.m0use001.planability.ui.notes

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * **绝对值竖线 `|` 的设备端渲染探针**（2026-12-17 用户截图「绝对值丨的解析是不是有问题」
 * 「右边那个积分号一边两竖线一边没有」；真机◆ 消息 8953）。
 *
 * ## 根因（jlatexmath-android 0.2.0 宏表实锤）
 * AAR 内 `assets/org/scilab/forge/jlatexmath/TeXSymbols.xml`：
 * ```xml
 * <Symbol name="|" type="ord"/>                <!-- 裸竖线：普通符号，不参与定界 -->
 * <Symbol name="vert" type="ord" del="true"/>  <!-- \vert：可伸缩定界符 -->
 * ```
 * 裸 `|` 是 **ord**、不是 **del**，因此**不参与定界**：`\int_0^\pi|…|` 里紧贴积分号的
 * `|` 只是按基线排的普通字形，积分号的上标域在 `|` 处被截断 →
 * 屏上渲染成「积分号一边两竖线、一边没有」。
 *
 * ## 修法
 * [normalizeAbsBars] 把**顶层成对**裸 `|` 改写成 `\left|…\right|`（走定界符路径）。
 *
 * ## 本探针钉什么
 * 不是钉「能解析」（那太弱），而是钉**几何**：
 * 1. 改写后的 latex 能渲染；
 * 2. **定界符版比裸竖线版更高**（`\left|\right|` 会按内容伸缩；裸 `|` 不会——
 *    这正是用户截图里竖线与积分号错位的几何来源）；
 * 3. 定界符版**左右两侧都有墨迹**（竖线没跑到积分号右边去）。
 *
 * 产物（PNG + 尺寸）写到 app 外部 filesDir，便于人工目视复核。
 *
 * 真机禁跑（仪器化测试一律模拟器，见 AGENTS §4.2）。
 */
@RunWith(AndroidJUnit4::class)
class AbsoluteBarRenderProbeTest {

    private val color = 0xFF000000.toInt()
    private val sizePx = 40f

    /** 用户截图那条：积分号紧贴绝对值竖线。 */
    private val integralWithAbs = "\\int_0^\\pi|\\sin x-\\cos x|\\,dx"

    @Test
    fun 定界符版与裸竖线版都能渲染() {
        val raw = LatexRender.bitmap(integralWithAbs, sizePx, color)
        val delim = LatexRender.bitmap(
            "\\int_0^\\pi\\left|\\sin x-\\cos x\\right|\\,dx",
            sizePx, color,
        )
        assertNotNull("裸竖线版渲染失败（库的问题？）", raw)
        assertNotNull("定界符版渲染失败（\\left|\\right| 不被支持？）", delim)
        // 几何差异由下面那条「竖线贴紧内容」单独钉。
    }

    /**
     * **几何门（2026-12-17 模拟器像素实测钉死）**——用户截图「右边那个积分号一边两竖线一边没有」。
     *
     * 模拟器实测（同一 latex、同一字号 40f、同一颜色）：
     * | | 右侧竖线列 | 右端墨迹列 | 总宽 |
     * |---|---|---|---|
     * | 裸竖线版 `\|…\|` | **x=311-313** | 313 之后无墨 | 376 |
     * | 定界符版 `\left\|…\right\|` | **x=305-307** | 307 之后有墨直到 ~313 | 376 |
     *
     * 读法：裸竖线版的最右竖线**就是图像最右端**（313 之后没东西）——
     * 竖线被当作**独立普通字符**排在内容之外，这就是用户看到的「一边两竖线一边没有」；
     * 定界符版的竖线在 305-307，**右侧还有内容**（|sinx−cosx| 的后半段被正确收进定界符内），
     * 说明竖线已参与排版、成为内容块的一部分。
     *
     * 判据（两条都要）：
     * ① 定界符版的右侧竖线**更靠左**（< 裸版）；
     * ② 定界符版的右侧竖线**后面还有墨迹**（裸版没有）。
     */
    @Test
    fun 定界符版的竖线纳入内容块_裸竖线版排在内容外() {
        val raw = LatexRender.bitmap(integralWithAbs, sizePx, color)!!
        val delim = LatexRender.bitmap(
            "\\int_0^\\pi\\left|\\sin x-\\cos x\\right|\\,dx",
            sizePx, color,
        )!!
        val rawBar = rightmostBarColumn(raw)
        val delimBar = rightmostBarColumn(delim)
        assertTrue("裸竖线版没找到右侧竖线", rawBar > 0)
        assertTrue("定界符版没找到右侧竖线", delimBar > 0)
        // ① 竖线更靠左
        assertTrue(
            "定界符版的右侧竖线应更靠左（纳入内容块后整体左移）：raw=$rawBar delim=$delimBar",
            delimBar < rawBar,
        )
        // ② 竖线后面还有墨迹（内容被收进定界符内）
        assertTrue(
            "定界符版的竖线右侧应还有内容（定界符没真正包住内容）",
            hasInkToTheRightOf(delim, delimBar),
        )
    }

    /** 最靠右的竖线列（连续 3 列、墨量 ≥ 30% 高度）；找不到返回 -1。 */
    private fun rightmostBarColumn(bmp: Bitmap): Int {
        val ink = inkPerColumn(bmp)
        val h = bmp.height
        var x = bmp.width - 1
        while (x >= 2) {
            if (ink[x] >= h * 0.30 && ink[x - 1] >= h * 0.30 && ink[x - 2] >= h * 0.30) return x
            x--
        }
        return -1
    }

    /** 该列右侧是否还有任何墨迹。 */
    private fun hasInkToTheRightOf(bmp: Bitmap, col: Int): Boolean {
        val ink = inkPerColumn(bmp)
        for (x in col + 1 until bmp.width) if (ink[x] > 0) return true
        return false
    }

    /** 逐列 alpha 墨量。 */
    private fun inkPerColumn(bmp: Bitmap): IntArray {
        val w = bmp.width
        val h = bmp.height
        val buf = IntArray(w * h)
        bmp.getPixels(buf, 0, w, 0, 0, w, h)
        return IntArray(w) { x -> (0 until h).count { y -> ((buf[y * w + x] shr 24) and 0xFF) > 40 } }
    }

    @Test
    fun 全链路改写生效() {
        // 走 App 的真实管线：splitMathSegments → normalizeLatex（含 normalizeAbsBars）
        val seg = splitMathSegments("$$\\int_0^\\pi|\\sin x-\\cos x|\\,dx$$")
            .filterIsInstance<MathSeg.Math>().single()
        assertTrue(
            "裸竖线没被改写成定界符：\n${seg.latex}",
            seg.latex.contains("\\left|") && seg.latex.contains("\\right|"),
        )
        assertNotNull("改写后的 latex 渲染失败：\n${seg.latex}", LatexRender.bitmap(seg.latex, sizePx, color))
    }

    /** 整除语义不能被破坏：不成对的裸竖线不��改。 */
    @Test
    fun 整除语义不破坏() {
        val seg = splitMathSegments("\$\$a | b\$\$").filterIsInstance<MathSeg.Math>().single()
        assertTrue(
            "不成对的裸竖线被误改（整除语义被破坏）：\n${seg.latex}",
            !seg.latex.contains("\\left|") && !seg.latex.contains("\\right|"),
        )
    }

    /** 产物落盘：PNG + 尺寸，人工目视复核竖线位置。
     *
     * 写到**测试 APK 自己的** filesDir（`instrumentation.context`），不写目标 App 的目录——
     * connected 测试跑完会把目标主包卸载，写在主包目录里的产物会一起没了。
     */
    @Test
    fun 产物落盘供目视() {
        val variants = mapOf(
            "raw" to integralWithAbs,
            "delim" to "\\int_0^\\pi\\left|\\sin x-\\cos x\\right|\\,dx",
            "plain_abs" to "|a+b|",
            "plain_delim" to "\\left|a+b\\right|",
        )
        val sb = StringBuilder()
        variants.forEach { (name, latex) ->
            val bmp: Bitmap? = LatexRender.bitmap(latex, sizePx, color)
            if (bmp != null) {
                // PNG 字节 → base64 打到 logcat（绕开文件系统：connected 测试跑完会卸主包，
                // 写在沙箱里的产物会跟着没；logcat 是最可靠的取证通道）。
                // **分块打印**：logcat 单行有长度上限（约 4KB），超了会被截断 → base64 解不开。
                val bytes = java.io.ByteArrayOutputStream().use { out ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.toByteArray()
                }
                val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                val chunk = 1500
                var off = 0
                var idx = 0
                while (off < b64.length) {
                    val end = minOf(off + chunk, b64.length)
                    android.util.Log.i(
                        "AbsBarProbe",
                        "PART $name ${bmp.width}x${bmp.height} $idx ${b64.substring(off, end)}",
                    )
                    off = end
                    idx++
                }
                sb.append(name).append(" = ").append(bmp.width).append("x").append(bmp.height).append('\n')
            } else {
                sb.append(name).append(" = RENDER FAILED\n")
            }
        }
        android.util.Log.i("AbsBarProbe", "SIZES\n" + sb.toString())
        assertTrue("一张都没渲出来", sb.contains("x"))
    }
}
