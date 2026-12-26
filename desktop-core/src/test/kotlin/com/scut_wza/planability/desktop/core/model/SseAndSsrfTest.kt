package io.github.m0use001.planability.desktop.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 模型层验收门（对应交付清单「SSE 四场景」+ SSRF），全部会红：
 * 1. `[DONE]` flush：`[DONE]` 到达时已聚合的 tool_calls 必须立刻发出；
 * 2. tool_calls 按 index 聚合：跨多个 delta 的 name/arguments 片段拼成一次完整调用；
 * 3. 断线/坏行：坏 JSON 行跳过不炸，残留行在 stream 结束时被处理；
 * 4. SSRF 拒绝：四类绕过写法全部拦（含 IPv4-mapped 的元数据地址）。
 */
class SseAndSsrfTest {

	@Test
	fun `tool calls are aggregated by index and flushed on DONE`() {
		val p = SseParser()
		val out = mutableListOf<SseParser.Chunk>()
		// 三个 delta：name 分两段、arguments 分三段、第二个 call 从 index=1 开始
		out += p.feed("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_a\",\"function\":{\"name\":\"todo_\",\"arguments\":\"{\\\"ti\"}}]}}]}\n")
		out += p.feed("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"create\",\"arguments\":\"tle\\\":\\\"x\\\"\"}}]}}]}\n")
		out += p.feed("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"}\"}}]}}]}\n")
		out += p.feed("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":1,\"id\":\"call_b\",\"function\":{\"name\":\"now\",\"arguments\":\"{}\"}}]}}]}\n")
		out += p.feed("data: [DONE]\n")
		out += p.finish()

