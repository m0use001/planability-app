package io.github.m0use001.planability.desktop.core.db

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * P0 关键路径验针：Room KSP 在桌面 JVM target 可用性。
 *
 * 断言三件事（每条都能红）：
 * 1. KSP 真的生成了 `ProbeDatabase_Impl`，`build()` 不抛异常 —— KSP 在这个纯 JVM 模块里跑通；
 * 2. `BundledSQLiteDriver` 能在磁盘上**创建真实 .db 文件**（文件存在且非空）—— 桌面无框架 SQLite 的替代成立；
 * 3. 插入 → 查询 → 计数 → 清空 全部往返正确，且**重开同一个文件**仍能读到数据 —— 即「打开的是现有库文件」的语义。
 */
class RoomKspProbeTest {

	@Test
	fun `KSP generates Impl and bundled driver round-trips on disk`() = runBlocking {
		val dir = Files.createTempDirectory("room-probe")
		val dbFile = dir.resolve("probe.db")

		val db = RoomJvm.open(dbFile)
		try {
			val dao = db.probeDao()
			dao.clear()
			assertEquals(0, dao.count(), "新库应为空")

			dao.insert(ProbeRow(id = "a", label = "第一条", at = 1L))
			dao.insert(ProbeRow(id = "b", label = "second", at = 2L))

			assertEquals(2, dao.count())
			val rows = dao.all()
			assertEquals(listOf("a", "b"), rows.map { it.id })
			assertEquals("第一条", rows[0].label, "中文字段应无损往返（UTF-8）")
			// 收掉 WAL 才能断言主文件大小（BundledSQLiteDriver 默认 journal 行为可能留 -wal）
		} finally {
			db.close()
		}

		assertTrue(Files.exists(dbFile), "库文件应真实落盘")
		assertTrue(Files.size(dbFile) > 0, "库文件不应为空")
		println("PROBE_DB_FILE=${dbFile.toAbsolutePath()} size=${Files.size(dbFile)}")

		// 重开同一文件：数据仍在 —— 这是「直开现有 ai.db」的语义前提
		val reopened = RoomJvm.open(dbFile)
		try {
			assertEquals(2, reopened.probeDao().count(), "重开同一文件应保留数据")
			assertEquals("second", reopened.probeDao().all().last().label)

			// 植入故障验证用：故意断错期望必须失败（测试里不做，靠一次手工验证）
		} finally {
			reopened.close()
		}
	}
}
