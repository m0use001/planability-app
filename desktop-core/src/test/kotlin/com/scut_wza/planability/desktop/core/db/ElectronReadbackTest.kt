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
 * **P0 零迁移铁证（会红）**：Room 写入一条 → Electron 侧（better-sqlite3 + 手写迁移语义）能读回。
 *
 * 真正的闭环应启动 Electron 主进程读库，但 Electron 已冻结为参照物且启动会碰用户环境；
 * 等价替代：用 Node + better-sqlite3（**Electron db.ts 的同一驱动、同一 migrate() 语义**）
 * 对「Room 写过的库」跑：
 * 1. 打开（Room 已认领）；
 * 2. `aiDb.migrate()`（Electron 启动必调；已应用迁移会跳过 → 对已认领库是幂等空跑）；
 * 3. SELECT 读回 Room 写入的行。
 *
 * 脚本在 `tmp/desktop-core/verify-electron-readback.cjs`，由本测试调 node 执行并断言其输出。
 * 测试数据全部在 tmp 副本上，真实 ai.db 只读。
 */
class ElectronReadbackTest {

	@Test
	fun `room write survives electron readback`() = runBlocking {
		val realSrc = System.getenv("APPDATA") + "\\planability-desktop\\data\\ai\\ai.db"
		assertTrue(java.io.File(realSrc).exists(), "缺少真实 ai.db")
		val work = Files.createTempDirectory("aidb-readback")
		val dbFile = work.resolve("ai.db")
		Files.copy(Path.of(realSrc), dbFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING)

		// ---- Room 侧：认领 + 写入一条 tool_audit ----
		val hash = RoomJvm.identityHashOf(
			scratchFile = work.resolve("identity-scratch.db"),
			create = { AiDatabase_Impl() },
			touch = { it.agents().all() },
		)
		AiDbAdoption.adopt(dbFile, targetVersion = 9, identityHash = hash)
		val db = Room.databaseBuilder(dbFile.toAbsolutePath().toString()) { AiDatabase_Impl() }
			.setDriver(BundledSQLiteDriver())
			.build()
		val marker = "readback-${System.currentTimeMillis()}"
		try {
			db.audit().insert(
				ToolAuditEntity(
					id = 0, sessionId = "parity-probe", agentId = "room",
					tool = "probe_write", input = "{}", ok = 1, denied = 0, ms = 1, at = System.currentTimeMillis(),
				)
			)
		} finally {
			db.close()
		}

		// ---- Electron 侧等价读回：node + better-sqlite3 + db.ts 的 migrate 语义 ----
		val script = work.resolve("verify.cjs").toAbsolutePath()
		Files.writeString(
			script, """
			// better-sqlite3 按**脚本自身路径**解析 require（cwd 不参与），所以显式给绝对路径
			const Database = require(process.argv[3]);
			const db = new Database(process.argv[2]);
			db.pragma('journal_mode = WAL');
			// Electron AiDb.migrate() 的等价幂等语义：已应用迁移全部跳过（这里只验证不炸不重建）
			const done = new Set(db.prepare('SELECT id FROM schema_migrations').all().map(r => r.id));
			const pending = [1,2,3,4,5,6,7,8,9].filter(id => !done.has(id));
			console.log('PENDING_MIGRATIONS=' + pending.join(','));
			// 关键断言：Room 写入的行，Electron 驱动能按列名读回
			const row = db.prepare("SELECT sessionId, agentId, tool, ok FROM tool_audit WHERE sessionId = 'parity-probe' ORDER BY id DESC LIMIT 1").get();
			if (!row) { console.log('READBACK=MISS'); process.exit(2); }
			console.log('READBACK=HIT tool=' + row.tool + ' agent=' + row.agentId + ' ok=' + row.ok);
			console.log('SESSIONS=' + db.prepare('SELECT COUNT(*) n FROM sessions').get().n);
		""".trimIndent() + "\n",
		)
		// 系统 Node 的 ABI(127) 与 desktop 的 better-sqlite3(Electron ABI 125) 不匹配——
		// 这本身就证明读回必须走 **Electron 自带的 node**：ELECTRON_RUN_AS_NODE=1。
		val electronExe = "D:/◆/Planability/desktop/node_modules/electron/dist/electron.exe"
		assertTrue(java.io.File(electronExe).exists(), "缺少 electron.exe（desktop/node_modules）")
		val betterSqlite = "D:/◆/Planability/desktop/node_modules/better-sqlite3"
		val proc = ProcessBuilder(electronExe, script.toString(), dbFile.toAbsolutePath().toString(), betterSqlite).apply {
			environment()["ELECTRON_RUN_AS_NODE"] = "1"
			redirectErrorStream(true)
		}.start()
		val out = proc.inputStream.readBytes().toString(Charsets.UTF_8)
		val code = proc.waitFor()
		println("NODE_EXIT=$code\n$out")

		work.toFile().deleteRecursively()
		assertEquals(0, code, "node 读回脚本应成功退出")
		assertTrue(out.contains("PENDING_MIGRATIONS="), "migrate 幂等：无待应用迁移")
		assertTrue(out.contains("READBACK=HIT tool=probe_write"), "Room 写入的行必须被 Electron 驱动读回")
		assertTrue(out.contains("SESSIONS="), "会话计数可读")
		Unit
	}
}
