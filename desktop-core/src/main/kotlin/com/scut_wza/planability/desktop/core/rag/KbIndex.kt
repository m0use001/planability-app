package io.github.m0use001.planability.desktop.core.rag

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * 语义路的数据骨架（P5）：笔记记录 → 增量向量索引（文件）→ 余弦召回 + 融合纯函数。
 * 语义全部对齐手机端 `NoteVectors`（batch 限流 / mtime 增量 / 余弦地板 0.25 / 模型隔离）。
 */
data class NoteRec(val id: String, val title: String, val body: String, val stamp: Long) {
	/** 向量化文本 = 标题拼正文前 1200 字（手机 embedText 同款：bge 没有标题列）。 */
	fun embedText(): String {
		val b = body.take(1200)
		return if (title.isBlank()) b else title + "\n" + b
	}

	companion object {
		/**
		 * JSONObject→NoteRec 统一口径（pc-b 提到数据类上单源）：
		 * 增量判据 updatedAt 优先；缺省/≤0 退内容哈希（换了字就算改过，不靠时间也正确）。
		 * kb_ask 召回与设置页 statusNote 同用此函数——两处各写一份早晚漂移。
		 * 门：NoteRecOfTest（desktop-core rag）。
		 */
		fun of(n: org.json.JSONObject): NoteRec = NoteRec(
			id = n.optString("id"),
			title = n.optString("title"),
			body = n.optString("body"),
			stamp = n.optLong("updatedAt", 0L).takeIf { it > 0 }
				?: (n.optString("title") + n.optString("body")).hashCode().toLong(),
		)
	}
}

/**
 * 一条笔记一个向量的文件索引（换模型=换文件，天然隔离；手机用 Room 行级 modelId 同语义）。
 * 格式：magic "KBV1" + dim + count + [idLen, id, stamp, vec...]。整读整写——个人库量级
 * （按 10× 设计：1 万条 ×512 维 ≈ 20MB）一次重写毫秒级，不做花哨的随机更新。
 */
class VectorIndex(val dir: File, val modelId: String, val dim: Int) {

	data class Entry(val stamp: Long, val vec: FloatArray)

	private val file: File get() = File(dir, "vectors.idx")
	private val rows = LinkedHashMap<String, Entry>()
	private var loaded = false

	fun load() {
		if (loaded) return
		loaded = true
		runCatching {
			DataInputStream(FileInputStream(file)).use { d ->
				val magic = ByteArray(4); d.readFully(magic)
				if (String(magic, Charsets.US_ASCII) != MAGIC || d.readInt() != dim) {
					file.delete(); return@use      // 模型/维度不符 = 作废重算，绝不混用（手机同款铁律）
				}
				val n = d.readInt()
				repeat(n) {
					val id = ByteArray(d.readUnsignedShort()); d.readFully(id)
					val stamp = d.readLong()
					val vec = ByteArray(dim * 4); d.readFully(vec)
					rows[String(id, Charsets.UTF_8)] = Entry(stamp, OnnxEmbedder.fromBytes(vec))
				}
			}
		}
	}

	fun entry(noteId: String): Entry? { load(); return rows[noteId] }
	fun size(): Int { load(); return rows.size }
	fun all(): List<Pair<String, FloatArray>> { load(); return rows.map { it.key to it.value.vec } }

	/** 索引一批（调用方已按 batchLimit 截断）；返回写入条数。孤儿（删掉的笔记）顺手清。 */
	fun sync(notes: List<NoteRec>, embedder: Embedder, batchLimit: Int): Int {
		load()
		val ids = notes.map { it.id }.toSet()
		rows.keys.filter { it !in ids }.forEach { rows.remove(it) }
		var done = 0
		for (n in notes) {
			if (done >= batchLimit) break
			val cur = rows[n.id]
			if (cur != null && cur.stamp == n.stamp) continue        // 没改过不重算（手机 mtime 同款）
			val v = embedder.embed(n.embedText()) ?: continue        // 单条失败跳过，不拦整批
			rows[n.id] = Entry(n.stamp, v)
			done++
		}
		persist()
		return done
	}

	private fun persist() {
		dir.mkdirs()
		DataOutputStream(FileOutputStream(file)).use { d ->
			d.write(MAGIC.toByteArray(Charsets.US_ASCII))
			d.writeInt(dim)
			d.writeInt(rows.size)
			rows.forEach { (id, e) ->
				val ib = id.toByteArray(Charsets.UTF_8)
				d.writeShort(ib.size)
				d.write(ib)
				d.writeLong(e.stamp)
				d.write(OnnxEmbedder.toBytes(e.vec))
			}
		}
	}

