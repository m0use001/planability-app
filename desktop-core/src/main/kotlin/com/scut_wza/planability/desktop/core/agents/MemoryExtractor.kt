package io.github.m0use001.planability.desktop.core.agents

import io.github.m0use001.planability.desktop.core.context.ContextBudget
import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.LocalDate

/**
 * 记忆抽取（P3，手机端 `MemoryPipeline.extractAndMerge` 直译）—— **worker 槽**跑，不占主对话配额。
 *
 * 手机端 v36 起抽取由空闲调度器触发（不每轮）；桌面无后台/切前台事件，触发侧由 ShellWiring
 * 订阅 RunDone + 节流（本类只管「收到 transcript → 抽取 → 落库」，不碰调度）。
 *
 * 三条事故换来的纪律（手机端注释原话）：
 * 1. **空也是证据**：模型判定「没有值得记的输出 []」是正常结果，但要留痕，否则用户问
 *    「你不是记住了吗」时无法证明当时跑过；失败也要留痕（EXTRACT_FAIL）。
 * 2. **去重**：body SHA-256 完全重复跳过；同名走覆盖更新；矛盾用 DELETE（软删+审计）。
 * 3. **失败绝不影响主链**：抽取异常全吞并返回失败态，主对话已经结束，不能让它炸 UI。
 */
