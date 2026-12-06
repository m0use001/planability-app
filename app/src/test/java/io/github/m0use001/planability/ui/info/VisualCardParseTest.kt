package io.github.m0use001.planability.ui.info

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** ```image / ```svg / ```html 三种视觉围栏的解析门（RawCard 原文 vs JSON 卡、回落与止损）。 */
class VisualCardParseTest {

    @Test
    fun imageJsonFenceProducesCard() {
        val segs = ChatComp.parse("看这张图：\n\n```image {\"url\":\"https://example.com/a.png\",\"title\":\"示例\"}\n```\n")
        val card = segs.filterIsInstance<ChatSegment.Card>().single()
        assertEquals("image", card.type)
        assertEquals("https://example.com/a.png", card.json.getString("url"))
    }

    @Test
    fun imageInlineClosedSingleLine() {
        val segs = ChatComp.parse("```image {\"path\":\"exports/a.png\"}```")
        val card = segs.filterIsInstance<ChatSegment.Card>().single()
        assertEquals("image", card.type)
        assertEquals("exports/a.png", card.json.getString("path"))
    }

    @Test
    fun htmlRawFenceKeepsWholeDocument() {
        val html = "<!DOCTYPE html><html><body><script>var o={a:1,b:\"}\"};</script><p>hi</p></body></html>"
        val segs = ChatComp.parse("```html\n$html\n```\n")
        val raw = segs.filterIsInstance<ChatSegment.RawCard>().single()
        assertEquals("html", raw.type)
        assertEquals(html, raw.body)
    }

    @Test
    fun svgRawFenceKeepsWholeDocument() {
        val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"><rect width=\"10\" height=\"10\"/></svg>"
        val segs = ChatComp.parse("```svg\n$svg\n```")
        val raw = segs.filterIsInstance<ChatSegment.RawCard>().single()
        assertEquals("svg", raw.type)
        assertEquals(svg, raw.body)
    }

    @Test
    fun htmlFenceDoesNotStopAtJsonLookingLine() {
        // 原文型组件没有「body 能解析成 JSON 就提前收尾」的止损——正文里出现 {} 是常态
        val segs = ChatComp.parse("```html\n<script>var x={\"a\":1}</script>\n<p>后续仍是卡片内容</p>\n```\n正文保留")
        val raw = segs.filterIsInstance<ChatSegment.RawCard>().single()
        assertTrue(raw.body.contains("后续仍是卡片内容"))
        assertTrue(segs.filterIsInstance<ChatSegment.Md>().any { it.text.contains("正文保留") })
    }

    @Test
    fun unclosedHtmlFenceFallsBackToText() {
        val segs = ChatComp.parse("```html\n<p>没写完")
        assertTrue(segs.filterIsInstance<ChatSegment.RawCard>().isEmpty())
        assertTrue(segs.filterIsInstance<ChatSegment.Md>().single().text.contains("没写完"))
    }

    @Test
    fun dsmlHtmlMarkupIsNormalized() {
        val segs = ChatComp.parse("<｜DSML｜ html>\n<p>hi</p>\n</｜DSML｜>")
        val raw = segs.filterIsInstance<ChatSegment.RawCard>().single()
        assertEquals("html", raw.type)
        assertEquals("<p>hi</p>", raw.body)
    }

    @Test
    fun svgAspectRatioFromViewBoxAndSizeAttrs() {
        // 2026-12-03：预览卡按图固有比例定高，需要从源码正确取宽高比。
        // 真机那条图正是 720×230（viewBox 同尺寸）。
        assertEquals(720f / 230f, svgAspectRatio("<svg width=\"720\" height=\"230\" viewBox=\"0 0 720 230\"></svg>"), 0.001f)
        // 只有 viewBox（无 width/height 属性）也要能取：400×200 = 2
        assertEquals(2f, svgAspectRatio("<svg viewBox=\"0 0 400 200\"></svg>"), 0.001f)
        // 没有 viewBox，退回 width/height 属性：800×200 = 4（正好在收敛上界）
        assertEquals(4f, svgAspectRatio("<svg width=\"800\" height=\"200\"></svg>"), 0.001f)
        // 取不到任何尺寸 → 16:9 兜底
        assertEquals(16f / 9f, svgAspectRatio("<svg><rect/></svg>"), 0.001f)
        // 病态比例要被收敛进 [0.4, 4]，不能把卡片拉成细条
        assertEquals(4f, svgAspectRatio("<svg viewBox=\"0 0 4000 100\"></svg>"), 0.001f)
    }
}