	companion object {
		const val MAGIC = "KBV1"
	}
}

/**
 * kb_ask 语义路的门面。embedder 走工厂注入（单测喂假向量，零依赖跑融合正确性）；
 * 真机上 = [OnnxEmbedder]。**没下载/关闭时 search 返回空、状态如实报**——降级路径与手机端一致：
 * 上层退回词面，绝不静默把「没搜到」说成「库里没有」。
 */
class SemanticKb(
	private val models: ModelStore,
	private val embedderFactory: (EmbeddingModel, ModelStore) -> Embedder =
		{ m, ms -> OnnxEmbedder(m, ms.modelFile(m), ms.localFiles(m)) },
	private val batchLimit: Int = 24,
) {

	@Volatile private var cachedModel: EmbeddingModel? = null
	@Volatile private var cachedEmbedder: Embedder? = null
	private val indexes = HashMap<String, VectorIndex>()

	fun activeModel(): EmbeddingModel? = models.selected()?.takeIf { models.isReady(it) }

	/** 诚实状态行（拼进 kb_ask 头，用户/模型一眼知道语义路到底在不在）。 */
	fun statusNote(notes: List<NoteRec>): String {
		val sel = models.selected() ?: return "语义路未启用（kb.model 未设置）"
		val m = activeModel() ?: return "语义路已开启（$sel.id）但模型未下载——本次按词面召回"
		val idx = indexFor(m)
		val done = notes.count { idx.entry(it.id) != null }
		return "语义路开(${m.id}，已索引 $done/${notes.size})"
	}

	/** 增量补索引（一次最多 batchLimit 条，手机限流同语义）；未启用返回 0。 */
	fun ensureIndexed(notes: List<NoteRec>): Int {
		val m = activeModel() ?: return 0
		val emb = embedderFor(m) ?: return 0
		return indexFor(m).sync(notes, emb, batchLimit)
	}

	/** 直接给一段文本算向量（真模型 E2E 门用）；未启用/失败 null。 */
	fun embedNow(text: String): FloatArray? {
		val m = activeModel() ?: return null
		return embedderFor(m)?.embed(text)
	}

	/** 向量召回：noteId -> 余弦（地板 0.25，手机同款），未启用=空。 */
	fun search(query: String, notes: List<NoteRec>, topK: Int = 12): List<Pair<String, Float>> {
		val m = activeModel() ?: return emptyList()
		val emb = embedderFor(m) ?: return emptyList()
		// 查询侧才带官方前缀（bge-en / Qwen3 instruction）；文档侧索引不带（手机 isQuery 同语义）
		val q = emb.embed(if (m.queryPrefix.isEmpty()) query else m.queryPrefix + query) ?: return emptyList()
		ensureIndexed(notes)
		val live = notes.map { it.id }.toSet()
		return indexFor(m).all()
			.filter { it.first in live }
			.map { it.first to OnnxEmbedder.cosine(q, it.second) }
			.filter { it.second > 0.25f }
			.sortedByDescending { it.second }
			.take(topK)
	}

	private fun indexFor(m: EmbeddingModel): VectorIndex =
		indexes.getOrPut(m.id) { VectorIndex(models.dir(m), m.id, m.dim) }

	private fun embedderFor(m: EmbeddingModel): Embedder? = synchronized(this) {
		if (cachedModel?.id != m.id) {
			(cachedEmbedder as? OnnxEmbedder)?.close()
			cachedEmbedder = runCatching { embedderFactory(m, models) }.getOrNull()
			cachedModel = m
		}
		cachedEmbedder
	}

	fun close() { (cachedEmbedder as? OnnxEmbedder)?.close(); cachedEmbedder = null; cachedModel = null }
}

/**
 * 词法路 × 语义路 的 RRF 二次融合（手机端 `NoteSearch.fuseVector` 同数学：k=60、语义权 0.45）。
 * 纯函数、单测直打：语义路空 = 原样返回词法序（没下载不折腾）；两路都有的条目分数叠加。
 */
object RagFuse {
	fun fuseVector(
		base: List<String>,
		vector: List<String>,
		k: Int = 60,
		vectorWeight: Double = 0.45,
	): List<String> {
		if (vector.isEmpty()) return base
		if (base.isEmpty()) return vector
		val score = HashMap<String, Double>()
		base.forEachIndexed { i, id -> score.merge(id, (1 - vectorWeight) / (k + i + 1), Double::plus) }
		vector.forEachIndexed { i, id -> score.merge(id, vectorWeight / (k + i + 1), Double::plus) }
		return score.entries.sortedByDescending { it.value }.map { it.key }
	}
}
