package io.github.m0use001.planability.desktop.core.model

import org.json.JSONObject

/**
 * SSE 流解析（纯函数层，逐条移植 `desktop/src/main/ai/provider.ts` 的 `streamChat` 算法）。
 *
 * 抽成纯函数的原因：四场景验收（断线重连 / `[DONE]` flush / tool_calls 按 index 聚合 /
 * SSRF 拒绝）里前三个都可以只喂字节流来验，不需要真起 HTTP 服务——**可测性是这类
 * 协议代码唯一靠得住的守门员**（当年 COD 侧就是靠同一套算法验的）。
 *
 * 关键语义（与 Electron 版一字不差）：
 * - 行按 `\n` 切，**残留不完整行留到下一次**（buffer 语义）；
 * - 只认 `data:` 前缀；`[DONE]` 立即 flush 已聚合的 tool_calls；
 * - `tool_calls` **按 index 聚合**（id 覆盖、name 追加、arguments 追加），
 *   每个 call 只发一次（`emitted` 标记），finish_reason=tool_calls 时也 flush。
 */
class SseParser {

	sealed interface Chunk {
		/** 正文增量。 */
		data class Text(val value: String) : Chunk
		/** 思考增量（DeepSeek 系 `reasoning_content`）。 */
		data class Reasoning(val value: String) : Chunk
		/** 一个已聚合完成的工具调用。 */
		data class ToolCall(val id: String, val name: String, val arguments: String) : Chunk
	}

	private data class Acc(var id: String = "", var name: String = "", var args: String = "", var emitted: Boolean = false)

	private var buffer = ""
	private val toolAcc = mutableListOf<Acc>()

	/** 喂一段原始文本，返回本次产出的增量（可能为空）。 */
	fun feed(text: String): List<Chunk> {
		buffer += text
		val out = mutableListOf<Chunk>()
		// 保留最后一个不完整行（若末尾无换行）
		val parts = buffer.split("\n")
		buffer = parts.last()
		for (i in 0 until parts.size - 1) {
			out += handleLine(parts[i])
		}
		return out
	}

	/** 流结束：flush 残留的聚合调用（对应 Electron 末尾的 `yield* flushToolCalls()`）。 */
	fun finish(): List<Chunk> {
		val out = mutableListOf<Chunk>()
		// 若是最后一行没有换行符，也尝试解析
		if (buffer.isNotBlank()) {
			out += handleLine(buffer)
			buffer = ""
		}
		out += flushToolCalls()
		return out
	}

	private fun handleLine(line: String): List<Chunk> {
		val trimmed = line.trim()
		if (!trimmed.startsWith("data:")) return emptyList()
		val payload = trimmed.removePrefix("data:").trim()
		if (payload == "[DONE]") return flushToolCalls()
		val chunk = try {
			JSONObject(payload)
		} catch (_: Exception) {
			return emptyList() // 坏行跳过（与 Electron 的 try/catch continue 同语义）
		}
		val choices = chunk.optJSONArray("choices") ?: return emptyList()
		if (choices.length() == 0) return emptyList()
		val choice = choices.optJSONObject(0) ?: return emptyList()
		val delta = choice.optJSONObject("delta") ?: return emptyList()

		val out = mutableListOf<Chunk>()
		val content = delta.optString("content")
		if (content.isNotEmpty()) out += Chunk.Text(content)
		val reasoning = delta.optString("reasoning_content")
		if (reasoning.isNotEmpty()) out += Chunk.Reasoning(reasoning)

		val tcs = delta.optJSONArray("tool_calls")
		if (tcs != null) {
			for (i in 0 until tcs.length()) {
				val tc = tcs.optJSONObject(i) ?: continue
				val idx = if (tc.has("index")) tc.optInt("index", 0) else 0
				while (toolAcc.size <= idx) toolAcc += Acc()
				val acc = toolAcc[idx]
				if (tc.has("id") && tc.optString("id").isNotEmpty()) acc.id = tc.optString("id")
				val fn = tc.optJSONObject("function")
				if (fn != null) {
					if (fn.optString("name").isNotEmpty()) acc.name += fn.optString("name")
					if (fn.optString("arguments").isNotEmpty()) acc.args += fn.optString("arguments")
				}
			}
		}
		if (choice.optString("finish_reason") == "tool_calls") out += flushToolCalls()
		return out
	}

	private fun flushToolCalls(): List<Chunk> {
		val out = mutableListOf<Chunk>()
		for (acc in toolAcc) {
			if (!acc.emitted && acc.name.isNotEmpty()) {
				acc.emitted = true
				out += Chunk.ToolCall(
					id = acc.id.ifEmpty { "call_" + acc.name },
					name = acc.name,
					arguments = args(acc.args),
				)
			}
		}
		return out
	}

	/** 参数累加可能得到空串——此时给 `{}`（与 Electron 侧下游解析一致）。 */
	private fun args(raw: String): String = if (raw.isBlank()) "{}" else raw
}
