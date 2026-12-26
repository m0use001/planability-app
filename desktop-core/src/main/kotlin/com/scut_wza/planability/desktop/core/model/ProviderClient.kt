package io.github.m0use001.planability.desktop.core.model

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * OpenAI 兼容 provider（Kotlin 版，移植 `desktop/src/main/ai/provider.ts`）。
 *
 * 三件事与 Electron 版对齐：
 * 1. **SSRF 闸在请求点**：每次发请求前 `SsrfGuard.requireProviderEndpoint`
 *    （第十五批：用户配置的本地网关允许 http 回环；公网仍必须 https；不是启动时校验一次）；
 * 2. **连接层失败才重试**（首包超时/死连接池套接字），HTTP 错误与主动 abort 不重试；
 * 3. **SSE 用 coroutines Flow 表达**（替代 Node 的 Readable），解析交给 [SseParser]。
 *
 * 双槽路由：主槽=对话/工具，worker 槽=摘要/抽取/命名（[DualSlotProvider]）。
 */
data class SlotConfig(
	val url: String,
	val model: String,
	val authStyle: AuthStyle = AuthStyle.BEARER,
	val key: String? = null,
) {
	enum class AuthStyle { BEARER, API_KEY }
}

data class ToolCall(val id: String, val name: String, val arguments: String)

sealed interface StreamEvent {
	data class Text(val value: String) : StreamEvent
	data class Reasoning(val value: String) : StreamEvent
	data class Tools(val calls: List<ToolCall>) : StreamEvent
	data class Finished(val reason: String?) : StreamEvent
	data class Failed(val message: String, val retriable: Boolean) : StreamEvent
}

