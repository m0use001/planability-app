package io.github.m0use001.planability.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.DpSize
import io.github.m0use001.planability.ui.theme.AppFonts
import java.time.LocalDate
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 位图组件的**画布基础设施**（与 [ClockArt] 同一套路：Glance 的 Text 吃不到应用字体，
 * 整块画成图，字体/字重/字号跟随外观页设置）：[Colors] 调色 + [artColors] 从色板取色、
 * [TextPainter]/[Sized] 按墨迹高度定尺绘制、[px]/[bitmapOf] 像素几何、[blockBg] 对比度闸。
 * 消费方：今日数据（TodayStatsArt）、屏幕使用时间（ScreenTimeArt）。
 *
 * 「今日」（合并款）与「多天总览」两款组件及其渲染函数（renderToday/renderRange）已于
 * 2026-11-28 按用户指令整删（补丁救不回，用户之后重做）——本轮只保留共用地基。
 */
internal object WidgetArt {

    /** 一套原始色（调用方从 WidgetPalette 取好 ARGB） */
    /** CJK 判断（字号参考字形与换行都靠它） */
    private fun isCjk(ch: Char?): Boolean =
        ch != null && (ch in '一'..'鿿' || ch in '　'..'〿')

    class Colors(
        val card: Int,
        val onCard: Int,
        val sub: Int,
        val primary: Int,
        val onPrimary: Int,
        val primaryContainer: Int,
        val onPrimaryContainer: Int,
        val secondaryContainer: Int,
        val onSecondaryContainer: Int,
        val tertiaryContainer: Int,
        val onTertiaryContainer: Int,
        /** 第二色家族彩面（WidgetPalette.clockCardColor，大时钟/倒数日卡的底）。
         *  带默认值：旧调用点不传也不受影响，只有需要彩面的位图组件取它。 */
        val clockFace: Int = 0,
        /** 主色强调数字（WidgetPalette.heroNumberColor）：本轮统一的「组件里那个主色大数字」。
         *  0 = 未提供，调用方退回 primary。带默认值是为了让旧布局缓存反序列化不炸。 */
        val heroNumber: Int = 0
    ) {
        val tertiary: Int = tertiaryContainer   // 圆点/点缀沿用第三色容器族
    }

