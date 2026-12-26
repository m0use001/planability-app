package io.github.m0use001.planability.desktop.core.store

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.withLock

/**
 * JSON entity store（桌面 Kotlin 版，语义逐条对齐 `desktop/src/main/store/store.ts` + `jsonfile.ts`）。
 *
 * **直读现有 `%APPDATA%\planability-desktop\data\`，零迁移**（rewrite-plan §2 硬约束 3）。
 * 数据同源 ⇒ 双向 dump 互通，无需同步。
 *
 * 从 Electron 版逐条搬来的**数据安全语义**（这些不是实现细节，是事故换来的铁律）：
 * 1. 读失败分级：ENOENT =「第一次运行」回退空列表；**解析错误 = 文件被隔离**
 *    （rename 到 `<name>.corrupt-<ts>`，原字节保住），绝不静默当空——静默空 + 下次写 =
 *    用户数据无痕消失；不可读（权限/IO）直接抛。
 * 2. 写 = tmp + rename 原子替换，崩溃留下的是上一个完整文件。
 * 3. audit jsonl 只 append，不读改写（并发工具调用不互吞行）。
 * 4. mergeDump：id 优先 → 唯一自然键兜底 → updatedAt 新者胜；**赢家保留本地 id**
 *    （跨端身份不互写）；自然键命中多条 = 歧义不配对，宁可插入重复也不错误合并；
 *    incoming 活着要清掉本地墓碑（"newer wins" 对 deletedAt 同样生效）。
 */
class JsonStore(dataDir: File) {

	companion object {
		/** dump 顶层集合清单真源 = shared 的 DumpContract（11 集合，机器可读，手写清单曾丢过 assistants）。 */
		val COLLECTIONS: List<String> = io.github.m0use001.planability.shared.DumpContract.COLLECTION_FIELDS.keys.toList()

		const val SCHEMA_VERSION = 3

		private val rng = java.security.SecureRandom()

		fun newId(): String =
			"e_${java.lang.Long.toString(System.currentTimeMillis(), 36)}_" +
				// 非加密用途（对齐 Electron e_<base36>_<rand> id 格式），但 SecureRandom 零成本
				java.lang.Long.toString(Math.abs(rng.nextLong()), 36).take(6)
	}

	private val base: File = dataDir

	/**
	 * 单一互斥锁：本类的全部读写（load/save/kv/audit）都在锁内完成。
	 * **调用方不需要再包 mutex**——工具执行器/UI 可以放心从协程/多线程调用。
	 * （Room 侧由 Room 自己的锁管，与本锁无关。）
	 */
	private val lock = java.util.concurrent.locks.ReentrantLock()
	private val cache = HashMap<String, List<JSONObject>>()
	private val kvCache = LinkedHashMap<String, String>()
	private var kvLoaded = false

	data class ReadResult<T>(val value: T, val error: String?, val quarantinedTo: String?)

	// ---------- 读 ----------

