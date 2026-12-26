package io.github.m0use001.planability.desktop.core.agents

import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * P3 勾连注入门（手机端 v8 @勾连引用 直译）——**会红的门**：
 * - 五种 kind 的注入文本逐字对齐手机端口径（【记忆·x】/【技能·x】/【待办·x】/【日程·x】/【笔记·x】）；
 * - 查不到就跳过（绝不编内容——勾的条目已删时不能塞占位文本）；
 * - id 优先、name 兜底；
 * - 笔记正文截断 1500 并提示用 note_read 读全文；
 * - 未知 kind 忽略（不把任意输入当注入指令）。
 */
class LinkedResolverTest {

	private fun store(): JsonStore = JsonStore(Files.createTempDirectory("linked").toFile())

	@Test
	fun `memory and skill are injected by their type`() {
		val s = store()
		s.upsert("memories", JSONObject().put("id", "m1").put("name", "偏好").put("type", "feedback").put("body", "喜欢早上写代码"))
		s.upsert("memories", JSONObject().put("id", "m2").put("name", "周报流程").put("type", "skill").put("body", "先写数据再写结论"))
		val items = LinkedResolver.resolve(s, listOf(LinkedRef("memory", "m1"), LinkedRef("skill", "m2")))
		assertEquals(2, items.size)
		assertEquals("记忆·偏好", items[0].label)
		assertEquals("【记忆·偏好】喜欢早上写代码", items[0].text)
		// skill 不是独立集合，是 memories 的一种 type（手机端同款）→ 标签按实际 type 走
		assertEquals("技能·周报流程", items[1].label)
		assertEquals("【技能·周报流程】先写数据再写结论", items[1].text)
	}

	@Test
	fun `todo schedule and note follow the phone formats`() {
		val s = store()
		s.upsert("todos", JSONObject().put("id", "t1").put("title", "写周报").put("priority", 1))
		s.upsert("schedules", JSONObject().put("id", "s1").put("title", "评审")
			.put("startIso", "2026-12-12T14:00:00").put("endIso", "2026-12-12T15:00:00").put("place", "办公室"))
		s.upsert("notes", JSONObject().put("id", "n1").put("title", "会议纪要").put("content", "结论：下周上线"))
		val items = LinkedResolver.resolve(s, listOf(LinkedRef("todo", "t1"), LinkedRef("schedule", "s1"), LinkedRef("note", "n1")))
		assertEquals(3, items.size)
		assertEquals("【待办·写周报】（高优先）", items[0].text)
		assertEquals("【日程·评审】14:00-15:00 地点:办公室", items[1].text)
		assertEquals("【笔记·会议纪要】\n结论：下周上线", items[2].text)
	}

	@Test
	fun `missing entries are skipped and unknown kinds ignored`() {
		val s = store()
		val items = LinkedResolver.resolve(s, listOf(
			LinkedRef("memory", "nope"),        // 库里没有
			LinkedRef("skill", "", "也不存在"),  // name 兜底也没命中
			LinkedRef("evil", "x"),            // 未知 kind
		))
		assertTrue(items.isEmpty(), "查不到/未知 kind 一律跳过，绝不编内容：$items")
	}

	@Test
	fun `id wins over name and name is the fallback`() {
		val s = store()
		s.upsert("memories", JSONObject().put("id", "m1").put("name", "同名").put("type", "feedback").put("body", "第一条"))
		s.upsert("memories", JSONObject().put("id", "m2").put("name", "同名").put("type", "feedback").put("body", "第二条"))
		val byId = LinkedResolver.resolve(s, listOf(LinkedRef("memory", "m2", "同名"))).single()
		assertEquals("【记忆·同名】第二条", byId.text, "id 命中优先于 name")
		val byName = LinkedResolver.resolve(s, listOf(LinkedRef("memory", "", "同名"))).single()
		assertEquals("【记忆·同名】第一条", byName.text, "name 兜底命中第一条")
	}

	@Test
	fun `note body is truncated with a read hint`() {
		val s = store()
		val long = "x".repeat(LinkedResolver.NOTE_BODY_LIMIT + 100)
		s.upsert("notes", JSONObject().put("id", "n1").put("title", "长笔记").put("content", long))
		val item = LinkedResolver.resolve(s, listOf(LinkedRef("note", "n1"))).single()
		assertTrue(item.text.contains("…（已截断，全文用 note_read 分段读）"), item.text)
		assertTrue(item.text.length <= LinkedResolver.NOTE_BODY_LIMIT + 120, "正文必须被截断：${item.text.length}")
	}
}
