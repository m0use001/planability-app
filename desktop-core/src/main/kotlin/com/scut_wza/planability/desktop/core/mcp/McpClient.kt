package io.github.m0use001.planability.desktop.core.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * MCP hub 客户端（Streamable-HTTP + JSON-RPC）。
 *
 * 与 Electron 版同语义（`McpHub`），但**不引入 MCP SDK**：桌面版要打一个 150MB 的 app-image，
 * 为一个「POST JSON-RPC」的协议加一个 Node SDK 及其依赖树不划算；协议本身只有
 * `initialize` / `tools/list` / `tools/call` 三个方法与 session 头。
 *
 * 关键实现事实（照 SDK 的 Streamable-HTTP 行为）：
 * - 每个请求是 `POST <url>`，`Content-Type: application/json`，body 是单条 JSON-RPC 消息；
 * - 服务端可能在响应头里给 `mcp-session-id`，**后续请求必须原样回带**；
 * - 响应体要么是一条 JSON，要么是 SSE（`data:` 行）；两种都要能取到 result。
 */
class McpClient(
	private val endpoint: URI,
	private val http: OkHttpClient = defaultClient(),
) {
	companion object {
		private const val PROTOCOL_VERSION = "2025-06-18"

		fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
			.connectTimeout(15, TimeUnit.SECONDS)
			.readTimeout(60, TimeUnit.SECONDS)
			.writeTimeout(30, TimeUnit.SECONDS)
			.followRedirects(false)
			.build()
	}

	private val seq = AtomicLong(0)
	private var sessionId: String? = null

	data class ToolInfo(val name: String, val description: String, val inputSchema: JSONObject)

	suspend fun initialize(): Unit = withContext(Dispatchers.IO) {
		rpc(
			"initialize",
			JSONObject()
				.put("protocolVersion", PROTOCOL_VERSION)
				.put("capabilities", JSONObject())
				.put("clientInfo", JSONObject().put("name", "planability-desktop").put("version", "0.1.0")),
		)
		// 通知（无 id、无响应）
		runCatching { postNotification("notifications/initialized") }
	}

	suspend fun listTools(): List<ToolInfo> = withContext(Dispatchers.IO) {
		val result = rpc("tools/list", JSONObject())
		val arr = result.optJSONArray("tools") ?: JSONArray()
		(0 until arr.length()).mapNotNull { i ->
			val t = arr.optJSONObject(i) ?: return@mapNotNull null
			val name = t.optString("name")
			if (name.isEmpty()) return@mapNotNull null
			ToolInfo(
				name = name,
				description = t.optString("description"),
				inputSchema = t.optJSONObject("inputSchema") ?: JSONObject().put("type", "object"),
			)
		}
	}

	/** 调用工具，返回纯文本（与 Electron 版「拼所有 text part，没有就 JSON 截断 4000」一致）。 */
	suspend fun callTool(name: String, arguments: JSONObject): String = withContext(Dispatchers.IO) {
		val result = rpc(
			"tools/call",
			JSONObject().put("name", name).put("arguments", arguments),
		)
		val content = result.optJSONArray("content")
		if (content != null) {
			val texts = (0 until content.length()).mapNotNull { i ->
				val p = content.optJSONObject(i) ?: return@mapNotNull null
				if (p.optString("type") == "text") p.optString("text") else null
			}
			if (texts.isNotEmpty()) return@withContext texts.joinToString("\n")
		}
		result.toString().take(4000)
	}

	fun close() {
		// HTTP 无长连接需要显式关闭；OkHttp 连接池自行回收。留方法表达生命周期。
		sessionId = null
	}

	// ---------------- 协议层 ----------------

	private fun rpc(method: String, params: JSONObject): JSONObject {
		val id = seq.incrementAndGet()
		val body = JSONObject()
			.put("jsonrpc", "2.0")
			.put("id", id)
			.put("method", method)
			.put("params", params)
		val text = post(body.toString())
		return parseRpcResult(text, id)
	}

	private fun postNotification(method: String) {
		val body = JSONObject().put("jsonrpc", "2.0").put("method", method)
		runCatching { post(body.toString()) }
	}

	private fun post(json: String): String {
		val builder = Request.Builder()
			.url(endpoint.toString())
			.post(json.toRequestBody("application/json".toMediaType()))
			.header("Accept", "application/json, text/event-stream")
		sessionId?.let { builder.header("mcp-session-id", it) }
		http.newCall(builder.build()).execute().use { response ->
			response.header("mcp-session-id")?.let { sessionId = it }
			if (!response.isSuccessful) {
				val detail = response.body?.string()?.take(300) ?: ""
				throw IllegalStateException("MCP 服务端错误：${response.code} $detail")
			}
			return response.body?.string() ?: ""
		}
	}

	/** 响应可能是纯 JSON，也可能是 SSE（`data:` 行）。取 id 匹配的那条 result。 */
	private fun parseRpcResult(raw: String, id: Long): JSONObject {
		val text = raw.trim()
		if (text.isEmpty()) throw IllegalStateException("MCP 服务端返回空响应")

		// 单个 JSON
		runCatching { JSONObject(text) }.getOrNull()?.let { return extract(it, id) }

		// SSE：逐行找 data:
		for (line in text.lineSequence()) {
			val trimmed = line.trim()
			if (!trimmed.startsWith("data:")) continue
			val payload = trimmed.removePrefix("data:").trim()
			if (payload.isEmpty()) continue
			val obj = runCatching { JSONObject(payload) }.getOrNull() ?: continue
			if (obj.optLong("id", -1) == id) return extract(obj, id)
		}
		throw IllegalStateException("MCP 响应里找不到 id=$id 的 result：" + text.take(200))
	}

	private fun extract(msg: JSONObject, id: Long): JSONObject {
		val err = msg.optJSONObject("error")
		if (err != null) {
			throw IllegalStateException("MCP 错误：" + (err.optString("message").ifEmpty { err.toString() }))
		}
		return msg.optJSONObject("result") ?: JSONObject()
	}
}
