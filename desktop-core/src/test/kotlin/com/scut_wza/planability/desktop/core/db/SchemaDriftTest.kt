package io.github.m0use001.planability.desktop.core.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * **schema 漂移与升级路径门（会红）**。
 *
 * 这批门存在的理由是一条真实踩过的坑：认领把「手写 SQL 迁移库」交给了 Room，
 * 之后**实体定义一改 identity hash 就变**，Room 会拒绝打开用户的库——
 * 「一次实体字段调整 = 用户的库打不开」。
 *
 * 三条门：
 * 1. **结构没变 → 刷新 hash**：库继续可开（DAO 增删等不算结构变更）；
 * 2. **结构变了 → 明确报错要求登记迁移**：而不是让它在打开时才炸给用户看；
 * 3. **漂移检查本身要准**：真实库零漂移；人为加一列后必须报出那一列。
 */
class SchemaDriftTest {

	private fun copyRealDb(tag: String): Path {
		val src = System.getenv("APPDATA") + "\\planability-desktop\\data\\ai\\ai.db"
		assertTrue(java.io.File(src).exists(), "本机应有真实 ai.db")
		val dst = Files.createTempDirectory("drift-$tag").resolve("ai.db")
		Files.copy(Path.of(src), dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
		return dst
	}

	private suspend fun productionHash(scratch: Path): String = RoomJvm.identityHashOf(
		scratchFile = scratch,
		create = { AiDatabase_Impl() },
		touch = { it.agents().all() },
	)

	@Test
	fun `real database has zero drift`(): Unit = runBlocking {
		val copy = copyRealDb("clean")
		BundledSQLiteDriver().open(copy.toAbsolutePath().toString()).use { conn ->
			val problems = SchemaDrift.check(conn)
			assertEquals(emptyList(), problems, "真实库与实体声明有漂移：\n" + problems.joinToString("\n"))
		}
		copy.toFile().parentFile?.deleteRecursively()
	}

	@Test
	fun `schema change is detected and refused with migration hint`(): Unit = runBlocking {
		val copy = copyRealDb("changed")
		// 人为加一列（模拟实体加了字段但没登记迁移）
		BundledSQLiteDriver().open(copy.toAbsolutePath().toString()).use { conn ->
			conn.execSQL("ALTER TABLE agent_todos ADD COLUMN brandNew TEXT NOT NULL DEFAULT ''")
		}
		// 先用生产 hash 认领（此时库处于正常认领态）
		val hash = productionHash(copy.resolveSibling("scratch.db"))
		AiDbAdoption.adopt(copy, targetVersion = 9, identityHash = hash)

		// 再模拟「实体定义变了 + 结构跟着变了」：换一个新 hash + 结构真的漂了
		val err = assertFailsWith<IllegalStateException>("结构变了必须报错") {
			AiDbAdoption.adopt(copy, targetVersion = 9, identityHash = "hash-after-entity-change")
		}
		assertTrue(err.message!!.contains("AiDbMigrations"), "报错要指向迁移登记处：${err.message}")
		assertTrue(err.message!!.contains("brandNew"), "报错要说清哪列漂移了：${err.message}")
		copy.toFile().parentFile?.deleteRecursively()
	}

	@Test
	fun `hash refresh when structure unchanged`(): Unit = runBlocking {
		val copy = copyRealDb("refresh")
		val hash = productionHash(copy.resolveSibling("scratch.db"))
		// 先正常认领
		AiDbAdoption.adopt(copy, targetVersion = 9, identityHash = hash)
		// 换一个 hash（模拟实体定义调整但表结构没变）→ 应刷新而不是报错
		val res = AiDbAdoption.adopt(copy, targetVersion = 9, identityHash = "new-hash-after-refactor")
		assertTrue(res.hashRefreshed, "结构没变时应刷新 hash：$res")
		// 刷新后再认领同一 hash → 幂等
		val res2 = AiDbAdoption.adopt(copy, targetVersion = 9, identityHash = "new-hash-after-refactor")
		assertTrue(res2.alreadyAdopted && !res2.hashRefreshed, "再次认领应幂等：$res2")
		copy.toFile().parentFile?.deleteRecursively()
	}
}
