package io.github.m0use001.planability.desktop.core.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.nio.file.Path

/**
 * `ai.db` 的 Room 真源（9 业务表 + 版本台账 schema_migrations 只读映射）。
 *
 * **逐列对齐** `desktop/src/main/ai/db.ts` 的 MIGRATIONS 1–9（权威来源：Electron 手写 SQL）。
 * 列名 / 类型 / NOT NULL / DEFAULT 一字不差——`AiDbSchemaParityTest` 会把这条门做成会红的：
 * 它把本文件的实体在空库上建一遍，再与真实 ai.db 的 `PRAGMA table_info` 逐列比对。
 *
 * 为什么必须这么严：认领路径（[AiDbAdoption]）让 Room 跳过 identity 校验，Room 不会再替我们
 * 检查结构；一旦某列写错，DAO 读到错的列、写丢数据，而**不会有任何报错**。
 *
 * 迁移策略：与 Electron 一致——**append-only**。Electron 侧新增迁移时，这里同步加列 + version+1，
 * 并在 `AiDbMigrations` 里登记同名迁移（双写由工具清单对账覆盖）。
 */

// ---------- 1. agents ----------
@Entity(tableName = "agents")
data class AgentEntity(
	@PrimaryKey val id: String,
	val name: String,
	@ColumnInfo(defaultValue = "'#4C8DFF'") val color: String = "#4C8DFF",
	@ColumnInfo(defaultValue = "''") val systemPrompt: String = "",
	@ColumnInfo(defaultValue = "'[]'") val tools: String = "[]",
	@ColumnInfo(defaultValue = "'[]'") val memoryScope: String = "[]",
	@ColumnInfo(defaultValue = "'auto'") val permMode: String = "auto",
	@ColumnInfo(defaultValue = "10") val maxTurns: Int = 10,
	@ColumnInfo(defaultValue = "0") val builtin: Int = 0,
	val createdAt: Long,
	val updatedAt: Long,
)

// ---------- 2. sessions ----------
@Entity(tableName = "sessions")
data class SessionEntity(
	@PrimaryKey val id: String,
	@ColumnInfo(defaultValue = "'新对话'") val title: String = "新对话",
	@ColumnInfo(defaultValue = "''") val agentId: String = "",
	@ColumnInfo(defaultValue = "''") val parentId: String = "",
	@ColumnInfo(defaultValue = "0") val depth: Int = 0,
	@ColumnInfo(defaultValue = "'idle'") val status: String = "idle",
	@ColumnInfo(defaultValue = "0") val pinned: Int = 0,
	val createdAt: Long,
	val updatedAt: Long,
)

// ---------- 3. messages ----------
@Entity(tableName = "messages")
data class MessageEntity(
	@PrimaryKey val id: String,
	val sessionId: String,
	val seq: Long,
	val role: String,
	@ColumnInfo(defaultValue = "'[]'") val parts: String = "[]",
	val createdAt: Long,
)

// ---------- 4. tool_audit ----------
@Entity(tableName = "tool_audit")
data class ToolAuditEntity(
	@PrimaryKey(autoGenerate = true) val id: Long = 0,
	@ColumnInfo(defaultValue = "''") val sessionId: String = "",
	@ColumnInfo(defaultValue = "''") val agentId: String = "",
	val tool: String,
	@ColumnInfo(defaultValue = "'{}'") val input: String = "{}",
	@ColumnInfo(defaultValue = "1") val ok: Int = 1,
	@ColumnInfo(defaultValue = "0") val denied: Int = 0,
	@ColumnInfo(defaultValue = "0") val ms: Long = 0,
	val at: Long,
)

// ---------- 5. usage ----------
@Entity(tableName = "usage")
data class UsageEntity(
	@PrimaryKey(autoGenerate = true) val id: Long = 0,
	@ColumnInfo(defaultValue = "''") val agentId: String = "",
	@ColumnInfo(defaultValue = "''") val sessionId: String = "",
	@ColumnInfo(defaultValue = "0") val tokensIn: Long = 0,
	@ColumnInfo(defaultValue = "0") val tokensOut: Long = 0,
	@ColumnInfo(defaultValue = "0") val cost: Double = 0.0,
	val at: Long,
)

