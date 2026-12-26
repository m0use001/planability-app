package io.github.m0use001.planability.desktop.core.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.nio.file.Path

/**
 * P0 探针：Room KSP 在**桌面 JVM target** 是否可用（用户拍板⑤的地基）。
 *
 * 这是**最小**库：1 张表 + 1 个 DAO，只用来证明「KSP 能生成 JVM 版 Impl、sqlite-bundled 能在
 * 桌面 JVM 打开真实 .db 文件、增删查能跑」。验通后才按 ai.db 9 表展开（见 AiDatabase.kt）。
 *
 * 一旦本文件能编译并让探针测试绿，就说明 Room 7.x 的 KMP 路线在纯 JVM 模块里成立——
 * 不需要 Android 的 SupportSQLiteOpenHelper 路径。
 */

@Entity(tableName = "probe_rows")
data class ProbeRow(
	@PrimaryKey val id: String,
	@ColumnInfo(name = "label") val label: String,
	@ColumnInfo(name = "at") val at: Long,
)

@Dao
interface ProbeDao {
	@Insert
	suspend fun insert(row: ProbeRow)

	@Query("SELECT * FROM probe_rows ORDER BY at")
	suspend fun all(): List<ProbeRow>

	@Query("SELECT COUNT(*) FROM probe_rows")
	suspend fun count(): Int

	@Query("DELETE FROM probe_rows")
	suspend fun clear()
}

@Database(entities = [ProbeRow::class], version = 1, exportSchema = true)
abstract class ProbeDatabase : RoomDatabase() {
	abstract fun probeDao(): ProbeDao
}

/**
 * 打开一个桌面 JVM 的 Room 库。
 *
 * 关键点（POC 报告 §5 坑 #2 的同类陷阱）：桌面没有 Android 框架 SQLite，必须显式给
 * `BundledSQLiteDriver`，否则 Builder 无默认驱动。`path` 是**真实文件路径**——真库阶段
 * 直接指向现有 `%APPDATA%\planability-desktop\data\ai\ai.db` 就是「零迁移接管」。
 */
object RoomJvm {
	fun open(dbFile: Path): ProbeDatabase =
		Room.databaseBuilder(dbFile.toAbsolutePath().toString()) { ProbeDatabase_Impl() }
			.setDriver(BundledSQLiteDriver())
			.build()

	/**
	 * 取某个 `@Database` 在当前编译产物下的 identity hash（Room 认领路径要用）。
	 *
	 * 做法：在临时文件上让 Room **自己建一次库**（`touch` 触发建表），再从它写的
	 * `room_master_table` 里读回 hash。这样 hash 永远与本次编译的实体定义一致——
	 * 不会出现「手抄 hash 与 schema 漂移」这种假绿。
	 */
	suspend inline fun <reified T : RoomDatabase> identityHashOf(
		scratchFile: Path,
		noinline create: () -> T,
		noinline touch: suspend (T) -> Unit,
	): String {
		// JVM 版 Room.databaseBuilder 带 reified 泛型；本函数也 reified，才能把它传给 builder。
		// （Builder 的 KClass 构造器是 internal，不能用。）
		val db = Room.databaseBuilder(scratchFile.toAbsolutePath().toString(), create)
			.setDriver(BundledSQLiteDriver())
			.build()
		try {
			touch(db) // 强制 Room 建表并写 room_master_table
		} finally {
			db.close()
		}
		BundledSQLiteDriver().open(scratchFile.toAbsolutePath().toString()).use { conn ->
			val st = conn.prepare("SELECT identity_hash FROM room_master_table WHERE id = 42")
			val hash = if (st.step()) st.getText(0) else ""
			st.close()
			require(hash.isNotBlank()) { "room_master_table 里没有 identity hash" }
			return hash
		}
	}
}
