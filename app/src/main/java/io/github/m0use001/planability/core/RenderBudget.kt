package io.github.m0use001.planability.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 页面渲染的**内存预算**（2026-12-16 加，用户实报「叫 AI 读超大 PDF 闪退」）。
 *
 * ## 为什么要有这个
 * PDF/PPT 页按 2 倍渲染（小字 OCR 识别率更好）是老规矩，但**尺寸从没被管过**：
 * - A4（595×842 pt）×2 = 1190×1684 → 8MB/页，正常；
 * - A0 海报（2384×3370 pt）×2 = 4768×6740 → **128MB/页**；
 * - 再叠「超多页」，一次分配就把进程顶进 OOM——Android 多半直接**杀进程**（闪退，
 *   连 Java 异常都来不及抛，runCatching 接不住）。
 *
 * 所以规则是：**默认仍按 2 倍渲染，但长边与像素总量都封顶，超了就等比缩小**——
 * 小页保持清晰（不影响 OCR 质量），巨页降尺寸（宁可 OCR 差一点也不闪退）。
 */
object RenderBudget {

    /** 单页位图长边上限（px）。A4 的 2 倍（1684）远在其内，不影响常规文档。 */
    const val MAX_EDGE = 2600

    /** 单页位图像素总量上限（4M px × 4B ≈ 16MB ARGB_8888）。 */
    const val MAX_PIXELS = 4_000_000L

    /**
     * 给定页面尺寸（pt）与目标倍率，算出**安全的位图尺寸**（px）。
     * 纯函数，可单测；返回宽高都 ≥ 1。
     */
    fun sizeFor(w: Int, h: Int, targetScale: Float = 2f): Pair<Int, Int> {
        if (w <= 0 || h <= 0) return 1 to 1
        val longEdge = max(w, h)
        var scale = targetScale.coerceAtLeast(0.01f)
        // ① 长边封顶
        if (longEdge * scale > MAX_EDGE) scale = MAX_EDGE.toFloat() / longEdge
        // ② 像素总量封顶（长宽比极端时，光靠长边封顶仍可能过大）
        val pixels = w.toLong() * h.toLong()
        if (pixels > 0) {
            val allowed = sqrt(MAX_PIXELS.toDouble() / pixels.toDouble()).toFloat()
            if (allowed < scale) scale = allowed
        }
        val bw = max(1, (w * scale).roundToInt())
        val bh = max(1, (h * scale).roundToInt())
        return min(bw, MAX_EDGE) to min(bh, MAX_EDGE)
    }
}
