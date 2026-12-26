package io.github.m0use001.planability.ai.office

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 超大 PDF 不许走 PDFBox（2026-12-20 真机闪退）。
 *
 * 事故：微积分教材 `Calculus(9th Edition)-…pdf` = **270MB / 783 页扫描件**。
 * 每次读「第 289–296 页」都会 `PDDocument.load(f)` 把整本解析进 Dalvik 堆
 * （256MB 上限）→ 进程崩溃前 `Dalvik used=197MB / max=256MB`，
 * 主线程 `OutOfMemoryError at Choreographer$FrameDisplayEventReceiver.onVsync` 闪退。
 *
 * 修：文件 > [PoiDocumentReader.PDFBOX_MAX_BYTES] 时跳过 PDFBox（返回 null），
 * 让调用方落到 `PdfRenderer` 逐页 OCR（按页渲染，不载全本）。
 */
class PdfBoxBudgetTest {

    @Test
    fun `270MB 的教材必须跳过 PDFBox`() {
        assertTrue(
            "270MB 扫描教材必须跳过 PDFBox（整本载入会打爆 256MB 堆）",
            PoiDocumentReader.skipPdfBoxFor(270L * 1024 * 1024)
        )
    }

    @Test
    fun `普通大小的 PDF 照常走文字层`() {
        assertFalse("1MB 的普通 PDF 应照常走 PDFBox 文字层", PoiDocumentReader.skipPdfBoxFor(1L * 1024 * 1024))
        assertFalse(PoiDocumentReader.skipPdfBoxFor(PoiDocumentReader.PDFBOX_MAX_BYTES))
    }

    @Test
    fun `上限之上立即跳过、之下不跳`() {
        val limit = PoiDocumentReader.PDFBOX_MAX_BYTES
        assertTrue(PoiDocumentReader.skipPdfBoxFor(limit + 1))
    }
}
