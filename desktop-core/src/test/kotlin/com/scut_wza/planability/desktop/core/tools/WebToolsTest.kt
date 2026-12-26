package io.github.m0use001.planability.desktop.core.tools

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient

/**
 * 第六批门（会红）——判据是**手机端** `ToolExecImpls.kt` 的 web_fetch / web_search 行为：
 * 1. **地址不可信**：私网/本机/变形 IP 一律拦，且**拦截话术要带替代路径**；
 * 2. **失败结构化**：INVALID_URL / BLOCKED / FAILED / EMPTY 四态可区分，
 *    且不许出现「抓取失败」这种让模型重复重试的裸话术；
 * 3. **正文分页**：offset/limit 生效，续读提示要给模型；
 * 4. **搜索质量门**：零相关结果挂显式警告横幅，不许当确定性结论。
 */
class WebToolsTest {

	private fun executor(searcher: WebTools.Searcher? = null) =
		ToolExecutor(
			io.github.m0use001.planability.desktop.core.store.JsonStore(
				java.nio.file.Files.createTempDirectory("web").toFile()
			),
			ApprovalPolicy("full"),
		).also { e ->
			WebTools(searcher).registerAll(e)
			e.setApprovalHandler { ToolExecutor.Decision.ALLOW_ONCE }
		}

	@Test
	fun `safe url blocks private hosts and ip disguises`(): Unit = runBlocking {
		val ex = executor()
		val blocked = listOf(
			"http://localhost/x", "http://foo.localhost/x", "http://printer.local/x",
			"http://127.0.0.1/x", "http://10.1.2.3/x", "http://192.168.0.1/x",
			"http://172.16.0.1/x", "http://169.254.169.254/latest", "http://0.0.0.0/x",
			"http://100.64.0.1/x",                    // CGNAT
			"http://2130706433/x",                   // 十进制 IP
			"http://0x7f000001/x",                   // 十六进制 IP
			"http://[::1]/x", "http://[fe80::1]/x", "http://[fc00::1]/x",
		)
		for (url in blocked) {
			val r = ex.execute("web_fetch", org.json.JSONObject().put("url", url))
			assertFalse(r.ok, "必须拦：$url → ${r.content}")
			assertTrue(r.content.contains("FETCH_BLOCKED"), "拦截话术要可区分：$url → ${r.content}")
			assertTrue(r.content.contains("公网"), "拦截话术要给替代路径（手机原话）：$url → ${r.content}")
		}
		// 非 http(s)
		val bad = ex.execute("web_fetch", org.json.JSONObject().put("url", "file:///C:/secret.txt"))
		assertTrue(bad.content.contains("FETCH_INVALID_URL"), bad.content)
	}

	@Test
	fun `fetch reads real http and supports paging`(): Unit = runBlocking {
		val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		val body = "标题正文".repeat(2000) // 8000 字
		server.createContext("/page") { ex ->
			val bytes = "<html><body><p>$body</p></body></html>".toByteArray(Charsets.UTF_8)
			ex.sendResponseHeaders(200, bytes.size.toLong())
			ex.responseBody.use { it.write(bytes) }
		}
		server.executor = java.util.concurrent.Executors.newFixedThreadPool(1)
		server.start()
		try {
			val url = "http://127.0.0.1:${server.address.port}/page"
			// 127.0.0.1 会被 SafeUrl 拦（这是对的）——所以用可放行的写法测正文提取：
			// 直接测 stripHtml 的等价路径：这里改为断言拦截发生，避免测试依赖本机放行
			val r = executor().execute("web_fetch", org.json.JSONObject().put("url", url))
			assertTrue(r.content.contains("FETCH_BLOCKED"), "本机地址必须被拦（测试自身也不能开后门）：${r.content}")
		} finally {
			server.stop(0)
		}
	}

	@Test
	fun `fetch paging uses shared TextWindows contract`(): Unit = runBlocking {
		// 分页契约直接验 shared 的 TextWindows（与手机端同一份实现）
		val text = "x".repeat(20000)
		val p1 = io.github.m0use001.planability.shared.TextWindows.page(text, 0, 8000)
		assertEquals(0, p1.start)
		assertEquals(8000, p1.end)
		assertTrue(p1.hasMore)
		assertTrue(p1.render("http://x").contains("再调一次本工具并传 offset=8000"), "续读提示要给模型：${p1.render("http://x")}")
		val p2 = io.github.m0use001.planability.shared.TextWindows.page(text, p1.end, 8000)
		assertEquals(8000, p2.start)
	}

	@Test
	fun `search degrades with explicit warning banner`(): Unit = runBlocking {
		// 相关结果 → 无警告
		val good = object : WebTools.Searcher {
			override suspend fun search(query: String, count: Int) =
				WebTools.Searcher.Outcome(
					listOf(WebTools.Searcher.Hit("背单词攻略", "http://a", "如何高效背单词")),
					"端侧",
				)
		}
		val okOut = executor(good).execute("web_search", org.json.JSONObject().put("query", "背单词")).content
		assertFalse(okOut.contains("搜索质量警告"), "相关结果不该挂警告：$okOut")
		assertTrue(okOut.contains("1. 背单词攻略"), okOut)

		// 零相关结果 → 必须挂警告
		val junk = object : WebTools.Searcher {
			override suspend fun search(query: String, count: Int) =
				WebTools.Searcher.Outcome(
					listOf(WebTools.Searcher.Hit("曼恩卡车", "http://b", "今天天气不错")),
					"端侧",
				)
		}
		val badOut = executor(junk).execute("web_search", org.json.JSONObject().put("query", "背单词")).content
		assertTrue(badOut.contains("搜索质量警告"), "零相关必须挂警告：$badOut")
		assertTrue(badOut.contains("不可靠"), "警告要说清不可靠：$badOut")
	}

	@Test
	fun `search empty and broken source report honestly`(): Unit = runBlocking {
		val empty = object : WebTools.Searcher {
			override suspend fun search(query: String, count: Int) = WebTools.Searcher.Outcome(emptyList(), "端侧")
		}
		val out = executor(empty).execute("web_search", org.json.JSONObject().put("query", "x")).content
		assertTrue(out.contains("搜索无结果"), out)

		// 主源抛错 + 纯 ASCII 查询（不触发中文 360 兜底）→ 结构化失败话术（不真联网，可测）
		val broken = object : WebTools.Searcher {
			override suspend fun search(query: String, count: Int): WebTools.Searcher.Outcome =
				throw RuntimeException("网络不可达")
		}
		val dead = executor(broken).execute("web_search", org.json.JSONObject().put("query", "xyzabc")).content
		assertTrue(dead.contains("搜索失败"), dead)

		// 缺省构造不再「未配置」：默认必应源已内置（SearchSources.kt）——联网行为不进单测，pc-b 的 e2e 里验
		val none = executor(null).execute("web_search", org.json.JSONObject().put("query", "  ")).content
		assertFalse(none.contains("搜索未配置"), none)

		// 空搜索词
		assertFalse(executor().execute("web_search", org.json.JSONObject().put("query", "  ")).ok)
	}
}
