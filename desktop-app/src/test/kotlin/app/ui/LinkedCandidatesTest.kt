package app.ui

import androidx.compose.ui.input.key.Key
import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * P3 勾连（@引用）UI 门——**会红的门**：
 * - @词解析：只在行首或空白后的 @ 触发，过滤词取到行尾（邮箱/路径不误触发）；
 * - 候选检索覆盖记忆/技能、待办、日程、笔记四类，且能按关键词过滤；
 * - 候选按真实规模返回（不偷偷截断成前几条，展示层才限行数）；
 * - chip 带 kind + id，core 才能解析回真库条目。
 */
class LinkedCandidatesTest {

	private fun store(): JsonStore = JsonStore(Files.createTempDirectory("linked-ui").toFile())

	@Test
	fun `at query is parsed only at line start or after a space`() {
		assertEquals("", linkedAtQuery("@"))
		assertEquals("周报", linkedAtQuery("@周报"))
		assertEquals("周报", linkedAtQuery("帮我看看 @周报"))
		assertNull(linkedAtQuery("邮箱 a@b.com"), "邮箱里的 @ 不能误开候选面板")
		assertNull(linkedAtQuery("没有提及"))
	}

	@Test
	fun `stripping the at word keeps the rest of the input`() {
		assertEquals("帮我看看", linkedAtStrip("帮我看看 @周报"))
		assertEquals("", linkedAtStrip("@周报"))
		assertEquals("帮我看看", linkedAtStrip("帮我看看 @"))
	}

	@Test
	fun `candidates cover memory skill todo schedule and note`() {
		val s = store()
		s.upsert("memories", JSONObject().put("id", "m1").put("name", "偏好").put("type", "feedback").put("body", "喜欢早上写代码"))
		s.upsert("memories", JSONObject().put("id", "m2").put("name", "周报流程").put("type", "skill").put("body", "先写数据再写结论"))
		s.upsert("todos", JSONObject().put("id", "t1").put("title", "写周报"))
		s.upsert("schedules", JSONObject().put("id", "s1").put("title", "评审会"))
		s.upsert("notes", JSONObject().put("id", "n1").put("title", "会议纪要").put("content", "结论：下周上线"))

		val labels = searchLinkedCandidates(s, "").map { it.label }
		assertTrue("记忆·偏好" in labels, "$labels")
		assertTrue("技能·周报流程" in labels, "skill 是 memories 的一种 type，标签要区分：$labels")
		assertTrue("待办·写周报" in labels, "$labels")
		assertTrue("日程·评审会" in labels, "$labels")
		assertTrue("笔记·会议纪要" in labels, "$labels")

		// 关键词过滤：标题或正文命中即可
		val filtered = searchLinkedCandidates(s, "周报").map { it.label }
		assertTrue("技能·周报流程" in filtered && "待办·写周报" in filtered, "$filtered")
		assertTrue("日程·评审会" !in filtered, "不相关的不能进候选：$filtered")
	}

	@Test
	fun `candidates are not silently truncated to a few`() {
		// 最小工作量陷阱：清单类按 10× 量设计——60 条笔记不能只剩前几条
		val s = store()
		repeat(60) { i -> s.upsert("notes", JSONObject().put("id", "n$i").put("title", "笔记$i").put("content", "内容")) }
		assertEquals(60, searchLinkedCandidates(s, "").size)
	}

	@Test
	fun `arrow delta covers localized key names`() {
		assertEquals(1, arrowDelta(Key.DirectionDown))
		assertEquals(-1, arrowDelta(Key.DirectionUp))
		assertEquals(0, arrowDelta(Key.Zero))
		// zh-CN 实测：skiko 把方向键报成本地化键名「向下箭头」，打包值 != 常量——
		// 没有这两条分支，中文系统上候选面板键盘导航整条哑掉
		assertEquals(1, arrowDelta(Key.Zero, name = "Key: 向下箭头"))
		assertEquals(-1, arrowDelta(Key.Zero, name = "Key: 向上箭头"))
	}

	@Test
	fun `chip ref carries kind and id so core can resolve it`() {
		val s = store()
		s.upsert("todos", JSONObject().put("id", "t1").put("title", "写周报"))
		val chip = searchLinkedCandidates(s, "写周报").single()
		assertEquals("todo", chip.ref.kind)
		assertEquals("t1", chip.ref.id)
		assertEquals("待办·写周报", chip.label)
	}
}
