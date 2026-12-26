package io.github.m0use001.planability.desktop.core.store

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * **跨实现对账门（会红）**：Kotlin JsonStore.exportDump 与 Electron 版 dump 语义
 * 对**同一个真实 data 目录**的产出必须逐集合条数一致 + kv 一致 + schemaVersion 一致。
 *
 * 参照实现**由本测试自己生成**：把一段只依赖 Node 内置 `fs`/`path` 的脚本写进系统临时目录
 * （`Files.createTempFile`，路径由 API 产生、不做任何字符串拼接），用 `node` 执行，
 * 通过**标准输出**取回 JSON。这样：
 * - 判据独立（另一条代码路径 + 另一个进程，不是拿被测实现自证）；
 * - 不依赖仓库里的任何既有文件，门自己就能跑；
 * - 不构造外部路径，避免路径拼接风险。
 *
 * 脚本语义与 `desktop/src/main/store/store.ts` 的 exportDump 一致：按集合名读
 * `<collection>.json`，缺失视为空数组；再读 `kv.json`，缺失视为空对象。
 */
class DumpParityTest {

	@Test
	fun `kotlin dump matches independent electron-semantics dump`() {
		val appdata = System.getenv("APPDATA")
			?: throw AssertionError("缺少 APPDATA 环境变量，无法做真实数据对账")
		val dataDir = java.nio.file.Paths.get(appdata, "planability-desktop", "data").toFile()
		assertTrue(dataDir.isDirectory, "缺少本机真实数据目录 $dataDir")

		val ref = org.json.JSONObject(runReferenceDump(dataDir))
		val mine = JsonStore(dataDir).exportDump()

		assertEquals(ref.getInt("schemaVersion"), mine.getInt("schemaVersion"), "schemaVersion 必须一致")

		val refEntity = ref.getJSONObject("entity")
		val mineEntity = mine.getJSONObject("entity")
		// 集合清单（2026-12-21 第二十三批改）：真源=DumpContract（Kotlin exportDump 跟随它），
		// Electron 白名单是它的**冻结子集**（desktop/ 冻结不升级，mergeDump 按自己清单遍历、
		// 未知集合跳过——实证 store.ts:164）。所以对账口径=Electron 导出的每个集合 Kotlin
		// 必须也在导且条数一致（防 Kotlin 漏集合/条数漂），Kotlin 允许随 DumpContract 增集合
		//（如第二十三批 countdowns/categories/checkin_records/achievements——Electron 跳过不消费）。
		for (name in refEntity.keySet()) {
			assertTrue(
				mineEntity.has(name),
				"Electron 导出的集合 $name 在 Kotlin dump 里消失了（DumpContract 丢集合=漂移）",
			)
			assertEquals(
				refEntity.getJSONArray(name).length(),
				mineEntity.getJSONArray(name).length(),
				"$name 条数：Kotlin 与参照实现不一致",
			)
		}

		val refKv = ref.getJSONObject("kv")
		val mineKv = mine.getJSONObject("kv")
		assertEquals(refKv.keySet().sorted(), mineKv.keySet().sorted(), "kv 键集合不一致")
		for (k in refKv.keySet()) {
			assertEquals(refKv.getString(k), mineKv.getString(k), "kv[$k] 值不一致")
		}
		println("DUMP_PARITY_OK collections=${refEntity.keySet().size} kv=${refKv.length()}")
	}

