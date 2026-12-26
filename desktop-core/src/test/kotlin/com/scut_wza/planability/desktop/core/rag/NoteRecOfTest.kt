package io.github.m0use001.planability.desktop.core.rag

import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.json.JSONObject

/**
 * NoteRec.of 单源口径门（pc-b）：kb_ask 召回与设置页 statusNote 共用此映射——
 * 判据漂移会让「刚改过的笔记」在一侧被当没改（mtime 增量跳过）。
 * 植入验证：把 updatedAt 优先级删掉（恒走哈希）→ ofPrefersUpdatedAt FAIL；
 * 把哈希输入只喂 title → hashOfContentTracksBody FAIL。
 */
class NoteRecOfTest {

	@Test
	fun `of maps id title body verbatim`() {
		val n = JSONObject().put("id", "e1").put("title", "T").put("body", "B")
		val r = NoteRec.of(n)
		assertTrue(r.id == "e1" && r.title == "T" && r.body == "B", r.toString())
	}

	@Test
	fun `of prefers updatedAt when positive`() {
		val n = JSONObject().put("id", "e1").put("title", "T").put("body", "B").put("updatedAt", 12345L)
		assertTrue(NoteRec.of(n).stamp == 12345L, "updatedAt>0 必须优先于哈希")
	}

	@Test
	fun `of falls back to content hash when updatedAt missing`() {
		val n = JSONObject().put("id", "e1").put("title", "T").put("body", "B")
		assertTrue(NoteRec.of(n).stamp == ("T" + "B").hashCode().toLong(), "缺 updatedAt 退标题+正文哈希（手机同判据）")
	}

	@Test
	fun `hashOfContentTracksBody`() {
		// 只改正文不改标题 → 哈希必须变（换了字就算改过；只喂 title 的实现会在这里红）
		val a = NoteRec.of(JSONObject().put("id", "e1").put("title", "T").put("body", "B1"))
		val b = NoteRec.of(JSONObject().put("id", "e1").put("title", "T").put("body", "B2"))
		assertNotEquals(a.stamp, b.stamp)
	}
}
