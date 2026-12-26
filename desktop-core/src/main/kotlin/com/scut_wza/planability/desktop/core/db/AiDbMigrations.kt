package io.github.m0use001.planability.desktop.core.db

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * ai.db 的 Room 迁移（append-only，语义照抄 Electron `db.ts` 的 MIGRATIONS 纪律：
 * **已发布的迁移永不修改，只追加**）。
 *
 * ## 为什么需要它
 * 认领把一个「手写 SQL 迁移库」交给了 Room。此后**实体定义一改，identity hash 就变**，
 * Room 会拒绝打开这个库（`Room cannot verify the data integrity`）。
 * 没有迁移路径的话，一次实体字段调整就等于**用户的库打不开**。
 *
 * ## 两条路径的分工
 * - **结构没变**（只是 DAO 增删、实体顺序等不影响表结构的变化）：
 *   由 [AiDbAdoption] 直接刷新 hash——不需要迁移；
 * - **结构变了**（加列/改列/加表）：必须在这里登记一条 [Migration]，
 *   Room 才会带着迁移打开旧库。**漏登记 = 库打不开**，所以 [AiDbAdoption] 会明确报错，
 *   而不是让它在打开时才炸。
 *
 * 版本号与 Electron 侧一致：Electron 的 9 个迁移对应 Room 的 `version = 9`，
 * 之后的 Room 迁移号接着往后排（10、11…）。
 */
object AiDbMigrations {

	/**
	 * 已登记的迁移（start → end）。
	 *
	 * 目前为空：认领进来的库 schema 与手写迁移完全一致（10 表 78 列逐列比对过），
	 * 所以第一个 Room 版本直接就是 9。**下一次改实体字段时在这里追加**：
	 *
	 * ```
	 * val M10_TO_11 = object : Migration(10, 11) {
	 *     override fun migrate(db: SQLiteConnection) {
	 *         db.execSQL("ALTER TABLE todos ADD COLUMN newCol TEXT NOT NULL DEFAULT ''")
	 *     }
	 * }
	 * ```
	 */
	val ALL: Array<Migration> = emptyArray()

	/** 目标版本（= [AiDatabase] 的 version）。 */
	const val TARGET_VERSION = 9
}
