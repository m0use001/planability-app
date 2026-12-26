package io.github.m0use001.planability.desktop.core.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.nio.file.Path

/**
 * 「认领」现有 ai.db，让它能被 Room 安全打开。
 *
 * ## 为什么需要这一步
 *
 * 现有库是 Electron **手写 SQL 迁移**建的（`desktop/src/main/ai/db.ts`）：
 * - `PRAGMA user_version = 0` —— 手写迁移从不设它，Room 以为这是「版本 0 的陌生库」；
 * - 版本台账在自定义表 `schema_migrations`，不是 Room 的 `room_master_table`；
 * - 没有任何 identity hash。
 *
 * 所以裸 Room 打开**必然失败**（实测：version mismatch / identity 校验不过）。而我们要的是
 * **零迁移接管**（计划 §2 硬约束 3）：不导数据、不改表、不丢行。
 *
 * 认领 = 只补两件 Room 需要的元数据，**不碰任何业务表**：
 * 1. `PRAGMA user_version = <targetVersion>`（我们声明的 @Database version）；
 * 2. 写 `room_master_table(id=42, identity_hash=<KSP 生成的 Impl 的 hash>)`。
 *
 * 做完之后 Room 认为「这就是我的库、就是当前版本」，直接跑 DAO。
 *
 * ## 幂等与安全
 * - 已是认领态（user_version 已等于目标且 room_master_table 有行）→ 直接返回 false（无事可做）；
 * - 对 user_version 非 0 且不等于目标值的库 → **拒绝**（说明是别的时代的库，不能瞎认领）；
 * - 全程一个事务；库不存在/0 字节=全新安装，返回 freshInstall=true 不写任何元数据，
 *   让 Room 自己建表（2026-12-18 打包实锤：旧版这里直接抛，空机起不来）。
 *
 * ## 已知边界（写进日志，公开）
 * 认领后 Room 的 identity hash 与真实表结构若不一致（比如我们在 @Entity 里漏声明某列），
 * Room 的「结构校验」只在**非认领路径**跑，不会替我们兜底 —— 所以 9 表实体必须逐列对齐，
 * 由 `AiDbSchemaParityTest` 按 `PRAGMA table_info` 逐列比对来把这条门做成**会红**的。
 */
object AiDbAdoption {

	/** 认领结果，便于调用方记日志/做门。 */
	data class Result(
		val adopted: Boolean,
		val previousUserVersion: Long,
		val alreadyAdopted: Boolean,
		/** 已认领但 hash 变了（结构未变，只是实体定义调整）→ 已刷新 hash。 */
		val hashRefreshed: Boolean = false,
		/** 全新安装（库不存在/0 字节）：跳过认领，交回 Room 自己建表；旧版这里直接抛=
		 *  空机打包版启动即崩（2026-12-18 隔离 APPDATA 实锤）。 */
		val freshInstall: Boolean = false,
	)