	@Suppress("UNCHECKED_CAST")
	fun load(name: String): List<JSONObject> = lock.withLock {
		cache[name]?.let { return@withLock it }
		base.mkdirs()
		val file = file(name)
		val raw: String = try {
			file.readText(Charsets.UTF_8)
		} catch (e: java.io.FileNotFoundException) {
			cache[name] = emptyList()
			return@withLock emptyList()
		} catch (e: java.io.IOException) {
			// 不可读不掩盖：对读不到的集合做写 = 丢数据的前奏
			throw e
		}
		try {
			val list = JSONArray(raw).let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) } }
			cache[name] = list
			list
		} catch (e: org.json.JSONException) {
			// 解析错误 ≠ 空集合：先把损坏文件移开（原字节保住），再回空并带错误
			val moved = File("${file.absolutePath}.corrupt-${stamp()}")
			if (!file.renameTo(moved)) {
				throw IllegalStateException("无法解析 ${file.absolutePath}，且无法把损坏文件移开：$e")
			}
			System.err.println("[JsonStore] ${file.name} 无法解析，已移到 ${moved.name}：${e.message}")
			cache[name] = emptyList()
			emptyList()
		}
	}

	/**
	 * 深拷贝快照（给撤销用）。**必须在写之前调用**：
	 * load() 返回 cache 共享引用，softDelete 会原地给 JSONObject 打 deletedAt 墓碑，
	 * 写完再拷贝就已经污染了。undo 回滚路径也用它。
	 */
	fun snapshot(name: String): List<JSONObject> = lock.withLock {
		load(name).map { JSONObject(it.toString()) }
	}

	/** 活记录（未打删除墓碑）。 */
	fun live(name: String): List<JSONObject> =
		load(name).filter { !it.has("deletedAt") || it.isNull("deletedAt") }

	// ---------- 写 ----------

	fun upsert(name: String, item: JSONObject): JSONObject = lock.withLock {
		val list = load(name).toMutableList()
		val now = now()
		val record = JSONObject(item.toString())
		if (!record.optString("id").isNotBlank()) record.put("id", newId())
		if (!record.has("createdAt") || record.isNull("createdAt")) record.put("createdAt", now)
		record.put("updatedAt", now)
		val idx = list.indexOfFirst { it.optString("id") == record.getString("id") }
		if (idx >= 0) list[idx] = record else list.add(record)
		save(name, list)
		emit(StoreChange(name, StoreChange.Kind.UPSERT, record.getString("id")))
		record
	}

	fun softDelete(name: String, id: String): Boolean = lock.withLock {
		val list = load(name).toMutableList()
		val idx = list.indexOfFirst { it.optString("id") == id }
		if (idx < 0) return@withLock false
		val row = list[idx]
		row.put("deletedAt", now()).put("updatedAt", now())
		save(name, list)
		emit(StoreChange(name, StoreChange.Kind.DELETE, id))
		true
	}

	/** 整集合替换（undo 恢复路径）。 */
	fun replace(name: String, items: List<JSONObject>) = lock.withLock {
		save(name, items)
		emit(StoreChange(name, StoreChange.Kind.REPLACE, null))
	}

	/**
	 * 从回收站恢复（清墓碑）。与 [softDelete] 对称——手机 Graph.plan.restoreXxx 同语义。
	 * 只清 deletedAt，createdAt 等原字段一律不动。
	 */
	fun restore(name: String, id: String): Boolean = lock.withLock {
		val list = load(name).toMutableList()
		val idx = list.indexOfFirst { it.optString("id") == id }
		if (idx < 0) return@withLock false
		val row = list[idx]
		if (!row.has("deletedAt") || row.isNull("deletedAt")) return@withLock false
		row.remove("deletedAt")
		row.put("updatedAt", now())
		save(name, list)
		emit(StoreChange(name, StoreChange.Kind.UPSERT, id))
		true
	}

	/** 彻底删除（回收站里那颗垃圾桶）：整行移除，不可恢复。 */
	fun purge(name: String, id: String): Boolean = lock.withLock {
		val list = load(name).toMutableList()
		val idx = list.indexOfFirst { it.optString("id") == id }
		if (idx < 0) return@withLock false
		list.removeAt(idx)
		save(name, list)
		emit(StoreChange(name, StoreChange.Kind.DELETE, id))
		true
	}

	/** 清空回收站：移除该集合里所有带 deletedAt 墓碑的行。返回移除条数。 */
	fun emptyTrash(name: String): Int = lock.withLock {
		val list = load(name)
		val kept = list.filter { !it.has("deletedAt") || it.isNull("deletedAt") }
		val removed = list.size - kept.size
		if (removed > 0) {
			save(name, kept)
			emit(StoreChange(name, StoreChange.Kind.REPLACE, null))
		}
		removed
	}

	private fun save(name: String, list: List<JSONObject>) {
		base.mkdirs()
		val arr = JSONArray()
		list.forEach { arr.put(it) }
		val payload = arr.toString(2)
		val file = file(name)
		val tmp = File("${file.absolutePath}.tmp")
		tmp.writeText(payload, Charsets.UTF_8)
		if (!tmp.renameTo(file)) {
			// Windows 上 renameTo 对已存在目标可能失败 → 先删目标再试（仍比"直接覆写"安全：
			// 删除与重命名之间窗口极小，且 tmp 写入已完整落盘）
			file.delete()
			if (!tmp.renameTo(file)) throw IllegalStateException("无法原子替换 ${file.absolutePath}")
		}
		cache[name] = list
	}

	// ---------- KV ----------

	fun kvGet(key: String): String? {
		loadKv()
		return kvCache[key]
	}

	fun kvPut(key: String, value: String) {
		loadKv()
		kvCache[key] = value
		base.mkdirs()
		writeAtomic(file("kv"), JSONObject(kvCache).toString(2))
		// 热生效口：设置页写 kv 后订阅方（能力开关/装配）即时反映；id = kv 键名
		emit(StoreChange("kv", StoreChange.Kind.KV, key))
	}

	private fun loadKv() {
		if (kvLoaded) return
		val f = file("kv")
		try {
			val obj = JSONObject(f.readText(Charsets.UTF_8))
			obj.keys().forEach { k -> kvCache[k] = obj.getString(k) }
		} catch (_: java.io.FileNotFoundException) {
			// 第一次运行，空
		} catch (e: org.json.JSONException) {
			val moved = File("${f.absolutePath}.corrupt-${stamp()}")
			if (!f.renameTo(moved)) throw IllegalStateException("无法解析 kv.json 且无法移开：$e")
			System.err.println("[JsonStore] kv.json 无法解析，已移到 ${moved.name}")
		}
		kvLoaded = true
	}

	// ---------- audit（append-only jsonl） ----------

	fun audit(tool: String, input: String, ok: Boolean, ms: Long) {
		base.mkdirs()
		val line = JSONObject()
			.put("tool", tool).put("input", JSONObject(input))
			.put("ok", ok).put("ms", ms).put("at", now())
		// jsonl 不走 file()（那是集合用，会拼 ".json"）——append-only，与 Electron audit 同名同位
		File(base, "tools_audit.jsonl").appendText(line.toString() + "\n", Charsets.UTF_8)
	}

	// ---------- dump 同步 ----------

	fun exportDump(): JSONObject {
		val entity = JSONObject()
		COLLECTIONS.forEach { n ->
			val arr = JSONArray()
			load(n).forEach { arr.put(it) }
			entity.put(n, arr)
		}
		loadKv()
		return JSONObject()
			.put("schemaVersion", SCHEMA_VERSION)
			.put("exportedAt", now())
			.put("entity", entity)
			.put("kv", JSONObject(kvCache))
	}

	/** 逐记录合并：id 优先 → 唯一自然键兜底 → updatedAt 新者胜。返回合并条数。 */
	fun mergeDump(dump: JSONObject): Int {
		val v = dump.optInt("schemaVersion", -1)
		require(v == 1 || v == 2 || v == 3) { "未知备份版本 $v（当前支持 1/2/3）" }
		var merged = 0
		val entity = dump.optJSONObject("entity") ?: JSONObject()
		for (n in entity.keys()) {
			val incomingArr = entity.optJSONArray(n) ?: continue
			val mine = load(n).toMutableList()
			// 自然键 → 同键本地记录桶；唯一才是可用配对，多条 = 歧义（重复胜过错误合并）
			val naturalIndex = HashMap<String, MutableList<JSONObject>>()
			for (e in mine) {
				val key = naturalKey(n, e)
				if (key != null) naturalIndex.getOrPut(key) { mutableListOf() }.add(e)
			}
				val byId = mine.associateBy { it.optString("id") }.toMutableMap()
				for (i in 0 until incomingArr.length()) {
					val incoming = incomingArr.getJSONObject(i)
					var local = byId[incoming.optString("id")]
					var pairedKey: String? = null
					if (local == null) {
						val key = naturalKey(n, incoming)
						if (key != null) {
							val bucket = naturalIndex[key]
							if (bucket?.size == 1) {
								local = bucket[0]
								pairedKey = key
							}
						}
					}
					if (local != null) {
						if (incoming.optLong("updatedAt", 0) > local.optLong("updatedAt", 0)) {
							// 赢家保留本地 id（不重写本地身份，下一轮 export/import 才幂等）
							val fields = JSONObject(incoming.toString())
							fields.remove("id")
							fields.keys().forEach { k ->
								if (fields.isNull(k)) local!!.remove(k) else local!!.put(k, fields.get(k))
							}
							// "newer wins" 对 deletedAt 也生效：incoming 活着就清本地墓碑
							if (!fields.has("deletedAt")) local!!.remove("deletedAt")
						}
						// 一条本地记录最多配一条 incoming（2026-12-21：配对后出桶——否则
						// 手机 dump 里合法的同自然键记录（连堂课/重复录入）会连续配同一条本地
						// 被吞掉，35→29 实测；Electron store.ts 同 bug，冻结不改，复活时同步）
						if (pairedKey != null) naturalIndex[pairedKey]?.remove(local)
						merged++
					} else {
						mine.add(incoming)
						byId[incoming.optString("id")] = incoming
						// insert 不进自然键桶：桶只索引「原本地」记录，incoming 之间永不互配
						//（否则同一轮 dump 内的合法重复记录第一条 insert 后就被第二条配对吞掉）
						merged++
					}
				}
			save(n, mine)
		}
		if (dump.has("kv")) {
			val kv = dump.getJSONObject("kv")
			kv.keys().forEach { k -> kvPut(k, kv.getString(k)); merged++ }
		}
		return merged
	}

	/**
	 * 自然键（v2 兜底身份）——**逐分支照抄** `desktop/src/main/store/store.ts` 的 naturalKey。
	 * 两端语义必须一致（手机镜像在 data/PhoneDump.kt，phone-a 归属）。
	 */
	fun naturalKey(name: String, e: JSONObject): String? {
		fun trim(v: String): String = v.trim()
		fun s(k: String): String = if (e.has(k) && !e.isNull(k)) trim(e.optString(k)) else ""
		return when (name) {
			"schedules" -> {
				val day = s("date").ifBlank { s("startIso").take(10) }
				"${s("title")}|$day|${s("startIso").drop(11).take(5)}"
			}
			"todos" -> "${s("title")}|${s("date")}|${s("time")}"
			"notes" -> {
				val title = s("title")
				val body = if (e.has("body") && !e.isNull("body")) e.optString("body") else ""
				if (title.isBlank() && body.isBlank()) null
				else "$title|${body.take(200)}"
			}
			"notebooks" -> s("name").ifBlank { null }
			"projects" -> s("name").ifBlank { null }
			"memories" -> s("name").ifBlank { null }
			"assistants" -> s("key").ifBlank { null }
			"memory_scenes" -> s("name").ifBlank { null }
			"memory_persona" -> "persona" // 单行资产：常量自然键保证永远只有一份画像
			"memory_evidence" -> {
				val mem = s("memory")
				if (mem.isBlank()) null else "$mem#${e.optString("messageId")}"
			}
			"plans" -> {
				val uid = s("uid").ifBlank { s("id") }
				if (uid.isBlank()) null else "plan:$uid"
			}
			else -> null
		}
	}

	/** 审计文件路径（测试与诊断用；产品侧不直接写它）。 */
	fun auditPathForTest(): String = File(base, "tools_audit.jsonl").absolutePath

	// ---------- 变更推送 ----------

	private val changes = kotlinx.coroutines.flow.MutableSharedFlow<StoreChange>(extraBufferCapacity = 256)
	val observe: kotlinx.coroutines.flow.Flow<StoreChange> get() = changes
	private fun emit(c: StoreChange) { changes.tryEmit(c) }

	private fun file(name: String) = File(base, "$name.json")

	private fun now(): Long = System.currentTimeMillis()

	private fun stamp(): String =
		java.time.OffsetDateTime.now().toString().replace(":", "-").replace(".", "-")

	private fun writeAtomic(file: File, payload: String) {
		val tmp = File("${file.absolutePath}.tmp")
		tmp.writeText(payload, Charsets.UTF_8)
		if (!tmp.renameTo(file)) {
			file.delete()
			if (!tmp.renameTo(file)) throw IllegalStateException("无法原子替换 ${file.absolutePath}")
		}
	}
}

data class StoreChange(val collection: String, val kind: Kind, val id: String?) {
	/** KV：kvPut 的变更（id=kv 键名），设置页写 kv 后订阅方热生效用（workspace.dir/models.enabled/model.current）。 */
	enum class Kind { UPSERT, DELETE, REPLACE, KV }
}
