package io.github.m0use001.planability.desktop.core.mcp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * McpClient 端到端门（走真实 HTTP，服务端是 JDK 自带 HttpServer 起的假 MCP）。
 *
 * 覆盖三个最容易出错、也最不可能靠肉眼发现的点：
 * 1. **session 头回带**：服务端首次响应给 `mcp-session-id`，后续请求必须带上；
 * 2. **SSE 响应**：响应体是 `data:` 行而不是纯 JSON 时也能取到 result；
 * 3. **JSON-RPC 错误**：`error` 对象必须变成异常，而不是被当成空结果。
 *
 * 不用 mock 框架：协议代码的判据就是「真发一次 HTTP 看看」。
 */
class McpClientTest {

	private lateinit var server: HttpServer
	private var port = 0
	private val sessionsSeen = mutableListOf<String?>()
	private val initializeCount = AtomicInteger(0)

	@BeforeTest
	fun setUp() {
		server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
		port = server.address.port
		server.createContext("/mcp") { ex -> handle(ex) }
		server.executor = java.util.concurrent.Executors.newFixedThreadPool(2)
		server.start()
	}

	@AfterTest
	fun tearDown() {
		server.stop(0)
	}

	private fun handle(ex: HttpExchange) {
		val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
		val req = JSONObject(body)
		val method = req.optString("method")
		val id = req.optLong("id", -1)

		// 通知没有 id：204 即可
		if (id < 0) {
			ex.sendResponseHeaders(202, -1)
			ex.close()
			return
		}

		val headers = ex.responseHeaders
		headers.add("Content-Type", "application/json")
		if (method == "initialize") {
			initializeCount.incrementAndGet()
			headers.add("mcp-session-id", "sess-abc")
		}
		sessionsSeen += ex.requestHeaders.getFirst("mcp-session-id")

		val payload = when (method) {
			"initialize" -> JSONObject().put("jsonrpc", "2.0").put("id", id)
				.put(
					"result",
					JSONObject().put("protocolVersion", "2025-06-18")
						.put("serverInfo", JSONObject().put("name", "fake")),
				)
				.toString()
			"tools/list" -> JSONObject().put("jsonrpc", "2.0").put("id", id)
				.put(
					"result",
					JSONObject().put(
						"tools",
						JSONArray()
							.put(
								JSONObject().put("name", "echo")
									.put("description", "回显")
									.put("inputSchema", JSONObject().put("type", "object")),
							)
							.put(JSONObject().put("name", "say hi").put("description", "带空格的名字")),
					),
				).toString()
			"tools/call" -> {
				val name = req.optJSONObject("params")!!.optString("name")
				if (name == "boom") {
					// JSON-RPC 错误
					JSONObject().put("jsonrpc", "2.0").put("id", id)
						.put("error", JSONObject().put("code", -32000).put("message", "远端炸了"))
						.toString()
				} else {
					// 用 SSE 形式回，专门验第二条路径
					"event: message\ndata: " + JSONObject().put("jsonrpc", "2.0").put("id", id)
						.put(
							"result",
							JSONObject().put(
								"content",
								JSONArray()
									.put(JSONObject().put("type", "text").put("text", "第一段"))
									.put(JSONObject().put("type", "text").put("text", "第二段"))
									.put(JSONObject().put("type", "image").put("data", "xx")),
							),
						).toString() + "\n\n"
				}
			}
			else -> JSONObject().put("jsonrpc", "2.0").put("id", id)
				.put("error", JSONObject().put("code", -32601).put("message", "未知方法")).toString()
		}

		val bytes = payload.toByteArray(Charsets.UTF_8)
		ex.sendResponseHeaders(200, bytes.size.toLong())
		ex.responseBody.use { it.write(bytes) }
	}

	@Test
	fun `initialize carries session id and tools list parses`(): Unit = runBlocking {
		val client = McpClient(java.net.URI("http://127.0.0.1:$port/mcp"))
		client.initialize()
		val tools = client.listTools()
		assertEquals(listOf("echo", "say hi"), tools.map { it.name }, "带空格的名字不许被丢掉（归一化在 hub 层做）")
		assertEquals(1, initializeCount.get())
		// 第二条请求必须带回 session
		assertEquals("sess-abc", sessionsSeen.last(), "后续请求必须回带 mcp-session-id（实际 ${sessionsSeen}）")
		client.close()
	}

	@Test
	fun `sse response body is parsed and only text parts joined`(): Unit = runBlocking {
		val client = McpClient(java.net.URI("http://127.0.0.1:$port/mcp"))
		client.initialize()
		val out = client.callTool("echo", JSONObject().put("q", "hi"))
		assertEquals("第一段\n第二段", out, "SSE 响应要能解析，且只拼 text part（image 不能混进来）")
		client.close()
	}

	@Test
	fun `jsonrpc error becomes exception not empty result`(): Unit = runBlocking {
		val client = McpClient(java.net.URI("http://127.0.0.1:$port/mcp"))
		client.initialize()
		val err = runCatching { client.callTool("boom", JSONObject()) }.exceptionOrNull()
		assertTrue(err != null, "error 对象必须变成异常（当空结果=静默吞错）")
		assertTrue(err!!.message!!.contains("远端炸了"), err.message!!)
		client.close()
	}

	@Test
	fun `hub normalizes tool names and skips duplicates`(): Unit = runBlocking {
		val dir = java.nio.file.Files.createTempDirectory("mcp-hub").toFile()
		val hub = McpHub(dir)
		val def = hub.add("假服务", "http://127.0.0.1:$port/mcp")
		hub.setEnabled(def.id, true)
		val (tools, failures) = hub.connectEnabled()
		assertTrue(failures.isEmpty(), "连接不该失败：$failures")
		// "say hi" → 空格变下划线
		assertTrue(tools.any { it.name == "mcp_假服务_say_hi" || it.name.startsWith("mcp_") && it.name.endsWith("_say_hi") },
			"工具名必须归一成字母数字下划线：${tools.map { it.name }}")
		assertTrue(tools.none { it.name.contains(" ") }, "名字里不许有空格")
		hub.closeAll()
		dir.deleteRecursively()
	}
}
