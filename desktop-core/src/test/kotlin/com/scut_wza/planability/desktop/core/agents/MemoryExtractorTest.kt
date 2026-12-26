package io.github.m0use001.planability.desktop.core.agents

import io.github.m0use001.planability.desktop.core.context.ContextBudget
import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * P3 记忆抽取门（全部会红）—— 手机端 MemoryPipeline.extractAndMerge 直译语义：
 * - prompt 含日期锚点 + 记忆索引 + 最近对话（逐字段钉）；
 * - 模型输出 [] = 正常结果（ok=true, applied=0），异常/解析失败 = ok=false 但不抛；
 * - ADD: SHA-256 完全重复跳过、同名覆盖；UPDATE 空字段不改；DELETE 软删；
 * - 最多 3 条 ops 生效（防模型一次吞掉整库）。
 */
class MemoryExtractorTest {

	private fun setup(worker: suspend (String, String) -> String): Pair<JsonStore, MemoryExtractor> {
		val store = JsonStore(Files.createTempDirectory("mem-extract").toFile())
		return store to MemoryExtractor(store, worker)
	}

	private fun msg(role: String, text: String) = ContextBudget.Message(role = role, content = text)

	@Test
	fun `prompt carries date anchor memory index and recent transcript`() {
		val (_, ex) = setup { _, _ -> "[]" }
		val existing = JSONObject().put("name", "习惯").put("type", "feedback").put("description", "早上效率高")
		val prompt = ex.buildPrompt(
			listOf(msg("user", "用户说的第一句"), msg("assistant", "助手答")),
			listOf(existing),
			java.time.LocalDate.of(2026, 12, 10),
		)
		assertTrue(prompt.contains("2026-12-10"), "日期锚点必须在（模型否则编日期）")
		assertTrue(prompt.contains("- 习惯（feedback）：早上效率高"), prompt)
		assertTrue(prompt.contains("用户：用户说的第一句") && prompt.contains("助手：助手答"), prompt)
		assertTrue(prompt.contains("最多 3 条") && prompt.contains("输出 []"), prompt)
		// body 必填这条提示必须有门：真模型 e2e 实锤 lfm2.5-vl-3b 输出「shape 对但漏 body」，
		// 缺 body 的条目被整体丢弃（ops=3 applied=0）。提示被谁删掉，applied 会无声归零。
		assertTrue(prompt.contains("必须带 body"), "ADD 必须带 body 的硬要求不能丢：$prompt")
		assertTrue(prompt.contains("\"body\""), "输出格式示例里必须带 body 字段")
	}

	@Test
	fun `empty and failed worker results are honest`() = runBlocking {
		val (_, exEmpty) = setup { _, _ -> "[]" }
		val r = exEmpty.extractAndMerge("s1", listOf(msg("user", "a"), msg("assistant", "b")))
		assertTrue(r.ok && r.applied == 0 && "无值得记忆" in r.detail)

		val (_, exFail) = setup { _, _ -> throw RuntimeException("net down") }
		val f = exFail.extractAndMerge("s1", listOf(msg("user", "a"), msg("assistant", "b")))
		assertTrue(!f.ok && "失败" in f.detail, "异常必须吞成 Result 而不是抛穿主链")

		val (_, exBad) = setup { _, _ -> "不是 JSON" }
		val b = exBad.extractAndMerge("s1", listOf(msg("user", "a"), msg("assistant", "b")))
		assertTrue(!b.ok && "解析失败" in b.detail)

		val (_, exSkip) = setup { _, _ -> "[]" }
		val s = exSkip.extractAndMerge("s1", listOf(msg("user", "只有一句")))
		assertTrue(s.ok && "跳过" in s.detail, "transcript<2 跳过（不是失败）")
	}

	@Test
	fun `add dedupes by sha256 and updates same name`() = runBlocking {
		val ops = org.json.JSONArray("""[
			{"op":"ADD","name":"偏好","description":"喜欢早上写代码","body":"用户偏好早上写代码，效率最高"},
			{"op":"ADD","name":"重复名","body":"用户偏好早上写代码，效率最高"}
		]""")
		val (store, ex) = setup { _, _ -> ops.toString() }
		val applied = ex.applyOps(ops, "s1")
		assertEquals(1, applied, "同 body 完全重复必须跳过（SHA-256 口径）")
		assertEquals(1, store.live("memories").size)
		val rec = store.live("memories").single()
		assertEquals("偏好", rec.optString("name"))
		assertEquals("s1", rec.optString("originSession"))

		// 同名覆盖：同 name 但不同 body → UPDATE（id 不变）
		val ops2 = org.json.JSONArray("""[
			{"op":"ADD","name":"偏好","description":"改了","body":"新的偏好内容"}
		]""")
		ex.applyOps(ops2, "s2")
		val after = store.live("memories").single()
		assertEquals(rec.optString("id"), after.optString("id"), "同名必须覆盖而不是新增")
		assertEquals("新的偏好内容", after.optString("body"))
	}

	@Test
	fun `update keeps blank fields and delete soft-deletes`() = runBlocking {
		val (store, ex) = setup { _, _ -> "[]" }
		val seed = JSONObject().put("name", "目标").put("type", "project")
			.put("description", "原描述").put("body", "原正文")
		store.upsert("memories", seed)

		val upd = org.json.JSONArray("""[{"op":"UPDATE","name":"目标","body":"新正文","description":""}]""")
		assertEquals(1, ex.applyOps(upd, "s1"))
		val after = store.live("memories").single()
		assertEquals("原描述", after.optString("description"), "空字符串=没提这个字段，不能清掉")
		assertEquals("新正文", after.optString("body"))

		val del = org.json.JSONArray("""[{"op":"DELETE","name":"目标","reason":"被新事实取代"}]""")
		assertEquals(1, ex.applyOps(del, "s1"))
		assertTrue(store.live("memories").isEmpty(), "DELETE 是软删（deletedAt），live 里不该再有")
	}

	@Test
	fun `skipped reasons are explicit`() {
		val (store, ex) = setup { _, _ -> "[]" }
		store.upsert("memories", JSONObject().put("name", "已有").put("body", "已有正文"))
		val ops = org.json.JSONArray("""[
			{"op":"ADD","name":"无body条"},
			{"op":"ADD","name":"重复条","body":"已有正文"},
			{"op":"DELETE","name":"不存在"}
		]""")
		val r = ex.applyOpsDetailed(ops, "s1")
		assertEquals(0, r.applied)
		assertEquals(3, r.skipped.size, "每条跳过都要有原因（真模型 e2e 实锤：ops=3 applied=0 曾无法归因）")
		assertTrue(r.skipped[0].contains("无 body"))
		assertTrue(r.skipped[1].contains("完全重复"))
		assertTrue(r.skipped[2].contains("无同名"))
	}

	@Test
	fun `at most three ops apply and fenced json parses`() = runBlocking {
		val (store, ex) = setup { _, _ -> "```json\n[]\n```" }
		assertTrue(ex.parseOps("```json\n[]\n```") != null, "模型爱包围栏，要能解析")
		val many = org.json.JSONArray((1..5).map { """{"op":"ADD","name":"m$it","body":"内容$it"}""" }.joinToString(",", "[", "]"))
		assertEquals(3, ex.applyOps(many, "s1"), "最多 3 条 ops 生效")
		assertEquals(3, store.live("memories").size)
	}
}
