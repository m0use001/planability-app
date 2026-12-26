package io.github.m0use001.planability.desktop.core.browser

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.json.JSONObject

/**
 * browser×6 CDP 底座纯函数门（2026-12-15 拍板批）。每条都是**会红的门**：
 * 握手解析/命令构形/JS 注入转义/URL 闸门——删任何一道闸，这里必红。
 */
class CdpPureGateTest {

	@Test
	fun `devtools port file parses and rejects malformed`() {
		val ok = Cdp.parseDevToolsActivePort("60583\n/devtools/browser/18f8b67b-6ce4\n")
		assertNotNull(ok)
		assertEquals(60583, ok.first)
		assertTrue(ok.second.startsWith("/devtools/browser/"))
		// 单行（进程刚建文件还没写全）/端口非数字/端口 0/第二行不是 browser 路径——全部拒
		assertNull(Cdp.parseDevToolsActivePort("9222"))
		assertNull(Cdp.parseDevToolsActivePort("abc\n/devtools/browser/x"))
		assertNull(Cdp.parseDevToolsActivePort("0\n/devtools/browser/x"))
		assertNull(Cdp.parseDevToolsActivePort("9222\n/devtools/page/x"))
	}

	@Test
	fun `launch args carry ephemeral port profile and headless`() {
		val args = Cdp.launchArgs("msedge.exe", File("C:/tmp/prof"), "about:blank")
		assertTrue(args.contains("--remote-debugging-port=0"), "必须 port=0 自选（写 DevToolsActivePort，无端口竞争）")
		assertTrue(args.any { it == "--headless=new" })
		assertTrue(args.any { it.startsWith("--user-data-dir=") && it.endsWith("prof") })
		assertTrue(args.last() == "about:blank")
		// 无 startUrl 时不许多塞空参
		val noUrl = Cdp.launchArgs("msedge.exe", File("C:/tmp/prof"), null)
		assertTrue(noUrl.none { it.isEmpty() })
	}

	@Test
	fun `page ws url derives from browser ws url`() {
		assertEquals(
			"ws://127.0.0.1:9222/devtools/page/ABC123",
			Cdp.pageWsUrl("ws://127.0.0.1:9222/devtools/browser/XYZ", "ABC123"),
		)
	}

	@Test
	fun `page target selection ignores non-page targets`() {
		val list = org.json.JSONArray().put(
			JSONObject().put("type", "service_worker").put("id", "sw").put("webSocketDebuggerUrl", "ws://x/sw"),
		).put(
			JSONObject().put("type", "page").put("id", "pg").put("webSocketDebuggerUrl", "ws://x/pg"),
		).toString()
		assertEquals("pg", Cdp.pickPageTarget(list))
		// page 但没 ws url（旧 headless 形态）→ 不选，null 让上层开新 target
		val noWs = org.json.JSONArray().put(JSONObject().put("type", "page").put("id", "pg")).toString()
		assertNull(Cdp.pickPageTarget(noWs))
	}

	@Test
	fun `cdp request shape - no phantom fields`() {
		val bare = JSONObject(Cdp.cdpRequest(7, "Page.enable"))
		assertEquals(7, bare.getInt("id"))
		assertEquals("Page.enable", bare.getString("method"))
		assertTrue(!bare.has("params"), "params 缺省不许写空对象（部分端点会拒）")
		assertTrue(!bare.has("sessionId"), "直连页面模式不许带 sessionId")
		val full = JSONObject(Cdp.cdpRequest(8, "Runtime.evaluate", JSONObject().put("expression", "1+1"), "S1"))
		assertEquals("1+1", full.getJSONObject("params").getString("expression"))
		assertEquals("S1", full.getString("sessionId"))
	}

	@Test
	fun `url gate blocks private and exotic schemes but allows public and small data`() {
		assertNull(Cdp.urlBlockReason("https://example.com/x"))          // 公网放行
		assertNull(Cdp.urlBlockReason("data:text/html,<title>t</title>")) // 无主机不发网络
		assertNotNull(Cdp.urlBlockReason("http://127.0.0.1:8090/v1"))     // 回环（防内网跳板）
		assertNotNull(Cdp.urlBlockReason("http://192.168.1.1/admin"))
		assertNotNull(Cdp.urlBlockReason("http://[::1]/"))
		assertNotNull(Cdp.urlBlockReason("file:///C:/Windows/win.ini"))   // 本地文件面不借浏览器开洞
		assertNotNull(Cdp.urlBlockReason("javascript:alert(1)"))
		assertNotNull(Cdp.urlBlockReason(""))
		assertTrue(Cdp.urlBlockReason("data:text/html," + "x".repeat(500_001)) != null, "超大 data: 拒")
	}

	@Test
	fun `js injection escapes quotes - no breakout possible`() {
		val evil = "\");alert(1);//"
		val q = JSONObject.quote(evil) // JSON 转义形状：内部引号全部带反斜杠
		assertTrue(q.contains("\\\""), "对照系：quote 必须产出转义引号")
		val snippet = Cdp.jsFill("#q", evil)
		assertTrue(snippet.contains(q), "值必须原样以 JSON 转义字面量嵌入，任何裸引号逃逸都进不了这条断言：$snippet")
		assertTrue(Cdp.jsClick(null, evil).contains(q), "click 的 text 同理")
	}

	@Test
	fun `js snippets carry both matching branches`() {
		val click = Cdp.jsClick("#login", "登录")
		assertTrue("querySelector" in click && "includes(" in click, "精确匹配后必须有包含兜底")
		assertTrue("NO_MATCH" in click)
		val fill = Cdp.jsFill("#q", "文")
		assertTrue("getOwnPropertyDescriptor" in fill, "受控组件必须走 native setter，直接赋值 React 不认")
		assertTrue("new Event('input'" in fill && "new Event('change'" in fill)
		assertTrue("NOT_EDITABLE" in fill)
	}

	@Test
	fun `data url normalization declares utf-8 and percent-encodes cjk without double-encoding`() {
		// 真浏览器实锤：无 charset 的 data: 中文回来是 GBK 形状乱码——必须显式 utf-8
		val raw = Cdp.normalizeDataUrl("data:text/html,<b>文</b>")
		assertTrue("charset=utf-8" in raw)
		assertTrue("%E6%96%87" in raw, "非 ASCII 要 %XX 编码")
		assertTrue("<b>" in raw, "ASCII 标签原样保留（只动非 ASCII，不重排 URL）")
		// 已带 charset → 不重复插
		val once = Cdp.normalizeDataUrl("data:text/html;charset=utf-8,<p>a</p>")
		assertEquals("data:text/html;charset=utf-8,<p>a</p>", once)
		// 已 %-编码的 ASCII 体 → 原样（防双编码把 %E6 变 %25E6）
		val kept = Cdp.normalizeDataUrl("data:text/html,%E5%B7%B2%E7%BC%96")
		assertTrue("%25" !in kept, "不许双编码")
		// 非 data: 完全不碰
		assertEquals("https://example.com/a", Cdp.normalizeDataUrl("https://example.com/a"))
	}

	@Test
	fun `element render caps rows and truncates overflow honestly`() {
		val arr = org.json.JSONArray()
		repeat(30) { arr.put(JSONObject().put("tag", "a").put("selector", "#x$it").put("text", "按钮$it").put("href", "")) }
		val out = Cdp.renderElements(arr.toString(), maxRows = 25)
		assertTrue("按钮24" in out && "按钮25" !in out, "截到 25 行")
		assertTrue("共 30 个" in out, "剩余数必须如实报")
		assertTrue("（本页没发现可交互元素）" == Cdp.renderElements("[]"))
	}
}
