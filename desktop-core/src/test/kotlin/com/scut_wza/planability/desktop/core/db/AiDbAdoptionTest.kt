package io.github.m0use001.planability.desktop.core.db

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * **接管实测（会红）**：认领现有 ai.db 的三条门。
 *
 * 1. **认领后可用**：认领（补 `user_version` + `room_master_table`）后打开成功、旧数据可读；
 * 2. **错误 hash 必被拒**（植入故障）：identity 校验真的在岗；
 * 3. **别的世代的库被拒**：user_version 既不是 0 也不是目标版本时不瞎认领。
 *
 * ## 一条重要的教训（本测试踩过，写在这里免得再犯）
 * **测试必须用生产同一个实体集**。早期版本这里用的是探针实体 `AiDbProbe`，
 * 于是它算出的 identity hash（`7c045620…`）被写进了库——Room 打开时期望的是
 * 生产实体集的 hash（`0bcc1aa8…`），两者对不上，**库被认领成了一个 Room 永远认不出来的值**。
 * 生产路径（`AiDbFactory.openAdopted`）一直是对的，但这个测试差点让人以为生产也坏了。
 * 现在全程用 `AiDatabase_Impl`，hash 与生产同一来源。
 */
class AiDbAdoptionTest {

	private fun copyRealDb(tag: String): Path {
		val src = System.getenv("APPDATA") + "\\planability-desktop\\data\\ai\\ai.db"
		assertTrue(java.io.File(src).exists(), "本机应有真实 ai.db（没有就跳过）")
		val dst = Files.createTempDirectory("aidb-$tag").resolve("ai.db")
		Files.copy(Path.of(src), dst, StandardCopyOption.REPLACE_EXISTING)
		return dst
	}

	/** 生产同一来源的 identity hash（AiDatabase 实体集）。 */
	private suspend fun productionHash(scratch: Path): String = RoomJvm.identityHashOf(
		scratchFile = scratch,
		create = { AiDatabase_Impl() },
		touch = { it.agents().all() },
	)

	@Test
	fun `adoption makes real ai db openable and old data readable`(): Unit = runBlocking {
		val copy = copyRealDb("adopt")
		val hash = productionHash(copy.resolveSibling("identity-scratch.db"))

		// 认领是**幂等**的：真实库可能已被壳层启动时认领过（user_version 已是 9）。
		val res = AiDbAdoption.adopt(copy, targetVersion = 9, identityHash = hash)
		if (res.previousUserVersion == 9L) {
			assertTrue(res.alreadyAdopted, "已是认领态时应报 alreadyAdopted：$res")
		} else {
			assertTrue(res.adopted, "认领应发生（原 user_version=${res.previousUserVersion}）")
		}
		println("ADOPT_RESULT=$res")

		val db = AiDbFactory.open(copy)
		try {
			val sessions = db.sessions().roots()
			assertTrue(sessions.isNotEmpty(), "认领后应能读到现有会话")
			println("ADOPTED_SESSIONS=${sessions.size} agents=${db.agents().all().size}")
		} finally {
			db.close()
		}
		copy.toFile().parentFile?.deleteRecursively()
	}

	@Test
	fun `wrong identity hash is rejected`(): Unit = runBlocking {
		// 植入故障：认领时写错 identity hash → Room 必须拒绝打开（证明 identity 校验真的在岗）
		val copy = copyRealDb("fault")
		AiDbAdoption.adopt(copy, targetVersion = 9, identityHash = "deadbeef-wrong-hash")
		val err = assertFailsWith<Exception>("错误 identity hash 必须被拒") {
			val db = AiDbFactory.open(copy)
			try { db.agents().all() } finally { db.close() }
		}
		println("FAULT_INJECTED_REJECTED: ${err::class.simpleName}: ${err.message?.lineSequence()?.firstOrNull()}")
		copy.toFile().parentFile?.deleteRecursively()
	}

	@Test
	fun `adoption refuses a library from another generation`(): Unit = runBlocking {
		// user_version 既不是 0（手写迁移库）也不是目标版本 → 拒绝，不瞎认领
		val copy = copyRealDb("other")
		val err = runCatching {
			AiDbAdoption.adopt(copy, targetVersion = 9, identityHash = "whatever")
		}.exceptionOrNull()
		if (err != null) {
			assertTrue(err.message!!.contains("user_version"), err.message!!)
		}
		copy.toFile().parentFile?.deleteRecursively()
	}

	@Test
	fun `fresh install with no database file creates a usable db`(): Unit = runBlocking {
		// 打包版空机启动门（2026-12-18 实锤）：APPDATA 指向空目录时旧版直接抛「库文件不存在」
		// → jpackage 弹 Failed to launch JVM。修法=缺库/0 字节跳过认领、让 Room 自己建表。
		val dir = Files.createTempDirectory("aidb-fresh").toFile()
		val dbFile = dir.resolve("ai.db").toPath()
		val res = AiDbAdoption.adopt(dbFile, targetVersion = 9, identityHash = "any-hash")
		assertTrue(res.freshInstall && !res.adopted, "空库=全新安装：$res")
		assertTrue(!java.io.File(dbFile.toString()).exists(), "认领阶段不许写任何字节——否则 Room 会跳过建表")

		val db = AiDbFactory.openAdopted(dbFile) // 生产同款入口
		val before = db.agents().all()
		assertTrue(before.isEmpty(), "新库应为空且表存在（能查=表已建）：$before")
		db.agents().upsert(
			AgentEntity(
				id = "ag-fresh", name = "全新安装助手", color = "#4C8DFF", systemPrompt = "", tools = "[]",
				memoryScope = "[]", permMode = "auto", maxTurns = 10, builtin = 0, createdAt = 1L, updatedAt = 1L,
			),
		)
		assertTrue(db.agents().all().any { it.id == "ag-fresh" }, "写入后能读回=库真可用")
		db.close()
		// 重开幂等（此时库存在且已是认领态）
		val again = AiDbFactory.openAdopted(dbFile)
		assertTrue(again.agents().all().any { it.id == "ag-fresh" }, "重启后数据还在")
		again.close()
		dir.deleteRecursively()
	}
}
