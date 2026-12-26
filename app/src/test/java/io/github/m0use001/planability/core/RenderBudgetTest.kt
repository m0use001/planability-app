package io.github.m0use001.planability.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 页面渲染内存预算（2026-12-16 加）。
 *
 * 用户实报「叫 AI 读超大 PDF 闪退」：PDF 页按 2 倍渲染时**尺寸从没被管过**，
 * A0 海报一页 ×2 ≈ 128MB，超多页再叠上去 → 分配失败被系统直接杀进程（连 Java
 * 异常都来不及抛，runCatching 接不住）。
 *
 * 这里钉两条：
 * ① 纯函数 [RenderBudget.sizeFor] 的尺寸上限与「常规页不被降质」；
 * ② 源码级回归网——渲染处**不许**再出现 `page.width * 2` 这种无界分配。
 */
class RenderBudgetTest {

    private fun source(rel: String): String {
        var d = java.io.File("").absoluteFile
        while (d != null && !java.io.File(d, "settings.gradle.kts").exists()) d = d.parentFile
        return java.io.File(d, rel).readText()
    }

    @Test
    fun `A4 按 2 倍渲染不受影响（OCR 清晰度不能被降）`() {
        val (w, h) = RenderBudget.sizeFor(595, 842)
        assertEquals(1190, w)
        assertEquals(1684, h)
    }

    @Test
    fun `A0 海报被压到预算内（长边与像素双封顶）`() {
        val (w, h) = RenderBudget.sizeFor(2384, 3370)
        assertTrue("长边超限：$w×$h", maxOf(w, h) <= RenderBudget.MAX_EDGE)
        assertTrue("像素超限：$w×$h", w.toLong() * h.toLong() <= RenderBudget.MAX_PIXELS)
        // 仍然要看得见内容：不能缩成一小块
        assertTrue("缩得太狠：$w×$h", minOf(w, h) >= 1000)
    }

    @Test
    fun `极端大页不会 OOM（20000pt 见方）`() {
        val (w, h) = RenderBudget.sizeFor(20000, 20000)
        assertTrue(maxOf(w, h) <= RenderBudget.MAX_EDGE)
        assertTrue(w.toLong() * h.toLong() <= RenderBudget.MAX_PIXELS)
    }

    @Test
    fun `极端长宽比也守住像素上限`() {
        val (w, h) = RenderBudget.sizeFor(100, 20000)
        assertTrue(maxOf(w, h) <= RenderBudget.MAX_EDGE)
        assertTrue(w.toLong() * h.toLong() <= RenderBudget.MAX_PIXELS)
    }

    @Test
    fun `非法尺寸退化成 1x1 而不是崩`() {
        assertEquals(1 to 1, RenderBudget.sizeFor(0, 0))
        assertEquals(1 to 1, RenderBudget.sizeFor(-5, 100))
    }

    @Test
    fun `PDF 渲染处不许再出现无界的 width * 2 分配`() {
        val src = source("app/src/main/java/io/github/m0use001/planability/ai/office/PoiDocumentReader.kt")
        assertTrue(
            "PDF 渲染又写回了无界位图分配（page.width * 2）——超大 PDF 会再 OOM 闪退",
            !src.contains("page.width * 2") && !src.contains("page.height * 2")
        )
        assertTrue(
            "PDF 渲染必须走 RenderBudget 预算",
            src.contains("RenderBudget.sizeFor")
        )
    }
}