		val calls = out.filterIsInstance<SseParser.Chunk.ToolCall>()
		assertEquals(2, calls.size, "两个聚合调用，各自只发一次：$calls")
		assertEquals("todo_create", calls[0].name, "name 片段必须拼接")
		assertEquals("""{"title":"x"}""", calls[0].arguments, "arguments 片段必须拼接")
		assertEquals("call_a", calls[0].id)
		assertEquals("now", calls[1].name)
		assertEquals(emptyList<SseParser.Chunk>(), p.finish().filterIsInstance<SseParser.Chunk.ToolCall>(), "已发出的不重复发")
	}

	@Test
	fun `text and reasoning deltas stream separately`() {
		val p = SseParser()
		val out = p.feed(
			"data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"想一想\"}}]}\n" +
				"data: {\"choices\":[{\"delta\":{\"content\":\"答\"}}]}\n" +
				"data: {\"choices\":[{\"delta\":{\"content\":\"案\"}}]}\n"
		)
		assertEquals("想一想", (out[0] as SseParser.Chunk.Reasoning).value)
		assertEquals("答", (out[1] as SseParser.Chunk.Text).value)
		assertEquals("案", (out[2] as SseParser.Chunk.Text).value)
	}

	@Test
	fun `bad json line is skipped and partial line is kept`() {
		val p = SseParser()
		val out = mutableListOf<SseParser.Chunk>()
		// 坏行
		out += p.feed("data: {not json}\n")
		// 半行（无换行）不应被消费
		out += p.feed("data: {\"choices\":[{\"delta\":{\"content\":\"半")
		assertTrue(out.isEmpty(), "坏行与半行都不该产出：$out")
		// 补完这一行
		out += p.feed("个\"}}]}\n")
		assertEquals("半个", (out[0] as SseParser.Chunk.Text).value, "跨两次 feed 拼起来的正文")
	}

	@Test
	fun `finish splits residual line without newline`() {
		val p = SseParser()
		assertTrue(p.feed("data: {\"choices\":[{\"delta\":{\"content\":\"尾\"}}]}").isEmpty())
		val tail = p.finish()
		assertEquals("尾", (tail[0] as SseParser.Chunk.Text).value, "最后一行没有换行也要被解析")
	}

	@Test
	fun `empty accumulated arguments become braces`() {
		val p = SseParser()
		p.feed("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c\",\"function\":{\"name\":\"now\"}}]}}]}\n")
		val calls = p.finish().filterIsInstance<SseParser.Chunk.ToolCall>()
		assertEquals("{}", calls[0].arguments, "空参数要归一成 {}")
	}

	@Test
	fun `ssrf guard blocks all four documented bypasses`() {
		val blocked = listOf(
			"http://[::1]/x",                      // 非 https 且回环
			"https://[::1]/x",                     // 回环
			"https://[::ffff:127.0.0.1]/x",        // IPv4-mapped（当年放过）
			"https://[::ffff:169.254.169.254]/x",  // 云元数据服务（当年放过，最危险）
			"https://foo.localhost/x",             // RFC 6761 整个 TLD
			"https://localhost/x",
			"https://127.0.0.1/x",
			"https://10.0.0.1/x",
			"https://192.168.1.1/x",
			"https://172.16.0.1/x",
			"https://169.254.169.254/latest/meta-data",
			"https://0.0.0.0/x",
			"https://[fd00::1]/x",                 // unique-local
			"https://[fe80::1]/x",                 // link-local
			"https://printer.local/x",
		)
		blocked.forEach { url ->
			assertFailsWith<IllegalArgumentException>("必须拦住：$url") { SsrfGuard.requirePublicHttps(url) }
		}
		// 公网 https 必须放行
		assertEquals("api.example.com", SsrfGuard.requirePublicHttps("https://api.example.com/v1/chat").host)
		// http 必须拒（哪怕 host 是公网）
		assertFailsWith<IllegalArgumentException> { SsrfGuard.requirePublicHttps("http://api.example.com/v1") }
	}

	@Test
	fun `provider emits Failed without key and on ssrf rejection`() {
		val client = ProviderClient()
		val noKey = mutableListOf<StreamEvent>()
		kotlinx.coroutines.runBlocking {
			client.stream(SlotConfig("https://api.example.com/v1", "m", key = null), org.json.JSONObject())
				.collect { noKey += it }
		}
		assertTrue(noKey.single() is StreamEvent.Failed, "无 key 必须显式失败而不是发请求")
		assertTrue((noKey.single() as StreamEvent.Failed).message.contains("未配置 API Key"))

		// 第十五批：模型槽端点走 requireProviderEndpoint——公网明文 http 仍被闸住
		// （回环 http 网关如 Routability 属允许面，由单独的 SsrfGuard 测试覆盖）
		val ssrf = mutableListOf<StreamEvent>()
		kotlinx.coroutines.runBlocking {
			client.stream(
				SlotConfig("http://api.example.com/v1", "m", key = "k"),
				org.json.JSONObject(),
			).collect { ssrf += it }
		}
		assertTrue((ssrf.single() as StreamEvent.Failed).message.contains("明文 http 只允许"))
	}

	@Test
	fun `dual slot falls back to main when worker missing`() {
		val main = SlotConfig("https://api.example.com/v1", "main-model", key = "k")
		val dual = DualSlotProvider(main = main)
		assertEquals(main, dual.workerSlot(), "worker 未配置时必须回落到主槽（宁慢不断）")
		val worker = SlotConfig("https://worker.example.com/v1", "w-model", key = "k")
		dual.setWorker(worker)
		assertEquals(worker, dual.workerSlot())
	}

	@Test
	fun `local inference channel only accepts loopback or private http`() {
		// 本地推理通道（pc-b LocalInference 的防误配闸）：http + 回环/私网 OK
		assertEquals(
			"127.0.0.1",
			SsrfGuard.requireLocalHttp("http://127.0.0.1:8081/v1").host,
		)
		assertEquals(
			"192.168.1.10",
			SsrfGuard.requireLocalHttp("http://192.168.1.10:8080/v1").host,
		)
		// 公网地址 → 拒（防误配把本地通道变成绕过 requirePublicHttps 的明文外呼面）
		assertFailsWith<IllegalArgumentException>("必须拦住公网地址") {
			SsrfGuard.requireLocalHttp("http://api.example.com/v1")
		}
		assertFailsWith<IllegalArgumentException>("必须拦住 https（公网远端槽的事）") {
			SsrfGuard.requireLocalHttp("https://127.0.0.1:8081/v1")
		}
		// 变形 IP fail closed：十进制/十六进制写法不在点分判据里，一律当误配拒
		assertFailsWith<IllegalArgumentException> { SsrfGuard.requireLocalHttp("http://2130706433:8081/v1") }
		assertFailsWith<IllegalArgumentException> { SsrfGuard.requireLocalHttp("http://0x7f000001:8081/v1") }
	}

	@Test
	fun `provider endpoint allows loopback http gateway but not public http (batch 15)`() {
		// 第十五批：本机 Routability 网关 http://127.0.0.1:8090/v1 要能当模型槽端点（只绑回环，明文可接受）
		assertEquals("127.0.0.1", SsrfGuard.requireProviderEndpoint("http://127.0.0.1:8090/v1/chat/completions").host)
		assertEquals("192.168.1.10", SsrfGuard.requireProviderEndpoint("http://192.168.1.10:8080/v1/models").host)
		// 公网 https 照旧允许；公网明文 http 照旧拒；非 http(s) 协议拒
		assertEquals("api.example.com", SsrfGuard.requireProviderEndpoint("https://api.example.com/v1").host)
		assertFailsWith<IllegalArgumentException>("公网明文 http 必须拒") {
			SsrfGuard.requireProviderEndpoint("http://api.example.com/v1")
		}
		assertFailsWith<IllegalArgumentException> { SsrfGuard.requireProviderEndpoint("ftp://127.0.0.1/v1") }
	}
}