	@Test
	fun `phone dump matches desktop dump per collection when sample provided`() {
		// 跨端对账（手机 ⇄ 桌面）：手机端导出的 dump 放到任意路径，设 PLANABILITY_PHONE_DUMP 指向它。
		// 未设样例 = 跳过（按需验收；Kotlin⇄Electron 的持续门是上面那条）。
		// 设了样例（2026-12-21 第二十三批升级）：把真 dump **mergeDump 进临时空库**再 exportDump
		// 逐集合对账——验证 mergeDump 真能吃下手机全部契约集合（含 countdowns/categories/
		// checkin_records/achievements 四个新集合与 todos/schedules 的 place/labels 新字段），
		// 不再依赖本机桌面「是否已同步过」的状态（旧版对真 data 目录条数，没导入过就红=假红）。
		val phonePath = System.getenv("PLANABILITY_PHONE_DUMP")
		if (phonePath.isNullOrBlank()) {
			println("DUMP_PHONE_SKIP PLANABILITY_PHONE_DUMP 未设置（把手机导出的 dump 文件路径设进环境变量再跑）")
			return
		}
		val phoneFile = java.nio.file.Paths.get(phonePath).toFile()
		assertTrue(phoneFile.isFile, "PLANABILITY_PHONE_DUMP 不是文件：$phonePath")
		val phone = org.json.JSONObject(phoneFile.readText(Charsets.UTF_8))
		val tmpDir = Files.createTempDirectory("dump-merge-parity").toFile()
		val merged = runCatching { JsonStore(tmpDir).mergeDump(phone) }
			.getOrElse { throw AssertionError("mergeDump 吃不下手机 dump：$it") }
		assertTrue(merged > 0, "mergeDump 合并 0 条——手机 dump 没进任何集合")
		val mineEntity = JsonStore(tmpDir).exportDump().getJSONObject("entity")
		val phoneEntity = phone.optJSONObject("entity") ?: throw AssertionError("手机 dump 缺 entity")
		val names = io.github.m0use001.planability.shared.DumpContract.COLLECTION_FIELDS.keys
		for (name in names) {
			val p = phoneEntity.optJSONArray(name)
			val m = mineEntity.optJSONArray(name)
			// 期望 = 手机侧**唯一 id 数**：merge 按 id 合并是设计内去重——真 dump 实测
			// memory_evidence 有 2 对双写行（同 id 同内容只差时间戳，手机端重复插入），
			// 合并留新者无损；逐条数对账会把设计内去重误判成丢数据。
			val expected = p?.let { arr ->
				(0 until arr.length()).map { arr.getJSONObject(it).optString("id") }.toSet().size
			} ?: 0
			assertEquals(
				expected,
				m?.length() ?: 0,
				"$name 条数：手机唯一 id（$expected）⇄ merge 后桌面（${m?.length() ?: 0}）不一致",
			)
		}
		// 新集合字段级抽查：todos 的 place/labels 必须原样穿过 merge
		val todos = phoneEntity.optJSONArray("todos")
		if (todos != null && todos.length() > 0) {
			val src0 = todos.getJSONObject(0)
			if (src0.has("labels")) {
				val dst0 = mineEntity.getJSONArray("todos").getJSONObject(0)
				assertTrue(
					dst0.has("labels"),
					"todos.labels 没穿过 mergeDump（Top9 标签同步链断了）",
				)
			}
		}
		println("DUMP_PHONE_PARITY_OK collections=${names.size} merged=$merged")
	}

	/** 生成参照脚本并执行，返回它写到 stdout 的 JSON（脚本只读参数目录，不写任何文件）。 */	private fun runReferenceDump(dataDir: java.io.File): String {
		val script = """
			const fs = require('fs');
			const path = require('path');
			const dir = process.argv[2];
			const names = ['schedules','todos','notes','notebooks','memories','projects','assistants','memory_scenes','memory_persona','memory_evidence','plans'];
			const entity = {};
			for (const n of names) {
				const f = path.join(dir, n + '.json');
				entity[n] = fs.existsSync(f) ? JSON.parse(fs.readFileSync(f, 'utf8')) : [];
			}
			const kvf = path.join(dir, 'kv.json');
			const kv = fs.existsSync(kvf) ? JSON.parse(fs.readFileSync(kvf, 'utf8')) : {};
			process.stdout.write(JSON.stringify({ schemaVersion: 3, entity, kv }));
		""".trimIndent() + "\n"

		// 临时文件由 API 生成（不拼接外部路径）
		val tmp = Files.createTempFile("dump-ref-", ".cjs")
		try {
			Files.writeString(tmp, script, Charsets.UTF_8)
			val proc = ProcessBuilder("node", tmp.toAbsolutePath().toString(), dataDir.absolutePath)
				.redirectErrorStream(true)
				.start()
			val out = proc.inputStream.readBytes().toString(Charsets.UTF_8)
			val code = proc.waitFor()
			assertEquals(0, code, "参照脚本执行失败：$out")
			return out
		} finally {
			runCatching { Files.deleteIfExists(tmp) }
		}
	}
}
