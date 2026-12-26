package io.github.m0use001.planability.desktop.core.store

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import kotlinx.coroutines.launch

/**
 * JsonStore 三类验收（全部会红）：
 *
 * 1. **真实数据对账**：直读本机现有 data\ 目录，11 集合条数与「文件直数」一致
 *    （独立判据，不走 store 逻辑——判据自证是 canary 大忌）；
 * 2. **数据安全语义**（jsonfile.ts 搬来的事故铁律）：坏文件隔离、原子写、audit append-only；
 * 3. **mergeDump 语义**：id 优先/唯一自然键兜底/新者胜/赢家保留本地 id/墓碑随赢家/歧义不配对。
 */
class JsonStoreTest {

	/** 本机真实数据根（环境变量读出后 canonicalize，目录性校验后使用）。 */
	private fun realDataDir(): File {
		val appdata = System.getenv("APPDATA")
			?: throw AssertionError("缺少 APPDATA 环境变量，无法做真实数据对账")
		val dir = java.nio.file.Paths.get(appdata, "planability-desktop", "data").toFile()
		assertTrue(dir.isDirectory, "缺少本机真实数据目录 $dir")
		return dir
	}

	@Test
	fun `reads real data dir - collection counts match direct file count`() {
		val store = JsonStore(realDataDir())
		for (name in JsonStore.COLLECTIONS) {
			val f = File(realDataDir(), "$name.json")
			val storeCount = store.load(name).size
			val directCount = if (f.exists()) JSONArray(f.readText(Charsets.UTF_8)).length() else 0
			assertEquals(directCount, storeCount, "$name 条数：store 与文件直数不一致")
		}
	}

	@Test
	fun `corrupt file is quarantined not silently emptied`() {
		val work = Files.createTempDirectory("jsonstore-quarantine").toFile()
		File(work, "todos.json").writeText("{ this is not an array", Charsets.UTF_8)
		val store = JsonStore(work)
		assertEquals(0, store.load("todos").size)
		val quarantine = work.listFiles(java.io.FileFilter { f -> f.name.startsWith("todos.json.corrupt-") })!!.toList()
		assertEquals(1, quarantine.size, "坏文件必须被隔离成 .corrupt-<ts>")
		assertTrue(quarantine[0].readText(Charsets.UTF_8).contains("not an array"), "隔离文件保留原字节")
		store.upsert("todos", JSONObject().put("title", "新待办"))
		assertTrue(quarantine[0].exists(), "隔离文件不被后续写覆盖")
		work.deleteRecursively()
	}

	@Test
	fun `atomic write leaves no tmp on success`() {
		val work = Files.createTempDirectory("jsonstore-atomic").toFile()
		val store = JsonStore(work)
		store.upsert("notes", JSONObject().put("title", "原子"))
		val leftovers = work.listFiles(java.io.FileFilter { f -> f.name.endsWith(".tmp") })!!.toList()
		assertEquals(0, leftovers.size, "成功写后不应有 .tmp 残留")
		assertEquals(1, store.load("notes").size)
		work.deleteRecursively()
	}

	@Test
	fun `audit appends without rewriting`() {
		val work = Files.createTempDirectory("jsonstore-audit").toFile()
		val store = JsonStore(work)
		store.audit("probe_a", "{}", true, 1)
		store.audit("probe_b", "{}", false, 2)
		val lines = File(work, "tools_audit.jsonl").readLines(Charsets.UTF_8)
		assertEquals(2, lines.size, "append-only：两行都在")
		val second = JSONObject(lines[1])
		assertEquals("probe_b", second.getString("tool"))
		assertEquals(false, second.getBoolean("ok"))
		work.deleteRecursively()
	}

	@Test
	fun `mergeDump - id first - newer wins keeps local id - tombstone follows winner`() {
		val work = Files.createTempDirectory("jsonstore-merge").toFile()
		val store = JsonStore(work)
		// 本地记录直接灌文件（不走 upsert：它按 Electron 语义覆盖 updatedAt=now，会污染新者胜断言）
		File(work, "todos.json").writeText(
			JSONArray().put(
				JSONObject().put("id", "L1").put("title", "旧标题").put("date", "2026-12-09")
					.put("time", "").put("updatedAt", 100).put("createdAt", 100),
			).toString(), Charsets.UTF_8,
		)
		val dump = JSONObject().put(
			"schemaVersion", 3,
		).put(
			"entity", JSONObject().put(
				"todos", JSONArray().put(
					JSONObject().put("id", "P9").put("title", "旧标题").put("date", "2026-12-09")
						.put("time", "").put("updatedAt", 200).put("deletedAt", 300),
				),
			),
		)
		val merged = store.mergeDump(dump)
		assertEquals(1, merged)
		val rows = store.load("todos")
		assertEquals(1, rows.size, "自然键配对成功不应插入重复")
		assertEquals("L1", rows[0].getString("id"), "赢家保留本地 id")
		assertEquals(200, rows[0].getLong("updatedAt"))
		assertTrue(rows[0].has("deletedAt") && rows[0].getLong("deletedAt") == 300L, "赢家的删除状态生效")

		val dump2 = JSONObject().put("schemaVersion", 3).put(
			"entity", JSONObject().put(
				"todos", JSONArray().put(
					JSONObject().put("id", "P9").put("title", "更旧别赢").put("date", "2026-12-09")
						.put("time", "").put("updatedAt", 50),
				),
			),
		)
		store.mergeDump(dump2)
		val rows2 = store.load("todos")
		assertEquals("旧标题", rows2[0].getString("title"), "更旧的 incoming 不覆盖")
		work.deleteRecursively()
	}