class ProviderClient(
	private val client: OkHttpClient = defaultClient(),
) {
	companion object {
		private const val MAX_RETRIES = 3

		fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
			.connectTimeout(20, TimeUnit.SECONDS)
			.readTimeout(0, TimeUnit.MILLISECONDS) // 流式：不能设读超时，否则长思考会被砍
			.writeTimeout(60, TimeUnit.SECONDS)
			// 重定向一律不跟随：跟随会让 SSRF 闸被绕过（Electron 侧 redirect:'error' 同理）
			.followRedirects(false)
			.followSslRedirects(false)
			.build()
	}

	/**
	 * 流式对话。`body` 是 OpenAI 兼容请求体的其余字段（messages/tools/temperature…），
	 * `model` 由槽补齐（与 Electron `{ model: slot.model, ...body }` 同序，槽的 model 可被覆盖）。
	 */
	fun stream(slot: SlotConfig, body: JSONObject, slotName: String = "主槽"): Flow<StreamEvent> = flow {
		val key = slot.key
		if (key.isNullOrBlank()) {
			emit(StreamEvent.Failed("Planability AI：未配置 API Key（$slotName）", retriable = false))
			return@flow
		}
		val endpoint = try {
			SsrfGuard.requireProviderEndpoint(slot.url.trimEnd('/') + "/chat/completions")
		} catch (e: IllegalArgumentException) {
			emit(StreamEvent.Failed(e.message ?: "SSRF 拒绝", retriable = false))
			return@flow
		}

		val payload = JSONObject()
			.put("model", slot.model)
		body.keys().forEach { k -> payload.put(k, body.get(k)) }
		payload.put("stream", true)

		val request = Request.Builder()
			.url(endpoint.toString())
			.post(payload.toString().toRequestBody("application/json".toMediaType()))
			.apply {
				val auth = if (slot.authStyle == SlotConfig.AuthStyle.API_KEY) "api-key:$key" else "Bearer $key"
				header("Authorization", auth)
			}
			.build()

		var attempt = 0
		while (true) {
			attempt++
			val response = try {
				client.newCall(request).execute()
			} catch (e: IOException) {
				// 连接层失败：首包超时/连接被拒/连接重置 → 可重试
				if (attempt < MAX_RETRIES) {
					delay(1000L * attempt)
					continue
				}
				emit(StreamEvent.Failed("连接失败（已重试 ${attempt - 1} 次）：${e.message}", retriable = true))
				return@flow
			}

			if (!response.isSuccessful) {
				val detail = response.body?.string()?.take(300) ?: ""
				emit(StreamEvent.Failed("$slotName 错误：${response.code} $detail", retriable = false))
				return@flow
			}
			val source = response.body?.source()
			if (source == null) {
				emit(StreamEvent.Failed("$slotName 返回空响应体", retriable = false))
				return@flow
			}

			val parser = SseParser()
			try {
				while (true) {
					val line = source.readUtf8Line() ?: break
					// 交给纯函数解析器（按 \n 切、聚合 tool_calls、[DONE] flush）
					parser.feed(line + "\n").forEach { emit(map(it, slotName)) }
				}
				parser.finish().forEach { emit(map(it, slotName)) }
				emit(StreamEvent.Finished(null))
			} catch (e: IOException) {
				// 流中断：已收到的增量不撤回（UI 保留），但明确告知失败
				emit(StreamEvent.Failed("流中断：${e.message}", retriable = true))
			} finally {
				response.close()
			}
			return@flow
		}
	}.flowOn(Dispatchers.IO)

	@Suppress("UNUSED_PARAMETER")
	private fun map(c: SseParser.Chunk, slotName: String): StreamEvent = when (c) {
		is SseParser.Chunk.Text -> StreamEvent.Text(c.value)
		is SseParser.Chunk.Reasoning -> StreamEvent.Reasoning(c.value)
		is SseParser.Chunk.ToolCall -> StreamEvent.Tools(listOf(ToolCall(c.id, c.name, c.arguments)))
	}

	/** 非流式一次性调用（自动化引擎/摘要用；与 Electron `callNonStream` 同语义）。 */
	suspend fun callNonStream(slot: SlotConfig, system: String, user: String, slotName: String = "主槽"): String {
		val key = slot.key
		if (key.isNullOrBlank()) throw IllegalStateException("Planability AI：未配置 API Key（$slotName）")
		val endpoint = SsrfGuard.requireProviderEndpoint(slot.url.trimEnd('/') + "/chat/completions")
		val payload = JSONObject()
			.put("model", slot.model)
			.put("stream", false)
			.put("messages", org.json.JSONArray().put(
				JSONObject().put("role", "system").put("content", system),
			).put(
				JSONObject().put("role", "user").put("content", user),
			))
		val request = Request.Builder()
			.url(endpoint.toString())
			.post(payload.toString().toRequestBody("application/json".toMediaType()))
			.apply {
				val auth = if (slot.authStyle == SlotConfig.AuthStyle.API_KEY) "api-key:$key" else "Bearer $key"
				header("Authorization", auth)
			}
			.build()
		client.newCall(request).execute().use { response ->
			if (!response.isSuccessful) throw IllegalStateException("$slotName 错误：${response.code}")
			val text = response.body?.string() ?: ""
			return try {
				JSONObject(text).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content") ?: ""
			} catch (_: Exception) {
				""
			}
		}
	}

	/**
	 * OpenAI 兼容 `/models` 目录（模型选择器清单真源，第十五批）：
	 * GET `{slot.url}/models` + 槽同款 Authorization；返回 `data[].id`（保持服务端顺序）。
	 * 失败抛 IllegalStateException（带上状态码/网络原因），由调用方转成界面上的明确错误。
	 */
	fun listModels(slot: SlotConfig): List<String> {
		val key = slot.key
		if (key.isNullOrBlank()) throw IllegalStateException("未配置 API Key（主槽）")
		val endpoint = SsrfGuard.requireProviderEndpoint(slot.url.trimEnd('/') + "/models")
		val request = Request.Builder()
			.url(endpoint.toString())
			.get()
			.apply {
				val auth = if (slot.authStyle == SlotConfig.AuthStyle.API_KEY) "api-key:$key" else "Bearer $key"
				header("Authorization", auth)
			}
			.build()
		client.newCall(request).execute().use { response ->
			if (!response.isSuccessful) throw IllegalStateException("模型列表错误：${response.code}")
			val text = response.body?.string() ?: ""
			val arr = JSONObject(text).optJSONArray("data") ?: return emptyList()
			return (0 until arr.length()).mapNotNull { i ->
				arr.optJSONObject(i)?.optString("id")?.trim()?.takeIf { it.isNotEmpty() }
			}
		}
	}
}

/**
 * 双槽路由：主槽（对话/工具）+ worker 槽（摘要/抽取/命名）。
 * worker 未配置时**回落到主槽**——与 Electron 现有行为一致（宁可慢，不可断）。
 */
open class DualSlotProvider(
	private val client: ProviderClient = ProviderClient(),
	private var main: SlotConfig,
	private var worker: SlotConfig? = null,
) {
	fun mainSlot(): SlotConfig = main
	fun workerSlot(): SlotConfig = worker ?: main

	fun setMain(slot: SlotConfig) { main = slot }
	fun setWorker(slot: SlotConfig?) { worker = slot }

	open fun streamMain(body: JSONObject): Flow<StreamEvent> = client.stream(main, body, "主槽")
	open fun streamWorker(body: JSONObject): Flow<StreamEvent> = client.stream(workerSlot(), body, "worker 槽")

	open suspend fun summarize(system: String, user: String): String =
		client.callNonStream(workerSlot(), system, user, "worker 槽")
}