// ---------- 6. agent_messages ----------
@Entity(tableName = "agent_messages")
data class AgentMessageEntity(
	@PrimaryKey val id: String,
	val fromAgent: String,
	val toAgent: String,
	@ColumnInfo(defaultValue = "''") val sessionId: String = "",
	@ColumnInfo(defaultValue = "'note'") val kind: String = "note",
	@ColumnInfo(defaultValue = "''") val body: String = "",
	val readAt: Long? = null,
	val createdAt: Long,
)

// ---------- 7. agent_todos ----------
@Entity(tableName = "agent_todos")
data class AgentTodoEntity(
	@PrimaryKey val id: String,
	@ColumnInfo(defaultValue = "''") val sessionId: String = "",
	val text: String,
	@ColumnInfo(defaultValue = "'user'") val source: String = "user",
	@ColumnInfo(defaultValue = "'open'") val status: String = "open",
	val doneAt: Long? = null,
	val createdAt: Long,
	val updatedAt: Long,
)

// ---------- 8. peer_groups / peer_proposals ----------
@Entity(tableName = "peer_groups")
data class PeerGroupEntity(
	@PrimaryKey val id: String,
	@ColumnInfo(defaultValue = "''") val title: String = "",
	@ColumnInfo(defaultValue = "''") val task: String = "",
	@ColumnInfo(defaultValue = "'custom'") val templateKey: String = "custom",
	@ColumnInfo(defaultValue = "'open'") val status: String = "open",
	@ColumnInfo(defaultValue = "''") val winnerId: String = "",
	@ColumnInfo(defaultValue = "''") val summary: String = "",
	val createdAt: Long,
	val updatedAt: Long,
)

@Entity(tableName = "peer_proposals")
data class PeerProposalEntity(
	@PrimaryKey val id: String,
	val groupId: String,
	val agentId: String,
	@ColumnInfo(defaultValue = "''") val text: String = "",
	@ColumnInfo(defaultValue = "0") val vote: Int = 0,
	val createdAt: Long,
)

// ---------- 9. peer_votes（复合主键） ----------
@Entity(tableName = "peer_votes", primaryKeys = ["groupId", "voterId", "targetId"])
data class PeerVoteEntity(
	val groupId: String,
	val voterId: String,
	val targetId: String,
	val vote: Int,
	val createdAt: Long,
)

// =========================== DAOs ===========================
// 只放 P0 需要的读写面；扩展时**只加方法，不改实体**（实体变更必须同时升 version + 加迁移）。

@Dao
interface AgentDao {
	@Query("SELECT * FROM agents ORDER BY builtin DESC, createdAt")
	suspend fun all(): List<AgentEntity>

	@Query("SELECT * FROM agents WHERE id = :id")
	suspend fun byId(id: String): AgentEntity?

	@Insert(onConflict = OnConflictStrategy.REPLACE)
	suspend fun upsert(a: AgentEntity)

	@Update
	suspend fun update(a: AgentEntity)
}

@Dao
interface SessionDao {
	@Query("SELECT * FROM sessions WHERE parentId = '' ORDER BY pinned DESC, updatedAt DESC")
	suspend fun roots(): List<SessionEntity>

	@Query("SELECT * FROM sessions WHERE parentId = :parentId ORDER BY createdAt")
	suspend fun children(parentId: String): List<SessionEntity>

	@Query("SELECT * FROM sessions WHERE id = :id")
	suspend fun byId(id: String): SessionEntity?

	@Insert(onConflict = OnConflictStrategy.REPLACE)
	suspend fun upsert(s: SessionEntity)

	@Query("UPDATE sessions SET status = :status, updatedAt = :at WHERE id = :id")
	suspend fun setStatus(id: String, status: String, at: Long)

	@Query("DELETE FROM sessions WHERE id = :id")
	suspend fun delete(id: String)
}