	@Test
	fun `mergeDump - ambiguous natural key inserts instead of wrong pairing`() {
		val work = Files.createTempDirectory("jsonstore-ambiguous").toFile()
		val store = JsonStore(work)
		store.upsert("todos", JSONObject().put("id", "A").put("title", "重复").put("date", "d").put("time", "").put("updatedAt", 1))
		store.upsert("todos", JSONObject().put("id", "B").put("title", "重复").put("date", "d").put("time", "").put("updatedAt", 1))
		val dump = JSONObject().put("schemaVersion", 3).put(
			"entity", JSONObject().put(
				"todos", JSONArray().put(
					JSONObject().put("id", "C").put("title", "重复").put("date", "d").put("time", "").put("updatedAt", 999),
				),
			),
		)
		store.mergeDump(dump)
		val rows = store.load("todos")
		assertEquals(3, rows.size, "歧义不配对：宁插重复不错误合并")
		assertEquals("C", rows.last().getString("id"))
		work.deleteRecursively()
	}

	@Test
	fun `mergeDump - rejects unknown schema version`() {
		val store = JsonStore(Files.createTempDirectory("jsonstore-ver").toFile())
		val dump = JSONObject().put("schemaVersion", 99).put("entity", JSONObject())
		assertFailsWith<IllegalArgumentException>("未知版本必须抛") { store.mergeDump(dump) }
	}

	/**
	 * 2026-12-21（真 dump 端到端对账实测 35→29）：同一轮 dump 内的合法同自然键记录
	 * （连堂课/重复录入——手机端 id 不同就是两条）不许被吞。旧实现 insert 后把 incoming
	 * 也推进自然键桶 → 第二条配对第一条被合并。修：桶只索引原本地记录、一条本地最多配一条。
	 */
	@Test
	fun `mergeDump - same natural key records inside one dump are all kept`() {
		val work = Files.createTempDirectory("jsonstore-intradup").toFile()
		val store = JsonStore(work)
		fun sched(id: String, at: Long) = JSONObject()
			.put("id", id).put("title", "身体素质").put("date", "2026-09-14")
			.put("startIso", "2026-09-14T10:00:00").put("createdAt", at).put("updatedAt", at)
		val dump = JSONObject().put("schemaVersion", 3).put(
			"entity", JSONObject().put("schedules", JSONArray().put(sched("189", 1)).put(sched("190", 2))),
		)
		store.mergeDump(dump)
		assertEquals(2, store.live("schedules").size, "dump 内合法重复日程一条都不许吞")
		work.deleteRecursively()
	}

	/** 一条本地记录最多配一条 incoming：配对后出桶，第二条同键 incoming 走 insert。 */
	@Test
	fun `mergeDump - one local record pairs at most one incoming`() {
		val work = Files.createTempDirectory("jsonstore-paironce").toFile()
		val store = JsonStore(work)
		store.upsert(
			"schedules", JSONObject().put("id", "L").put("title", "身体素质")
				.put("date", "2026-09-14").put("startIso", "2026-09-14T10:00:00").put("updatedAt", 1),
		)
		fun incoming(id: String, at: Long) = JSONObject()
			.put("id", id).put("title", "身体素质").put("date", "2026-09-14")
			.put("startIso", "2026-09-14T10:00:00").put("createdAt", at).put("updatedAt", at)
		val dump = JSONObject().put("schemaVersion", 3).put(
			"entity", JSONObject().put("schedules", JSONArray().put(incoming("P", 10)).put(incoming("Q", 20))),
		)
		store.mergeDump(dump)
		val rows = store.live("schedules")
		// P 配对本地 L（合并，保留 L 的 id）、Q 桶已空 → insert
		assertEquals(2, rows.size, "本地1+手机2 同键：1 并 1 插，总 2")
		assertEquals(setOf("L", "Q"), rows.map { it.optString("id") }.toSet())
		work.deleteRecursively()
	}

