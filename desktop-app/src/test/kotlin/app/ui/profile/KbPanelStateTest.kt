package app.ui.profile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 知识库段门（pc-b，接 pc-a P5）：
 * 1. kbPanelState 三态纯函数全组合（含「脏 kv 没选但 ready 仍 off」防呆）；
 * 2. ProfilePane 源码钉：写入口必须走 ModelStore.select（=kv kb.model），
 *    不许有人改手拼字符串写 kv（键名漂移 = pc-a 侧 selectedId 静默失效）；
 *    状态行必须来自 statusNote（诚实口径单源，不许 UI 自己编「已开启」）。
 * 植入验证：ready 分支反装（state 恒 off）→ 三态 FAIL；select 改直接
 * store.kvPut("kbmodel", …) → 源码断言 FAIL；状态行换成字面量 → FAIL。
 */
class KbPanelStateTest {

	@Test
	fun `state three combinations`() {
		assertEquals("off", kbPanelState(null, false))
		assertEquals("off", kbPanelState(null, true))            // 脏值防呆
		assertEquals("download", kbPanelState("bge-small-zh", false))
		assertEquals("active", kbPanelState("bge-small-zh", true))
	}

	@Test
	fun `pane writes kb model via modelstore select and reports via statusNote`() {
		val src = java.nio.file.Files.readString(
			java.nio.file.Path.of("src/main/kotlin/app/ui/profile/ProfilePane.kt")
		)
		assertTrue("ms.select(m)" in src && "ms.select(null)" in src,
			"选/关模型必须走 ModelStore.select（键名与 off 语义在 core 单源）")
		assertTrue("statusNote(" in src, "状态行必须来自 SemanticKb.statusNote（与 kb_ask 头同口径）")
		assertTrue("store.kvPut(\"kb" !in src, "不许 UI 手拼 kv 键写 kb.model")
	}
}
