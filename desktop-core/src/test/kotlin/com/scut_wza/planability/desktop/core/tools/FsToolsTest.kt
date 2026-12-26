package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * 第八批门（会红）。判据 = 手机端 `FsShellTools.kt` 的行为：
 * 1. **工作区约束**：`..` 逃逸 / 绝对路径越界 / 同前缀兄弟目录 全拒；
 * 2. **未配置工作区 → 整个域停用**（不放大范围）；
 * 3. **写入默认不覆盖**（要 overwrite=true）、>2MB 拒写、父目录自动建；
 * 4. **移动不覆盖目标**；**删目录非空要 recursive=true** 且提示不可撤销；
 * 5. **搜索**：文件名命中、深度≤6、上限、零命中有可读话术；
 * 6. **二进制不入文本读取**（指路文档/图片工具）。
 */
class FsToolsTest {

	private fun setup(ws: File?): ToolExecutor {
		val dir = Files.createTempDirectory("fstest").toFile()
		return ToolExecutor(JsonStore(dir), ApprovalPolicy("full")).also { e ->
			FsTools(ws).registerAll(e)
			e.setApprovalHandler { ToolExecutor.Decision.ALLOW_ONCE }
		}
	}

	@Test
	fun `whole fs domain is disabled without workspace`(): Unit = runBlocking {
		val ex = setup(null)
		// fs_move 用 from/to，其余用 path —— 参数各自按工具真实签名传
		val cases = mapOf(
			"fs_list" to JSONObject().put("path", "."),
			"fs_read_text" to JSONObject().put("path", "x.txt"),
			"fs_search" to JSONObject().put("query", "x"),
			"fs_write_text" to JSONObject().put("path", "x.txt").put("content", "y"),
			"fs_mkdir" to JSONObject().put("path", "d"),
			"fs_move" to JSONObject().put("from", "a").put("to", "b"),
			"fs_delete" to JSONObject().put("path", "x.txt"),
		)
		for ((tool, args) in cases) {
			val r = ex.execute(tool, args)
			assertFalse(r.ok, "$tool 未配置工作区时必须停用：${r.content}")
			assertTrue(r.content.contains("未配置工作区根目录") || r.content.contains("停用"), "$tool → ${r.content}")
		}
	}

	@Test
	fun `escape and absolute outside paths are rejected`(): Unit = runBlocking {
		val ws = Files.createTempDirectory("ws").toFile()
		val outside = Files.createTempDirectory("outside").toFile()
		File(outside, "secret.txt").writeText("机密", Charsets.UTF_8)
		val sibling = File(ws.parentFile, ws.name + "X").also { it.mkdirs() }
		val ex = setup(ws)

		assertFalse(ex.execute("fs_read_text", JSONObject().put("path", "../secret.txt")).ok, ".. 逃逸必须拒")
		assertFalse(
			ex.execute("fs_read_text", JSONObject().put("path", File(outside, "secret.txt").absolutePath)).ok,
			"绝对路径越界必须拒",
		)
		assertFalse(
			ex.execute("fs_read_text", JSONObject().put("path", File(sibling, "a.txt").absolutePath)).ok,
			"同前缀兄弟目录必须拒（workspaceX）",
		)
		ws.deleteRecursively(); outside.deleteRecursively(); sibling.deleteRecursively()
	}

	@Test
	fun `write defaults to not overwrite and creates parent dirs`(): Unit = runBlocking {
		val ws = Files.createTempDirectory("ws").toFile()
		val ex = setup(ws)

		val first = ex.execute(
			"fs_write_text",
			JSONObject().put("path", "deep/dir/a.txt").put("content", "第一次"),
		)
		assertTrue(first.ok, first.content)
		assertTrue(File(ws, "deep/dir/a.txt").isFile, "父目录必须自动建")

		val again = ex.execute("fs_write_text", JSONObject().put("path", "deep/dir/a.txt").put("content", "第二次"))
		assertFalse(again.ok, "默认不覆盖：${again.content}")
		assertTrue(again.content.contains("overwrite=true"), again.content)
		assertTrue(File(ws, "deep/dir/a.txt").readText(Charsets.UTF_8) == "第一次", "未覆盖时内容不变")

		val overwritten = ex.execute(
			"fs_write_text",
			JSONObject().put("path", "deep/dir/a.txt").put("content", "第二次").put("overwrite", true),
		)
		assertTrue(overwritten.ok, overwritten.content)
		assertTrue(File(ws, "deep/dir/a.txt").readText(Charsets.UTF_8) == "第二次")

		// >2MB 拒写
		val huge = ex.execute("fs_write_text", JSONObject().put("path", "big.txt").put("content", "x".repeat(2 * 1024 * 1024 + 1)))
		assertFalse(huge.ok)
		assertTrue(huge.content.contains("超过 2MB"), huge.content)
		ws.deleteRecursively()
	}

