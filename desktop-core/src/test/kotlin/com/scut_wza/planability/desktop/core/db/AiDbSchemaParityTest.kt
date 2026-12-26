package io.github.m0use001.planability.desktop.core.db

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * **P0 硬门（会红）**：Room 实体定义 vs 真实 ai.db 的表结构，逐表逐列比对。
 *
 * 为什么这条门不可省：认领路径（[AiDbAdoption]）让 Room 跳过 identity 校验，Room 不再替我们
 * 检查结构 —— 列写错只会静默读错/写丢。所以结构正确性必须由这条测试独立证明。
 *
 * 比对内容（每列）：列名 / SQLite 类型 / NOT NULL / 默认值 / 主键位次。
 * 比对表集合：9 业务表（schema_migrations 是 Electron 的版本台账，不由 Room 管）。
 *
 * 数据源：
 * - 左：真实 ai.db 的 `PRAGMA table_info`（tmp 副本，原库只读）；
 * - 右：本次编译的 Room 实体在临时文件上建的库的 `PRAGMA table_info`。
 *
 * 本机没有真实 ai.db 时**不跳过**——直接失败：这是零迁移接管的验收门，缺数据就是缺证据。
 */
class AiDbSchemaParityTest {

	private data class Col(
		val name: String,
		val type: String,
		val notNull: Boolean,
		val dflt: String?,
		val pk: Int,
	)

	private fun tableInfo(dbFile: Path): Map<String, List<Col>> {
		val out = LinkedHashMap<String, List<Col>>()
		BundledSQLiteDriver().open(dbFile.toAbsolutePath().toString()).use { conn ->
			val tables = mutableListOf<String>()
			val st = conn.prepare("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name")
			while (st.step()) { tables += st.getText(0) }
			st.close()
			tables.forEach { t ->
				val cols = mutableListOf<Col>()
				val q = conn.prepare("PRAGMA table_info($t)")
				while (q.step()) {
					cols += Col(
						name = q.getText(1),
						type = q.getText(2).uppercase(),
						notNull = q.getLong(3) != 0L,
						dflt = if (q.isNull(4)) null else q.getText(4),
						pk = q.getLong(5).toInt(),
					)
				}
				q.close()
				out[t] = cols
			}
		}
		return out
	}

	@Test
	fun `room entities match real ai db column by column`() = runBlocking {
		val realSrc = System.getenv("APPDATA") + "\\planability-desktop\\data\\ai\\ai.db"
		assertTrue(java.io.File(realSrc).exists(), "缺少真实 ai.db（$realSrc）：零迁移接管门必须有真实库作参照")
		val work = Files.createTempDirectory("aidb-parity")
		val realCopy = work.resolve("real.db")
		Files.copy(Path.of(realSrc), realCopy, java.nio.file.StandardCopyOption.REPLACE_EXISTING)

		// 让 Room 在空文件上建出它认为的表结构
		val roomFile = work.resolve("room.db")
		val db = Room.databaseBuilder(roomFile.toAbsolutePath().toString()) { AiDatabase_Impl() }
			.setDriver(BundledSQLiteDriver())
			.build()
		try {
			// 触发建表
			db.agents().all()
		} finally {
			db.close()
		}

		val real = tableInfo(realCopy)
		val room = tableInfo(roomFile)
		val expectedTables = listOf(
			"agents", "sessions", "messages", "tool_audit", "usage",
			"agent_messages", "agent_todos", "peer_groups", "peer_proposals", "peer_votes",
		)

		val problems = mutableListOf<String>()
		expectedTables.forEach { t ->
			val r = real[t]
			val m = room[t]
			if (r == null) { problems += "真实库缺表 $t"; return@forEach }
			if (m == null) { problems += "Room 未声明表 $t"; return@forEach }
			if (r.size != m.size) {
				problems += "$t 列数不一致：真实 ${r.size} ${r.map { it.name }} vs Room ${m.size} ${m.map { it.name }}"
			}
			r.zip(m).forEach { (rc, mc) ->
				if (rc.name != mc.name) problems += "$t 列名漂移：真实 ${rc.name} vs Room ${mc.name}"
				if (rc.type != mc.type) problems += "$t.${rc.name} 类型：真实 ${rc.type} vs Room ${mc.type}"
				// 主键列放行 NOT NULL 位：SQLite 的 `TEXT PRIMARY KEY`（Electron 手写）PRAGMA 报 notnull=0，
				// Room 生成 `NOT NULL PRIMARY KEY` 报 1 —— DDL 写法不同、语义等价（主键不可空），
				// 主键语义已由下方 pk 位次断言独立覆盖。只对主键列放行，非主键列的 NOT NULL 漂移照样红。
				if (rc.notNull != mc.notNull && rc.pk == 0) {
					problems += "$t.${rc.name} NOT NULL：真实 ${rc.notNull} vs Room ${mc.notNull}"
				}
				if (rc.pk != mc.pk) problems += "$t.${rc.name} 主键位次：真实 ${rc.pk} vs Room ${mc.pk}"
				// 默认值只在真实库声明时比对（Room 的 defaultValue 已在实体上显式声明）
				if (rc.dflt != null && rc.dflt != mc.dflt) {
					problems += "$t.${rc.name} 默认值：真实 ${rc.dflt} vs Room ${mc.dflt}"
				}
			}
		}

		work.toFile().deleteRecursively()
		assertEquals(emptyList(), problems, "Room 实体与真实 ai.db 结构不一致：\n" + problems.joinToString("\n"))
		println("SCHEMA_PARITY_OK tables=${expectedTables.size} cols=${expectedTables.sumOf { real[it]?.size ?: 0 }}")
	}
}
