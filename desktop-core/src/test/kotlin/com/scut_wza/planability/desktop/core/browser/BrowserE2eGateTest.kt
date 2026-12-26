package io.github.m0use001.planability.desktop.core.browser

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 真浏览器闭环 e2e（env 门控，先例 PLANABILITY_KB_E2E）：
 * `PLANABILITY_BROWSER_E2E=1` → 起真无头 Edge 走完整链：open→extract→click→fill→回读→截图→back→close。
 * 判据全落在**页面真值回读**上（DOM 真变了、value 真进了、PNG 魔数真对），不靠肉眼。
 * 默认跳过并打 BROWSER_E2E_SKIP（静默跳过=谎绿）；显式开门但本机缺 Edge 则**红**，不许假绿。
 */
class BrowserE2eGateTest {

	private val page1 = "data:text/html,<title>门页</title><h1 id=\"h1\">原始文字</h1>" +
		"<button id=\"go\" onclick=\"document.getElementById('h1').innerText='已点击'\">点我</button>" +
		"<input id=\"q\">"
	private val page2 = "data:text/html,<title>第二页</title><p>下一页</p>"

	@Test
	fun `real headless edge full loop`() {
		if (System.getenv("PLANABILITY_BROWSER_E2E") != "1") {
			println("BROWSER_E2E_SKIP 设 PLANABILITY_BROWSER_E2E=1 跑真 Edge（会 spawn 无头浏览器）")
			return
		}
		val dir = Files.createTempDirectory("cdp-e2e").toFile()
		val engine = BrowserEngine(dir.resolve("browser"))
		assertNotNull(engine.findEdge(), "PLANABILITY_BROWSER_E2E=1 已设但本机找不到 Edge——前提不成立，拒假绿")
		try {
			val snap = engine.open(page1)
			assertEquals("门页", snap.title, "标题从真页面取")
			assertTrue("原始文字" in snap.textPreview, "正文摘录含 h1")
			assertTrue("点我" in snap.elementsJson, "元素清单含按钮文字")

			assertEquals("OK:button", engine.click("#go", null))
			assertTrue("已点击" in (engine.extract(null) ?: ""), "click 真改 DOM")

			assertEquals("OK", engine.fill("#q", "计划\"测试"))
			assertEquals("计划\"测试", engine.valueOf("#q"), "fill 真进 value（含引号往返）")

			val png = engine.screenshotPng()
			assertTrue(png.size > 1000, "PNG 非空")
			assertTrue(png[0] == 0x89.toByte() && png[1] == 'P'.code.toByte(), "PNG 魔数")

			engine.open(page2)
			assertTrue(engine.back(), "两段历史可回退")
			assertEquals("门页", engine.titleNow(), "回退后回到第一页标题")
		} finally {
			engine.close()
			Thread.sleep(1000)
			dir.deleteRecursively()
		}
	}
}