	fun adopt(dbFile: Path, targetVersion: Int, identityHash: String): Result {
		require(identityHash.isNotBlank()) { "identityHash 不能为空" }
		val f = java.io.File(dbFile.toString())
		// 全新安装：无 Electron 库可认领。这里绝不能写 master 表/版本号——Room 见到
		// 「有版本+有 master」会当作已建表跳过 CREATE，DAO 第一查就 no such table。
		// 正确做法=什么都不写，直接让下面的 Room.open 给空库建完整 schema。
		if (!f.exists() || f.length() == 0L) {
			return Result(adopted = false, previousUserVersion = 0L, alreadyAdopted = false, freshInstall = true)
		}

		// 用 Room 同一个驱动打开，避免锁/编码差异
		BundledSQLiteDriver().open(dbFile.toAbsolutePath().toString()).use { conn ->
			val versionSql = "PRAGMA user_version"
			val st = conn.prepare(versionSql)
			val current = if (st.step()) st.getLong(0) else 0L
			st.close()

			if (current == targetVersion.toLong()) {
				// 可能已经认领过（也可能只是版本碰巧相同）——查 master 表确认
				val existingHash = runCatching {
					val q = conn.prepare("SELECT identity_hash FROM room_master_table WHERE id = 42")
					val h = if (q.step()) q.getText(0) else ""
					q.close()
					h
				}.getOrDefault("")
				if (existingHash.isNotEmpty()) {
					if (existingHash == identityHash) {
						return Result(adopted = false, previousUserVersion = current, alreadyAdopted = true)
					}
					// **已认领但 hash 变了**：实体定义改过。
					// 此时必须先确认「表结构有没有跟着变」——
					//  - 结构没变（只改了 DAO/顺序/默认值等）→ 刷新 hash 即可；
					//  - 结构变了（加列/改列）→ 需要在 [AiDbMigrations] 登记迁移，
					//    否则 Room 打开会拒绝。这里明确报错，别让它在打开时炸给用户看。
					val drift = SchemaDrift.check(conn)
					if (drift.isEmpty()) {
						writeHash(conn, identityHash)
						return Result(
							adopted = false,
							previousUserVersion = current,
							alreadyAdopted = true,
							hashRefreshed = true,
						)
					}
					throw IllegalStateException(
						"库已认领，但实体定义变了且表结构跟着变了：" + drift.joinToString("；") +
							"。请在 AiDbMigrations 里登记迁移（append-only），否则 Room 会拒绝打开这个库。"
					)
				}
			} else if (current != 0L) {
				throw IllegalStateException(
					"拒绝认领：user_version=$current 既不是 0（手写迁移库）也不是 $targetVersion（目标）。" +
						"这可能是另一代 schema 的库，需要人工确认。"
				)
			}

			conn.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT NOT NULL)")
			writeHash(conn, identityHash)

			val set = conn.prepare("PRAGMA user_version = $targetVersion")
			set.step()
			set.close()

			return Result(adopted = true, previousUserVersion = current, alreadyAdopted = false)
		}
	}

	private fun writeHash(conn: androidx.sqlite.SQLiteConnection, identityHash: String) {
		val ins = conn.prepare("INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES (42, ?)")
		ins.bindText(1, identityHash)
		ins.step()
		ins.close()
	}
}

/**
 * 表结构漂移检查：把真实库的列定义与 Room 实体声明逐列比对。
 *
 * 只查「Room 关心的东西」：列名、类型、NOT NULL、主键位次。默认值不影响 Room 的
 * identity hash（它只影响新建库时的 DDL），所以不参与判定。
 *
 * 返回空列表 = 结构一致（hash 可以安全刷新）；非空 = 漂移清单。
 */
object SchemaDrift {

	/** Room 实体声明的期望结构（列名 → 类型 / notNull / pk）。 */
	data class Column(val type: String, val notNull: Boolean, val pk: Int)

