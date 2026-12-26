package io.github.m0use001.planability.desktop.core.agents

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.github.m0use001.planability.desktop.core.db.AiDatabase
import io.github.m0use001.planability.desktop.core.db.AiDatabase_Impl
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * 多代理内核验收门（全部会红）：
 * 1. **并发上限**真的生效（并发峰值不超过 limit，且排队的不丢）；
 * 2. **派生深度上限**超限直接拒（循环防护），不是无限递归；
 * 3. **abort** 能把 running/queued 全停；
 * 4. **总线**消息落库 + 未读计数 + 标记已读；
 * 5. **用量台账**逐条落库；
 * 6. **会话徽标**状态随 run 变化。
 */
class AgentManagerTest {

	private fun newDb(): Pair<AiDatabase, java.io.File> {
		val dir = Files.createTempDirectory("agentmgr")
		val f = dir.resolve("ai.db").toFile()
		val db = Room.databaseBuilder(f.absolutePath) { AiDatabase_Impl() }
			.setDriver(BundledSQLiteDriver())
			.build()
		return db to dir.toFile()
	}

	private fun runner(
		delayMs: Long = 60,
		peak: AtomicInteger = AtomicInteger(0),
		current: AtomicInteger = AtomicInteger(0),
	): TurnRunner = TurnRunner { _, _, _, _, instruction, _, _ ->
		val now = current.incrementAndGet()
		peak.updateAndGet { p -> maxOf(p, now) }
		delay(delayMs)
		current.decrementAndGet()
		"done:" + instruction
	}

	@Test
	fun `concurrency limit is enforced and queued runs all complete`() = runBlocking {
		val (db, dir) = newDb()
		try {
			val peak = AtomicInteger(0)
			val cur = AtomicInteger(0)
			val mgr = AgentManager(db, concurrency = 2, turnRunner = runner(80, peak, cur))
			val agent = mgr.upsertAgent(null, "测试主代理", maxTurns = 3)
			val doneIds = java.util.concurrent.CopyOnWriteArrayList<String>()
			val sub = launch {
				mgr.observe.collect { e -> if (e is AgentEvent.RunDone && e.ok) doneIds.add(e.runId) }
			}
			delay(80) // 确保订阅挂上
			val runs = (1..5).map { mgr.submitPrimary(agent.id, "s-$it", "任务$it") }
			assertEquals(5, runs.size)
			// 5 个 run 全部要完成
			val deadline = System.currentTimeMillis() + 8000
			while (doneIds.size < 5 && System.currentTimeMillis() < deadline) delay(50)
			sub.cancel()
			assertEquals(5, doneIds.size, "排队的 run 也必须全部完成（不丢）")
			assertTrue(peak.get() <= 2, "并发峰值 ${peak.get()} 超过上限 2")
			println("CONCURRENCY_OK peak=${peak.get()} completed=${doneIds.size}")
		} finally {
			db.close(); dir.deleteRecursively()
		}
	}

	@Test
	fun `sub agent depth beyond max is rejected outright`() = runBlocking {
		val (db, dir) = newDb()
		try {
			val mgr = AgentManager(db, turnRunner = runner(1))
			val agent = mgr.upsertAgent(null, "测试")
			// 深度 0→1→2→3 合法；3→4 必须拒
			val ok = mgr.submitSub(agent.id, "s", "p", AgentManager.MAX_DEPTH - 1, "第3层")
			assertEquals(RunStatus.QUEUED, ok.status)
			val rejected = mgr.submitSub(agent.id, "s", "p", AgentManager.MAX_DEPTH, "第4层")
			assertEquals(RunStatus.ERROR, rejected.status)
			assertTrue(rejected.error!!.contains("超过最大深度"), rejected.error!!)
			assertEquals(1, rejected.budget.maxTurns, "被拒的 run 预算收敛为 1")
		} finally {
			db.close(); dir.deleteRecursively()
		}
	}

