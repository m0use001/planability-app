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
 * P0 探针第二步（比「KSP 能不能跑」更关键）：Room 能否**接管现有 ai.db**。
 *
 * 现有库是 Electron 手写 SQL 迁移建的（`desktop/src/main/ai/db.ts` MIGRATIONS 1–9）：
 * - `PRAGMA user_version = 0`（手写迁移从不设它）
 * - 版本台账在自定义表 `schema_migrations(id,name,appliedAt)`
 * - **没有** Room 的 `room_master_table`
 *
 * 所以这里只声明**最小列子集**的实体（不改 schema、不碰其它列），用来实测三种接法：
 * A. 裸 Room 打开（预期失败：版本/identity 校验）
 * B. 「认领」适配器：首启把 user_version 写成 9 + 写 room_master_table（identity hash 取自
 *    KSP 生成的 Impl），之后 Room 认为是自己的库 → DAO 可用，且**旧数据可见**
 * C. 若 B 不可行 → 退手写 JDBC/bundled-driver DAO（同 schema）
 */
@Entity(tableName = "sessions")
data class SessionProbeRow(
	@PrimaryKey val id: String,
	@ColumnInfo(name = "title") val title: String,
	@ColumnInfo(name = "agentId") val agentId: String,
	@ColumnInfo(name = "status") val status: String,
	@ColumnInfo(name = "createdAt") val createdAt: Long,
)

@Dao
interface SessionProbeDao {
	@Query("SELECT id,title,agentId,status,createdAt FROM sessions ORDER BY createdAt DESC LIMIT 5")
	suspend fun recent(): List<SessionProbeRow>

	@Query("SELECT COUNT(*) FROM sessions")
	suspend fun count(): Int
}

@Database(entities = [SessionProbeRow::class], version = 9, exportSchema = true)
abstract class AiDbProbe : RoomDatabase() {
	abstract fun sessions(): SessionProbeDao
}

object AiDbProbeFactory {
	/** 裸开（不做任何适配）——预期在首次 DAO 调用/打开校验时抛，用来坐实「直开不通」。 */
	fun openRaw(aiDb: Path): AiDbProbe =
		Room.databaseBuilder(aiDb.toAbsolutePath().toString()) { AiDbProbe_Impl() }
			.setDriver(BundledSQLiteDriver())
			.build()

	/** 取当前编译产物下 AiDbProbe 的 identity hash（认领用）。 */
	suspend fun identityHash(scratchDir: Path): String = RoomJvm.identityHashOf(
		scratchFile = scratchDir.resolve("hash-probe.db"),
		create = { AiDbProbe_Impl() },
		touch = { db -> db.sessions().count() },
	)
}