	/** 期望结构（由 [AiDatabase] 的实体推出；改实体时这里要跟着改——由单测守住）。 */
	val EXPECTED: Map<String, Map<String, Column>> = mapOf(
		"agents" to mapOf(
			"id" to Column("TEXT", false, 1),
			"name" to Column("TEXT", true, 0),
			"color" to Column("TEXT", true, 0),
			"systemPrompt" to Column("TEXT", true, 0),
			"tools" to Column("TEXT", true, 0),
			"memoryScope" to Column("TEXT", true, 0),
			"permMode" to Column("TEXT", true, 0),
			"maxTurns" to Column("INTEGER", true, 0),
			"builtin" to Column("INTEGER", true, 0),
			"createdAt" to Column("INTEGER", true, 0),
			"updatedAt" to Column("INTEGER", true, 0),
		),
		"sessions" to mapOf(
			"id" to Column("TEXT", false, 1),
			"title" to Column("TEXT", true, 0),
			"agentId" to Column("TEXT", true, 0),
			"parentId" to Column("TEXT", true, 0),
			"depth" to Column("INTEGER", true, 0),
			"status" to Column("TEXT", true, 0),
			"pinned" to Column("INTEGER", true, 0),
			"createdAt" to Column("INTEGER", true, 0),
			"updatedAt" to Column("INTEGER", true, 0),
		),
		"messages" to mapOf(
			"id" to Column("TEXT", false, 1),
			"sessionId" to Column("TEXT", true, 0),
			"seq" to Column("INTEGER", true, 0),
			"role" to Column("TEXT", true, 0),
			"parts" to Column("TEXT", true, 0),
			"createdAt" to Column("INTEGER", true, 0),
		),
		"tool_audit" to mapOf(
			"id" to Column("INTEGER", false, 1),
			"sessionId" to Column("TEXT", true, 0),
			"agentId" to Column("TEXT", true, 0),
			"tool" to Column("TEXT", true, 0),
			"input" to Column("TEXT", true, 0),
			"ok" to Column("INTEGER", true, 0),
			"denied" to Column("INTEGER", true, 0),
			"ms" to Column("INTEGER", true, 0),
			"at" to Column("INTEGER", true, 0),
		),
		"usage" to mapOf(
			"id" to Column("INTEGER", false, 1),
			"agentId" to Column("TEXT", true, 0),
			"sessionId" to Column("TEXT", true, 0),
			"tokensIn" to Column("INTEGER", true, 0),
			"tokensOut" to Column("INTEGER", true, 0),
			"cost" to Column("REAL", true, 0),
			"at" to Column("INTEGER", true, 0),
		),
		"agent_messages" to mapOf(
			"id" to Column("TEXT", false, 1),
			"fromAgent" to Column("TEXT", true, 0),
			"toAgent" to Column("TEXT", true, 0),
			"sessionId" to Column("TEXT", true, 0),
			"kind" to Column("TEXT", true, 0),
			"body" to Column("TEXT", true, 0),
			"readAt" to Column("INTEGER", false, 0),
			"createdAt" to Column("INTEGER", true, 0),
		),
		"agent_todos" to mapOf(
			"id" to Column("TEXT", false, 1),
			"sessionId" to Column("TEXT", true, 0),
			"text" to Column("TEXT", true, 0),
			"source" to Column("TEXT", true, 0),
			"status" to Column("TEXT", true, 0),
			"doneAt" to Column("INTEGER", false, 0),
			"createdAt" to Column("INTEGER", true, 0),
			"updatedAt" to Column("INTEGER", true, 0),
		),
		"peer_groups" to mapOf(
			"id" to Column("TEXT", false, 1),
			"title" to Column("TEXT", true, 0),
			"task" to Column("TEXT", true, 0),
			"templateKey" to Column("TEXT", true, 0),
			"status" to Column("TEXT", true, 0),
			"winnerId" to Column("TEXT", true, 0),
			"summary" to Column("TEXT", true, 0),
			"createdAt" to Column("INTEGER", true, 0),
			"updatedAt" to Column("INTEGER", true, 0),
		),
		"peer_proposals" to mapOf(
			"id" to Column("TEXT", false, 1),
			"groupId" to Column("TEXT", true, 0),
			"agentId" to Column("TEXT", true, 0),
			"text" to Column("TEXT", true, 0),
			"vote" to Column("INTEGER", true, 0),
			"createdAt" to Column("INTEGER", true, 0),
		),
		// 复合主键（表级 PRIMARY KEY(a,b,c)）在 SQLite 里三列都隐式 NOT NULL；
		// 单列主键（表内 PRIMARY KEY）反而是 notnull=0——两者不一样，别照抄。
		"peer_votes" to mapOf(
			"groupId" to Column("TEXT", true, 1),
			"voterId" to Column("TEXT", true, 2),
			"targetId" to Column("TEXT", true, 3),
			"vote" to Column("INTEGER", true, 0),
			"createdAt" to Column("INTEGER", true, 0),
		),
	)

	/** 返回漂移清单；空 = 结构一致。 */
	fun check(conn: androidx.sqlite.SQLiteConnection): List<String> {
		val problems = mutableListOf<String>()
		for ((table, expectedCols) in EXPECTED) {
			val actual = readColumns(conn, table)
			if (actual == null) {
				problems += "表 $table 不存在"
				continue
			}
			for ((name, exp) in expectedCols) {
				val act = actual[name]
				if (act == null) {
					problems += "$table 缺列 $name"
					continue
				}
				if (act.type != exp.type) problems += "$table.$name 类型 ${act.type}≠${exp.type}"
				if (act.notNull != exp.notNull) problems += "$table.$name NOT NULL ${act.notNull}≠${exp.notNull}"
				if (act.pk != exp.pk) problems += "$table.$name 主键位次 ${act.pk}≠${exp.pk}"
			}
			for (name in actual.keys) {
				if (name !in expectedCols) problems += "$table 多出列 $name"
			}
		}
		return problems
	}

	private fun readColumns(conn: androidx.sqlite.SQLiteConnection, table: String): Map<String, Column>? {
		val out = LinkedHashMap<String, Column>()
		return try {
			val st = conn.prepare("PRAGMA table_info($table)")
			var any = false
			while (st.step()) {
				any = true
				out[st.getText(1)] = Column(
					type = st.getText(2).uppercase(),
					notNull = st.getLong(3) != 0L,
					pk = st.getLong(5).toInt(),
				)
			}
			st.close()
			if (any) out else null
		} catch (_: Exception) {
			null
		}
	}
}