	@Test
	fun `abortAgent stops running and queued runs`() = runBlocking {
		val (db, dir) = newDb()
		try {
			val mgr = AgentManager(db, concurrency = 1, turnRunner = runner(2000))
			val agent = mgr.upsertAgent(null, "测试")
			val r1 = mgr.submitPrimary(agent.id, "s1", "长任务1")
			val r2 = mgr.submitPrimary(agent.id, "s2", "长任务2")
			delay(120) // r1 跑起来、r2 排队
			assertEquals(RunStatus.RUNNING, mgr.getRun(r1.id)!!.status)
			assertEquals(RunStatus.QUEUED, mgr.getRun(r2.id)!!.status)
			val n = mgr.abortAgent(agent.id)
			assertEquals(2, n, "两个 run 都应被停")
			assertEquals(RunStatus.ERROR, mgr.getRun(r1.id)!!.status)
			assertEquals("已停止", mgr.getRun(r1.id)!!.error)
			assertEquals(RunStatus.ERROR, mgr.getRun(r2.id)!!.status)
			assertEquals(0, mgr.queueDepth(), "排队中的也要移出队列")
		} finally {
			db.close(); dir.deleteRecursively()
		}
	}

	@Test
	fun `bus messages persist and unread counts work`() = runBlocking {
		val (db, dir) = newDb()
		try {
			val mgr = AgentManager(db, turnRunner = runner(1))
			mgr.post("plan_master", "research", "帮我查一下", BusKind.STEER, "s1")
			mgr.post("plan_master", "research", "补充：只看最近一周")
			val inbox = mgr.inbox("research")
			assertEquals(2, inbox.size)
			assertEquals(BusKind.STEER, inbox[0].kind, "kind 要能往返（不是全变 NOTE）")
			assertEquals(2, db.agentMessages().unreadCount("research"))
			val marked = mgr.markRead("research")
			assertEquals(2, marked)
			assertEquals(0, db.agentMessages().unreadCount("research"))
		} finally {
			db.close(); dir.deleteRecursively()
		}
	}

	@Test
	fun `usage ledger and session status track runs`() = runBlocking {
		val (db, dir) = newDb()
		try {
			val mgr = AgentManager(db, turnRunner = runner(50))
			val agent = mgr.upsertAgent(null, "测试")
			mgr.ensureSession("sess-1", "会话一", agent.id)
			mgr.recordUsage(agent.id, "sess-1", 120, 40, 0.5)
			assertEquals(120, db.usage().tokensInOf("sess-1"))
			assertEquals(40, db.usage().tokensOutOf("sess-1"))

			val run = mgr.submitPrimary(agent.id, "sess-1", "跑一下")
			// 等它完成
			val deadline = System.currentTimeMillis() + 5000
			while (mgr.getRun(run.id)?.status != RunStatus.DONE && System.currentTimeMillis() < deadline) delay(30)
			val finalRun = mgr.getRun(run.id)
			assertNotNull(finalRun)
			assertEquals(RunStatus.DONE, finalRun!!.status)
			assertEquals("done:跑一下", finalRun.result)
			assertEquals("idle", db.sessions().byId("sess-1")!!.status, "跑完会话应回到 idle")
		} finally {
			db.close(); dir.deleteRecursively()
		}
	}

	@Test
	fun `unknown agent fails the run instead of hanging`() = runBlocking {
		val (db, dir) = newDb()
		try {
			val mgr = AgentManager(db, turnRunner = runner(1))
			val run = mgr.submitPrimary("不存在的代理", "s", "x")
			val deadline = System.currentTimeMillis() + 3000
			while (mgr.getRun(run.id)?.status == RunStatus.RUNNING || mgr.getRun(run.id)?.status == RunStatus.QUEUED) {
				if (System.currentTimeMillis() > deadline) break
				delay(30)
			}
			val r = mgr.getRun(run.id)!!
			assertEquals(RunStatus.ERROR, r.status, "未知 agent 必须失败而不是挂住")
			assertTrue(r.error!!.contains("未知 agent"), r.error!!)
		} finally {
			db.close(); dir.deleteRecursively()
		}
	}
}