class MemoryExtractor(
	private val store: JsonStore,
	/** worker 槽非流式调用（ShellWiring 传 provider::summarize——该方法名是历史遗留，实为通用 worker 通道）。 */
	private val callWorker: suspend (system: String, user: String) -> String,
) {

	data class Result(
		val ok: Boolean,
		val ops: Int,
		val applied: Int,
		val detail: String,
	)

	companion object {
		const val MAX_OPS = 3
		const val TRANSCRIPT_WINDOW = 20
		const val MAX_CHARS_PER_TURN = 300
		const val MAX_INDEX = 30
		const val SYSTEM = "你是记忆抽取引擎，只输出 JSON 数组。"

		/** 与手机端 memories.bodyHash 同口径：SHA-256 hex。 */
		fun bodyHash(body: String): String =
			MessageDigest.getInstance("SHA-256").digest(body.toByteArray(Charsets.UTF_8))
				.joinToString("") { "%02x".format(it) }
	}

	/** 组装 prompt：最近 20 条 + 最多 30 条记忆索引（与手机端逐字段同款）。 */
	fun buildPrompt(
		transcript: List<ContextBudget.Message>,
		existing: List<JSONObject>,
		today: LocalDate = LocalDate.now(),
	): String {
		val recent = transcript.takeLast(TRANSCRIPT_WINDOW)
		val indexLines = existing.filter { it.optString("type") != "handoff" }.take(MAX_INDEX)
			.joinToString("\n") { m ->
				"- ${m.optString("name")}（${m.optString("type")}）：" +
					m.optString("description").ifBlank { m.optString("body").take(40) }
			}
		val transcriptText = recent.joinToString("\n") { m ->
			"${if (m.role == "user") "用户" else "助手"}：${m.content.take(MAX_CHARS_PER_TURN)}"
		}
		return buildString {
			append("你是记忆抽取引擎。从对话中提取值得长期记住的用户事实/偏好/项目背景/反馈教训（不含本次闲聊内容本身）。\n")
			append("规则：每条 15~80 字、具体细节不泛化；不要复述对话；最多 $MAX_OPS 条；没有值得记的输出 []。\n")
			append("**ADD 必须带 body 字段**（完整内容 15~80 字）——缺 body 的条目会被整体丢弃；UPDATE/DELETE 只需要 name（+UPDATE 的改动字段）。\n")
			append("观察日期锚点：${today.year}-${today.monthValue}-${today.dayOfMonth}。\n")
			if (indexLines.isNotBlank()) append("已有记忆（name：描述）：\n$indexLines\n")
			append("\n只输出 JSON 数组，元素格式：")
			append("""{"op":"ADD|UPDATE|DELETE","name":"简短唯一名","type":"project|feedback|reference","description":"一句话","body":"完整内容","reason":"仅 DELETE 需要"}""")
			append("\n对话：\n$transcriptText")
		}
	}

	/** 解析模型输出：优先严格 JSONArray；模型爱包 ```json 围栏/前后废话，扫描到首个 [..]。 */
	fun parseOps(raw: String): JSONArray? {
		val trimmed = raw.trim()
		return runCatching { JSONArray(trimmed) }.getOrNull() ?: run {
			val a = trimmed.indexOf('[')
			val b = trimmed.lastIndexOf(']')
			if (a >= 0 && b > a) runCatching { JSONArray(trimmed.substring(a, b + 1)) }.getOrNull() else null
		}
	}

	/**
	 * 应用 ops 到真库：ADD（SHA 去重 / 同名覆盖）、UPDATE（空字段=不改）、DELETE（软删）。
	 * 返回实际落库条数 + 每条被跳过的原因（真模型 e2e 实锤：小模型经常输出 shape 对但漏字段的
	 * ops，只看「applied=0」无法区分「模型判空」和「输出不合规全被跳过」）。
	 */
	data class ApplyResult(val applied: Int, val skipped: List<String>)

	fun applyOps(ops: JSONArray, sessionId: String): Int = applyOpsDetailed(ops, sessionId).applied

	fun applyOpsDetailed(ops: JSONArray, sessionId: String): ApplyResult {
		val existing = store.live("memories")
		// 可变集合：本次 ADD/UPDATE 写入的新 hash 要立即登记——模型偶尔给两条同 body 的 ops，
		// 只在循环开头算一次会让第二条漏过去（本轮内去重也是去重的一部分）
		val hashSeen = existing.map { bodyHash(it.optString("body")) }.toMutableSet()
		val skipped = mutableListOf<String>()
		var applied = 0
		for (i in 0 until ops.length()) {
			if (applied >= MAX_OPS) { skipped += "${ops.length() - i} 条超过单轮 $MAX_OPS 上限未应用"; break }
			val o = ops.optJSONObject(i) ?: continue
			val op = o.optString("op", "ADD").uppercase()
			val name = o.optString("name").trim().take(40)
			if (name.isBlank()) { skipped += "#$i($op) 无 name"; continue }
			val type = o.optString("type", "project").takeIf { it in listOf("project", "feedback", "reference") }
				?: "project"
			val description = o.optString("description").trim().take(120)
			val body = o.optString("body").trim().take(800)

			when (op) {
				"DELETE" -> {
					val target = existing.firstOrNull { it.optString("name") == name }
					if (target == null) { skipped += "#$i(DELETE $name) 库中无同名"; continue }
					store.softDelete("memories", target.optString("id"))
					applied++
				}
				"UPDATE" -> {
					val target = existing.firstOrNull { it.optString("name") == name }
					if (target == null) { skipped += "#$i(UPDATE $name) 库中无同名"; continue }
					val merged = JSONObject(target.toString())
						.put("description", description.ifBlank { target.optString("description") })
						.put("body", body.ifBlank { target.optString("body") })
						.put("type", if (o.has("type")) type else target.optString("type"))
					store.upsert("memories", merged)
					hashSeen += bodyHash(merged.optString("body"))
					applied++
				}
				else -> {
					if (body.isBlank()) { skipped += "#$i($op $name) 无 body（小模型常漏这个字段）"; continue }
					val hash = bodyHash(body)
					if (hash in hashSeen) { skipped += "#$i($op $name) body 与已有记忆完全重复"; continue } // 完全重复
					val sameName = existing.firstOrNull { it.optString("name") == name }
					val obj = JSONObject()
						.put("name", name)
						.put("type", type)
						.put("description", description)
						.put("body", body)
						.put("importance", 1)
						.put("inIndex", false)
						.put("originSession", sessionId)
					sameName?.let { obj.put("id", it.optString("id")); obj.put("createdAt", it.optLong("createdAt")) }
					store.upsert("memories", obj)
					hashSeen += hash
					applied++
				}
			}
		}
		return ApplyResult(applied, skipped)
	}

	/** 一次完整抽取：transcript <2 跳过；任何失败回 Result(ok=false)——不让主对话看到异常。 */
	suspend fun extractAndMerge(
		sessionId: String,
		transcript: List<ContextBudget.Message>,
	): Result {
		val useful = transcript.filter {
			it.role in listOf("user", "assistant") && it.content.isNotBlank()
		}
		if (useful.size < 2) return Result(true, 0, 0, "transcript<2，跳过")
		return try {
			val raw = callWorker(SYSTEM, buildPrompt(useful, store.live("memories")))
			val ops = parseOps(raw)
			if (ops == null) return Result(false, 0, 0, "解析失败：" + raw.take(160))
			if (ops.length() == 0) return Result(true, 0, 0, "模型判定无值得记忆的内容")
			val (applied, skipped) = applyOpsDetailed(ops, sessionId)
			val skipInfo = if (skipped.isEmpty()) "" else " skipped=[${skipped.joinToString("; ")}]"
			Result(true, ops.length(), applied, "ops=${ops.length()} applied=$applied$skipInfo")
		} catch (e: Exception) {
			Result(false, 0, 0, "失败：" + (e.message ?: e::class.simpleName))
		}
	}
}