    /** fg 以 [alpha] 叠在 bg 上（用于中性胶囊这类临时派生色） */
    private fun blend(fg: Int, bg: Int, alpha: Float): Int {
        val a = (alpha * 255).roundToInt()
        fun ch(v: Int, shift: Int) = (v shr shift) and 0xFF
        fun mix(shift: Int) = (ch(fg, shift) * a + ch(bg, shift) * (255 - a)) / 255
        return (0xFF shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
    }

    private fun luma(argb: Int): Float {
        val r = (argb shr 16 and 0xFF) / 255f
        val g = (argb shr 8 and 0xFF) / 255f
        val b = (argb and 0xFF) / 255f
        return 0.299f * r + 0.587f * g + 0.114f * b
    }

    /**
     * 事件块底色对比度闸（v51，2026-11-13 用户「内容颜色与背景混在一起」）：
     * 暗色下 tertiaryContainer（V≈0.3 的深紫蓝）压在 surfaceContainer 卡底上，
     * 亮度差实测只有 ~0.03（真机截图像素 47,46,98 vs 43,45,43）——块只剩色相可辨。
     * 这里按卡面明暗把容器色抬到 Δluma ≥ [minDelta]（暗色向白提、浅色向黑压），
     * 色相不变，只补亮度层。块上文字仍用 onCard（近白/近黑），两侧对比都还在。
     */
    internal fun blockBg(container: Int, card: Int, minDelta: Float = 0.14f): Int {
        val dark = luma(card) < 0.5f
        val l = luma(container)
        val target = if (dark) luma(card) + minDelta else luma(card) - minDelta
        val enough = if (dark) l >= target else l <= target
        if (enough) return container
        val k = ((if (dark) target - l else l - target) /
            (if (dark) 1f - l else l).coerceAtLeast(0.01f)).coerceIn(0f, 1f)
        // 注意 WidgetArt.blend(fg, bg, alpha) 的语义：**fg 是叠加层**（fg*α + bg*(1-α)）。
        // 参数写反就会变成「容器×(1-k) + 白×k」的近白板（12:39 真机首验实锤，
        // TodayStatsWidget.kt 里同款坑有前科）——底=容器、叠层=白/黑。
        return blend(if (dark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt(), container, k)
    }

    class TextPainter(ctx: Context, fontKey: String, weight: Int) {
        val base: Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = AppFonts.typeface(ctx, fontKey, weight)
        }

        /**
         * 按**墨迹高度**定字号。注意用**参考字形**（中文「国」/ 拉丁数字「0」）来换算，
         * 不是待画的那串自己：一/二/十 这类字形墨迹只有一条横线，用自己的墨迹算会把字号
         * 放大十几倍（月历周首行曾因此画出一条横贯好几列的白杠）。
         */
        fun sized(text: String, targetInk: Float, color: Int): Sized {
            val paint = Paint(base)
            paint.color = color
            paint.textSize = 100f
            val ref = if (isCjk(text.firstOrNull())) "国" else "0"
            val probe = Rect()
            paint.getTextBounds(ref, 0, ref.length, probe)
            paint.textSize = 100f * targetInk / probe.height().toFloat().coerceAtLeast(1f)
            val bounds = Rect()
            paint.getTextBounds(text, 0, text.length, bounds)
            return Sized(text, paint, bounds)
        }
    }

    class Sized(val text: String, val paint: Paint, val bounds: Rect) {
        val inkHeight: Float get() = bounds.height().toFloat()

        /**
         * 绘制。混排（CJK+拉丁/数字）时按 run 拆开、**墨迹底边对齐**后逐 run 画——
         * 单次 drawText 时 CJK 回退字形的墨迹会沉到拉丁基线以下（用户报「字符漂移」）：
         * 数字/字母贴基线，汉字却往下坠一截。纯单种文字走原路径，输出与旧版完全一致。
         * 放在 draw() 本体里，所有调用方（大时钟/屏幕使用时间）自动继承。
         */
        fun draw(canvas: Canvas, x: Float, inkTop: Float) {
            val runs = splitRuns(text)
            if (runs.size <= 1) {
                canvas.drawText(text, x, inkTop - bounds.top, paint)
                return
            }
            val commonBottom = (inkTop - bounds.top) + bounds.bottom
            var cx = x
            val rb = Rect()
            for ((_, seg) in runs) {
                paint.getTextBounds(seg, 0, seg.length, rb)
                canvas.drawText(seg, cx, commonBottom - rb.bottom, paint)
                cx += paint.measureText(seg)
            }
        }

        /** 兼容别名：对齐逻辑已下沉到 [draw] */
        fun drawAligned(canvas: Canvas, x: Float, inkTop: Float) = draw(canvas, x, inkTop)

        /** 水平居中于 [cx]（按墨迹，不是 advance），混排走 [drawAligned] */
        fun drawCentered(canvas: Canvas, cx: Float, inkTop: Float) {
            drawAligned(canvas, cx - (bounds.left + bounds.right) / 2f, inkTop)
        }

        /** 右对齐于 [right]（按墨迹右沿） */
        fun drawRight(canvas: Canvas, right: Float, inkTop: Float) {
            drawAligned(canvas, right - bounds.right, inkTop)
        }

        fun ellipsize(maxWidth: Float): Sized {
            if (paint.measureText(text) <= maxWidth) return this
            var t = text
            while (t.length > 1 && paint.measureText(t + "…") > maxWidth) t = t.dropLast(1)
            val bounds = Rect()
            paint.getTextBounds(t + "…", 0, t.length + 1, bounds)
            return Sized(t + "…", paint, bounds)
        }
    }

    /** CJK/非 CJK 连续段拆分（drawAligned 用） */
    private fun splitRuns(text: String): List<Pair<Boolean, String>> {
        val out = ArrayList<Pair<Boolean, String>>()
        for (ch in text) {
            val cjk = isCjk(ch)
            if (out.isNotEmpty() && out.last().first == cjk) {
                out[out.lastIndex] = cjk to (out.last().second + ch)
            } else {
                out.add(cjk to ch.toString())
            }
        }
        return out
    }

    private fun bitmapOf(w: Int, h: Int): Pair<Bitmap, Canvas> {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        return bmp to Canvas(bmp)
    }

    private fun px(size: DpSize, ctx: Context): Pair<Int, Int> {
        val density = ctx.resources.displayMetrics.density
        val w = (size.width.value * density).roundToInt().coerceIn(2, 4096)
        val h = (size.height.value * density).roundToInt().coerceIn(2, 4096)
        return w to h
    }

    /** 给同包的其它画布对象（ScreenTimeArt）用的薄封装：保持 px/bitmapOf 私有命名不动 */
    internal fun sizeOf(size: DpSize, ctx: Context): Pair<Int, Int> = px(size, ctx)
    internal fun newBitmap(w: Int, h: Int): Pair<Bitmap, Canvas> = bitmapOf(w, h)
}

/** 从色板取一套位图原始色（ARGB）；容器/on 色直接取自 ColorScheme（拼色改版已算好）。
 *  原在 TodayWidget.kt（已删），今日数据/屏幕使用时间组件仍在用，落此共居。 */
internal fun artColors(ctx: Context, size: DpSize): WidgetArt.Colors {
    val p = WidgetTheme.palette(ctx, size)
    val s = p.scheme
    return WidgetArt.Colors(
        card = p.artCard.toArgb(),
        onCard = p.artOnCard.toArgb(),
        sub = p.subColor.toArgb(),
        primary = p.accentColor.toArgb(),
        onPrimary = s.onPrimary.toArgb(),
        primaryContainer = p.artPrimaryContainer.toArgb(),
        onPrimaryContainer = p.artOnPrimaryContainer.toArgb(),
        secondaryContainer = s.secondaryContainer.toArgb(),
        onSecondaryContainer = s.onSecondaryContainer.toArgb(),
        tertiaryContainer = s.tertiaryContainer.toArgb(),
        onTertiaryContainer = s.onTertiaryContainer.toArgb(),
        clockFace = p.clockCardColor.toArgb(),
        heroNumber = p.heroNumberColor.toArgb()
    )
}
