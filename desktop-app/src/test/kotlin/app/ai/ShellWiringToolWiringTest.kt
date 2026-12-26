package app.ai

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * **接线守卫门（会红）**：desktop-core 里凡定义了 `registerAll` 的工具类，必须出现在
 * ShellWiring 的注册段源码里。
 *
 * 立门缘由（2026-12-18 打包盘点实锤）：LibraryTools 与 PhoneAlignedPlanTools 两类写完数月、
 * ToolCoverageTest 里一直被注册着测（对账门绿），**运行时却没接**——library_search/note_link/
 * file_list/file_read_text/timeline_query/schedule_delete_today 六件模型始终看不见。
 * 「测试注册了 ≠ 生产注册了」正是可测试性检测网点名的多处定义病因：对账只在自己圈子里对。
 */
class ShellWiringToolWiringTest {

	private val toolsDir = arrayOf(
		"../desktop-core/src/main/kotlin/io/github/m0use001/planability/desktop/core/tools",
		"desktop-core/src/main/kotlin/io/github/m0use001/planability/desktop/core/tools",
	).map(::File).firstOrNull { it.isDirectory } ?: File("").absoluteFile

	private val shellWiring = arrayOf(
		"src/main/kotlin/app/ai/ShellWiring.kt",
		"desktop-app/src/main/kotlin/app/ai/ShellWiring.kt",
	).map(::File).first { it.isFile }.readText(Charsets.UTF_8)

	/** 找出所有「定义了 registerAll」的顶层类名（按文件内顶层 class 切片，段内含 fun registerAll( 才算）。 */
	private fun registrableClasses(): List<String> =
		(toolsDir.listFiles { f -> f.extension == "kt" } ?: emptyArray())
			.flatMap { file ->
				val src = file.readText(Charsets.UTF_8)
				val marks = Regex("""(?m)^internal class\s+(\w+)|^class\s+(\w+)""")
					.findAll(src)
					.map { m -> m.range.first to (m.groupValues[1].ifEmpty { m.groupValues[2] }) }
					.toList()
				marks.mapIndexed { i, (start, name) ->
					val end = marks.getOrNull(i + 1)?.first ?: src.length
					if ("fun registerAll(" in src.substring(start, end)) name else null
				}.filterNotNull()
			}
			.distinct()
			.sorted()

	@Test
	fun `every registerAll tool class is wired into ShellWiring`() {
		val classes = registrableClasses()
		assertTrue(classes.size >= 15, "扫描本身要成立（至少 15 个可注册类，实际 ${classes.size}）——目录或正则失效了这条门就是假的")
		// 必须认**构造调用形状** `Name(`——裸类名会被 import 行/注释假通过（植入实锤）
		val unwired = classes.filter { "$it(" !in shellWiring }
		assertTrue(unwired.isEmpty(), "有 registerAll 却没在 ShellWiring 构造注册（模型永远看不见）：$unwired")
	}

	@Test
	fun `the two historically-missed classes are wired now`() {
		// 事故点名钉死：这两行曾被整类漏接（测试绿运行时瞎），拆分/重构时不许静默丢失
		assertTrue("LibraryTools(store, workspaceDir)" in shellWiring, "LibraryTools 接线丢了")
		assertTrue("PhoneAlignedPlanTools(store)" in shellWiring, "PhoneAlignedPlanTools 接线丢了")
	}
}