	@Test
	fun `observe emits upsert and delete events`() {
		val work = Files.createTempDirectory("jsonstore-observe").toFile()
		val store = JsonStore(work)
		val got = java.util.concurrent.CopyOnWriteArrayList<StoreChange>()
		val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
			store.observe.collect { got.add(it) }
		}
		Thread.sleep(120) // 让订阅先挂上（SharedFlow 无 replay）
		val row = store.upsert("notes", JSONObject().put("title", "事件"))
		val id = row.getString("id")
		store.softDelete("notes", id)
		Thread.sleep(250)
		job.cancel()
		work.deleteRecursively()
		assertTrue(got.any { it.kind == StoreChange.Kind.UPSERT && it.collection == "notes" && it.id == id }, "upsert 事件必须到达：$got")
		assertTrue(got.any { it.kind == StoreChange.Kind.DELETE && it.collection == "notes" && it.id == id }, "delete 事件必须到达：$got")
	}

	@Test
	fun `kvPut emits KV change with key as id`() {
		// 热生效口（pc-a P4）：设置页写 kv 后订阅方即时反映；id = kv 键名。
		val work = Files.createTempDirectory("jsonstore-kvevent").toFile()
		val store = JsonStore(work)
		val got = java.util.concurrent.CopyOnWriteArrayList<StoreChange>()
		val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
			store.observe.collect { got.add(it) }
		}
		Thread.sleep(120)
		store.kvPut("workspace.dir", "D:/ws")
		Thread.sleep(250)
		job.cancel()
		work.deleteRecursively()
		assertTrue(
			got.any { it.kind == StoreChange.Kind.KV && it.collection == "kv" && it.id == "workspace.dir" },
			"kvPut 必须发 KV 事件（否则设置页热生效没有信号源）：$got",
		)
	}

	/**
	 * 回收站读写面（第十批）：桌面删除确认文案一直承诺「可在回收站恢复」，
	 * 此前 JsonStore 只有 softDelete——restore/purge/emptyTrash 是那次承诺欠下的实现。
	 * 语义与手机 Graph.plan.restoreXxx / purgeXxx / emptyXxxTrash 对齐。
	 */
	@Test
	fun `trash restore purge and empty follow phone semantics`() {
		val work = Files.createTempDirectory("jsonstore-trash").toFile()
		val store = JsonStore(work)

		val a = store.upsert("notes", JSONObject().put("title", "甲"))
		val b = store.upsert("notes", JSONObject().put("title", "乙"))
		val c = store.upsert("notes", JSONObject().put("title", "丙"))
		assertEquals(3, store.live("notes").size, "起始三条活记录")

		// 软删两条：活记录只剩一条，load 仍能读到（回收站要显示它们）
		store.softDelete("notes", a.optString("id"))
		store.softDelete("notes", b.optString("id"))
		assertEquals(1, store.live("notes").size, "软删后活记录只剩一条")
		assertEquals(3, store.load("notes").size, "load 必须含墓碑行（否则回收站显示不出东西）")

		// 恢复：清墓碑、回到活记录
		assertTrue(store.restore("notes", a.optString("id")), "restore 必须返回成功")
		val restored = store.load("notes").first { it.optString("id") == a.optString("id") }
		assertTrue(!restored.has("deletedAt") || restored.isNull("deletedAt"), "restore 必须清掉 deletedAt")
		assertEquals(2, store.live("notes").size, "恢复后活记录回到两条")
		// 恢复一条已活着的行 = 幂等 no-op，不许报成功
		assertTrue(!store.restore("notes", a.optString("id")), "对活着的行 restore 必须返回 false")

		// 彻底删除：整行移除，load 里也没有了
		assertTrue(store.purge("notes", b.optString("id")), "purge 必须返回成功")
		assertEquals(2, store.load("notes").size, "purge 后整行消失")
		assertTrue(store.load("notes").none { it.optString("id") == b.optString("id") }, "purge 后不该再读到该 id")

		// 清空回收站：只移除带墓碑的行，活记录原样保留
		store.softDelete("notes", c.optString("id"))
		assertEquals(1, store.emptyTrash("notes"), "emptyTrash 必须返回移除条数")
		assertEquals(1, store.load("notes").size, "清空后只剩活记录")
		assertEquals(1, store.live("notes").size, "活记录不受清空影响")
		assertEquals(0, store.emptyTrash("notes"), "空回收站再清必须返回 0")

		// 操作不存在的 id = false，不许抛
		assertTrue(!store.softDelete("notes", "no-such-id"), "软删不存在的 id 应返回 false")
		assertTrue(!store.restore("notes", "no-such-id"), "恢复不存在的 id 应返回 false")
		assertTrue(!store.purge("notes", "no-such-id"), "彻底删除不存在的 id 应返回 false")

		work.deleteRecursively()
	}
}