@Dao
interface MessageDao {
	@Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY seq")
	suspend fun ofSession(sessionId: String): List<MessageEntity>

	@Query("SELECT COALESCE(MAX(seq), -1) FROM messages WHERE sessionId = :sessionId")
	suspend fun maxSeq(sessionId: String): Long

	@Insert(onConflict = OnConflictStrategy.REPLACE)
	suspend fun insert(m: MessageEntity)

	/** 检查点回滚用：整段替换前先清空该会话的 transcript。 */
	@Query("DELETE FROM messages WHERE sessionId = :sessionId")
	suspend fun deleteBySession(sessionId: String)
}

@Dao
interface AuditDao {
	@Insert
	suspend fun insert(a: ToolAuditEntity): Long

	@Query("SELECT * FROM tool_audit ORDER BY at DESC LIMIT :limit")
	suspend fun recent(limit: Int): List<ToolAuditEntity>
}

@Dao
interface UsageDao {
	@Insert
	suspend fun insert(u: UsageEntity): Long

	@Query("SELECT COALESCE(SUM(tokensIn),0) FROM usage WHERE sessionId = :sessionId")
	suspend fun tokensInOf(sessionId: String): Long

	@Query("SELECT COALESCE(SUM(tokensOut),0) FROM usage WHERE sessionId = :sessionId")
	suspend fun tokensOutOf(sessionId: String): Long
}

@Dao
interface AgentMessageDao {
	/** 总线消息落库（全部走绑定参数，无字符串拼接）。 */
	@Insert(onConflict = OnConflictStrategy.REPLACE)
	suspend fun insert(m: AgentMessageEntity)

	@Query("SELECT * FROM agent_messages WHERE toAgent = :toAgent AND readAt IS NULL ORDER BY createdAt ASC")
	suspend fun inbox(toAgent: String): List<AgentMessageEntity>

	@Query("UPDATE agent_messages SET readAt = :at WHERE toAgent = :toAgent AND readAt IS NULL")
	suspend fun markRead(toAgent: String, at: Long): Int

	@Query("SELECT COUNT(*) FROM agent_messages WHERE toAgent = :toAgent AND readAt IS NULL")
	suspend fun unreadCount(toAgent: String): Int
}

@Database(
	entities = [
		AgentEntity::class,
		SessionEntity::class,
		MessageEntity::class,
		ToolAuditEntity::class,
		UsageEntity::class,
		AgentMessageEntity::class,
		AgentTodoEntity::class,
		PeerGroupEntity::class,
		PeerProposalEntity::class,
		PeerVoteEntity::class,
	],
	version = 9,
	exportSchema = true,
)
abstract class AiDatabase : RoomDatabase() {
	abstract fun agents(): AgentDao
	abstract fun sessions(): SessionDao
	abstract fun messages(): MessageDao
	abstract fun audit(): AuditDao
	abstract fun usage(): UsageDao
	abstract fun agentMessages(): AgentMessageDao
}

/** AiDatabase 的打开入口（唯一路径：BundledSQLiteDriver + 真实文件）。 */
object AiDbFactory {
	fun open(aiDbFile: Path): AiDatabase =
		Room.databaseBuilder(aiDbFile.toAbsolutePath().toString()) { AiDatabase_Impl() }
			.setDriver(BundledSQLiteDriver())
			// 迁移登记处：实体结构真的变了时，Room 靠这些迁移把旧库升上来。
			// **不配 fallbackToDestructiveMigration**——那会删库重建，用户数据当场消失。
			.apply { AiDbMigrations.ALL.forEach { addMigrations(it) } }
			.build()

	/** 认领 + 打开一步到位（对已是认领态的库幂等）。 */
	suspend fun openAdopted(aiDbFile: Path): AiDatabase {
		val hash = RoomJvm.identityHashOf(
			scratchFile = aiDbFile.resolveSibling("ai-identity-scratch.db"),
			create = { AiDatabase_Impl() },
			touch = { it.agents().all() },
		)
		AiDbAdoption.adopt(aiDbFile, targetVersion = 9, identityHash = hash)
		return open(aiDbFile)
	}
}