	@Test
	fun `move refuses to overwrite and delete requires recursive for non-empty`(): Unit = runBlocking {
		val ws = Files.createTempDirectory("ws").toFile()
		File(ws, "a.txt").writeText("A", Charsets.UTF_8)
		File(ws, "b.txt").writeText("B", Charsets.UTF_8)
		File(ws, "dir/x.txt").also { it.parentFile.mkdirs(); it.writeText("X") }
		val ex = setup(ws)

		val move = ex.execute("fs_move", JSONObject().put("from", "a.txt").put("to", "b.txt"))
		assertFalse(move.ok, "目标已存在不许覆盖：${move.content}")
		assertTrue(File(ws, "b.txt").readText(Charsets.UTF_8) == "B")

		assertTrue(ex.execute("fs_move", JSONObject().put("from", "a.txt").put("to", "c.txt")).ok)
		assertFalse(File(ws, "a.txt").exists())

		val delNonEmpty = ex.execute("fs_delete", JSONObject().put("path", "dir"))
		assertFalse(delNonEmpty.ok, "非空目录要 recursive：${delNonEmpty.content}")
		assertTrue(delNonEmpty.content.contains("recursive=true"), delNonEmpty.content)

		val delRec = ex.execute("fs_delete", JSONObject().put("path", "dir").put("recursive", true))
		assertTrue(delRec.ok, delRec.content)
		assertTrue(delRec.content.contains("不可撤销"), "删除要提示不可撤销：${delRec.content}")
		assertFalse(File(ws, "dir").exists())
		ws.deleteRecursively()
	}

	@Test
	fun `list search and binary guard`(): Unit = runBlocking {
		val ws = Files.createTempDirectory("ws").toFile()
		File(ws, "报告.txt").writeText("正文", Charsets.UTF_8)
		File(ws, "pic.png").writeText("fake", Charsets.UTF_8)
		File(ws, "sub").mkdirs()
		File(ws, "sub/报告续.txt").writeText("续", Charsets.UTF_8)
		File(ws, ".hidden").writeText("h", Charsets.UTF_8)
		val ex = setup(ws)

		val list = ex.execute("fs_list", JSONObject()).content
		assertTrue(list.contains("报告.txt"), list)
		assertTrue(list.contains("目录  sub/"), list)
		assertFalse(list.contains(".hidden"), "默认不显示隐藏文件：$list")

		val search = ex.execute("fs_search", JSONObject().put("query", "报告")).content
		assertTrue(search.contains("报告.txt") && search.contains("报告续.txt"), "递归搜索必须命中子目录：$search")

		val none = ex.execute("fs_search", JSONObject().put("query", "根本没有"))
		assertFalse(none.ok)
		assertTrue(none.content.contains("没找到"), none.content)

		val bin = ex.execute("fs_read_text", JSONObject().put("path", "pic.png"))
		assertFalse(bin.ok)
		assertTrue(bin.content.contains("二进制"), bin.content)

		ws.deleteRecursively()
	}

	@Test
	fun `all seven tools exist in contract`() {
		listOf("fs_list", "fs_read_text", "fs_search", "fs_write_text", "fs_mkdir", "fs_move", "fs_delete")
			.forEach { assertTrue(ToolCatalog.byName(it) != null, "$it 不在契约里") }
	}

	@Test
	fun `file_read_image reads dims from header without decoding`(): Unit = runBlocking {
		val ws = Files.createTempDirectory("ws-img").toFile()
		val ex = setup(ws)

		// 最小 PNG：签名 + IHDR（宽高在固定偏移 16/20，大端）
		val png = byteArrayOf(
			0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, // 签名
			0, 0, 0, 13, 0x49, 0x48, 0x44, 0x52,                     // IHDR 长度+类型
			0, 0, 1, 0x40, 0, 0, 0, 0xE0.toByte(),                   // 320 × 224
			8, 6, 0, 0, 0, 0, 0, 0, 0,
		)
		File(ws, "shot.png").writeBytes(png)
		val pngOut = ex.execute("file_read_image", JSONObject().put("path", "shot.png"))
		assertTrue(pngOut.ok, pngOut.content)
		assertTrue(pngOut.content.contains("格式：PNG，尺寸：320×224"), pngOut.content)
		assertTrue(pngOut.content.contains("没有 OCR"), "桌面无 OCR 要如实说")

		// 非 JFIF 场景兜底：JPEG 找不到 SOF 段 → 尺寸未解析（不是 FAIL）
		val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0, 2, 0x11, 0x22)
		File(ws, "raw.jpg").writeBytes(jpeg)
		val jpgOut = ex.execute("file_read_image", JSONObject().put("path", "raw.jpg"))
		assertTrue(jpgOut.ok && jpgOut.content.contains("格式：JPEG，尺寸：尺寸未解析"), jpgOut.content)

		// 非图片格式 FAIL（文案同 Electron）
		File(ws, "x.txt").writeText("t", Charsets.UTF_8)
		val bad = ex.execute("file_read_image", JSONObject().put("path", "x.txt"))
		assertFalse(bad.ok)
		assertTrue(bad.content.contains("不是可识别的图片格式"), bad.content)
		// 越界与缺工作区同 FsTools 统一闸
		val esc = ex.execute("file_read_image", JSONObject().put("path", "../outside.png"))
		assertTrue(esc.content.contains("[FAIL]"), esc.content)
		assertTrue(ex.execute("file_read_image", JSONObject().put("path", "shot.png")).ok, "图还在，第二次读仍 OK")

		ws.deleteRecursively()
	}
}
