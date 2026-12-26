package io.github.m0use001.planability.desktop.core

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 数据根约定门（会红）：三件事必须成立，否则「零迁移」只是口号。
 * 1. 默认路径与 Electron 完全一致（`<APPDATA>\planability-desktop\data`、`...\ai\ai.db`）；
 * 2. 目录不存在时 **自动创建**（两个 SQLite 驱动都不会自建父目录）；
 * 3. 覆盖开关生效（测试/多实例用），且不污染默认路径。
 */
class DesktopPathsTest {

	@AfterTest
	fun clear() {
		DesktopPaths.dataRootOverride = null
	}

	@Test
	fun `default paths match electron layout`() {
		val appdata = System.getenv("APPDATA")
			?: return // 非 Windows 环境跳过默认路径断言（其余断言在覆盖分支里覆盖）
		assertEquals(
			File(appdata, "planability-desktop/data").canonicalPath,
			DesktopPaths.dataDir().canonicalPath,
		)
		assertEquals(
			File(appdata, "planability-desktop/data/ai/ai.db").canonicalPath,
			DesktopPaths.aiDbFile().canonicalPath,
		)
		assertEquals(
			File(appdata, "planability-desktop/instance.lock").canonicalPath,
			DesktopPaths.instanceLockFile().canonicalPath,
		)
	}

	@Test
	fun `dirs are created on demand including ai subdir`() {
		val root = Files.createTempDirectory("paths-test").toFile()
		// 指向一个还不存在的子目录
		val target = File(root, "does/not/exist/data")
		DesktopPaths.dataRootOverride = target

		val data = DesktopPaths.dataDir()
		assertTrue(data.isDirectory, "dataDir 必须自动创建：$data")

		val aiDb = DesktopPaths.aiDbFile()
		assertTrue(aiDb.parentFile.isDirectory, "ai 子目录必须自动创建（Room/better-sqlite3 都不会建）")
		assertEquals("ai.db", aiDb.name)
		assertTrue(DesktopPaths.mcpServersFile().name == "mcp_servers.json")
		// 锁文件放在 dataRoot 的**父级**（数据根可能被同步工具搬走）
		assertEquals(target.parentFile, DesktopPaths.instanceLockFile().parentFile)
		root.deleteRecursively()
	}

	@Test
	fun `override does not leak into default`() {
		val a = Files.createTempDirectory("paths-a").toFile()
		DesktopPaths.dataRootOverride = a
		assertEquals(a.canonicalPath, DesktopPaths.dataDir().canonicalPath)
		DesktopPaths.dataRootOverride = null
		val appdata = System.getenv("APPDATA") ?: return
		assertTrue(DesktopPaths.dataDir().canonicalPath.startsWith(File(appdata).canonicalPath), "清除覆盖后必须回到默认根")
		a.deleteRecursively()
	}
}
