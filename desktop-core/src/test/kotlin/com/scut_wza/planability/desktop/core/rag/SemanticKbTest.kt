package io.github.m0use001.planability.desktop.core.rag

import io.github.m0use001.planability.desktop.core.store.JsonStore
import io.github.m0use001.planability.desktop.core.tools.ApprovalPolicy
import io.github.m0use001.planability.desktop.core.tools.Batch14Tools
import io.github.m0use001.planability.desktop.core.tools.ToolExecutor
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * P5 语义路门（会红）：
 * 1. **WordPiece**：CJK 逐字（手机头号翻车点）、标点断开、UNK 整词退让、CLS/SEP 截断、读残词表抛；
 * 2. **fuseVector 数学**：与手机 NoteSearch 同（空路原样 / 叠加序 / 地板）；
 * 3. **VectorIndex**：round-trip、mtime 不重算、孤儿清、维度不符作废；
 * 4. **kb_ask 端到端（假 embedder）**：零词面重叠的语义命中必须进证据包且标「语义命中」，
 *    词面命中不被淹（RRF 语义权 0.45 的设计意图）；未下载=纯词面 + 状态如实标注，不假绿。
 */
class SemanticKbTest {

	private val vocab = buildList {
		add("[PAD]"); add("[UNK]"); add("[CLS]"); add("[SEP]")
		add("和"); add("政"); add("治"); add("hello"); add("world"); add("##ing")
		repeat(1200) { add("tok$it") }
	}
	private fun tok() = BertWordPiece(vocab)

	@Test
	fun `wordpiece splits cjk per char and keeps cls sep`() {
		val t = tok()
		val pieces = t.tokens("政治he##ing ok")
		// CJK 逐字：政、治必须单独成 token（整句中文连在一起 = 全 UNK 的老事故）
		assertTrue("政" in pieces && "治" in pieces, pieces.toString())
		// 未知长词整词退 UNK；已知 ## 续接
		assertEquals(listOf("[UNK]"), t.tokens("xyzzyqwerty"))
		val ids = t.encode("政治", maxLen = 4)
		assertEquals(t.clsId, ids.first().toInt())
		assertEquals(t.sepId, ids.last().toInt())
		assertTrue(ids.size <= 4, "必须截断到 maxLen：${ids.toList()}")
	}

	@Test
	fun `wordpiece rejects truncated vocab`() {
		assertFailsWith<IllegalArgumentException> { BertWordPiece(listOf("[PAD]", "[UNK]")) }
	}

	@Test
	fun `fusevector matches phone math`() {
		// 语义路空 = 原样（手机 fuseVector 同分支）
		assertEquals(listOf("a", "b"), RagFuse.fuseVector(listOf("a", "b"), emptyList()))
		// 词面第一 vs 语义第一 的 RRF 真实数学：0.55/61(lex) > 0.55/62(other) > 0.45/61(sem)
		// —— 语义路权重 0.45 < 词面榜首权重 0.55，「词面能排到第二的」不被纯语义榜首挤掉（设计意图）
		val fused = RagFuse.fuseVector(listOf("lex", "other"), listOf("sem"))
		assertEquals(listOf("lex", "other", "sem"), fused)
		// 两路都命中 → 分数叠加：x=0.55/61+0.45/62 > y=0.55/62+0.45/61
		val both = RagFuse.fuseVector(listOf("x", "y"), listOf("y", "x"))
		assertEquals(listOf("x", "y"), both)
	}

	@Test
	fun `vector index roundtrip and invalidation`() {
		val dir = Files.createTempDirectory("kbidx").toFile()
		val fake = EmbeddingModel("m1", "t", dim = 3, approxMb = 1, modelUrl = "https://x", extraFiles = emptyList())
		val idx = VectorIndex(dir, "m1", 3)
		idx.sync(
			listOf(NoteRec("n1", "T1", "body1", stamp = 10L), NoteRec("n2", "T2", "body2", stamp = 20L)),
			Embedder { v1f },
			batchLimit = 10,
		)
		assertEquals(2, idx.size())
		// mtime 相同不重算（假 embedder 计数验证）
		var calls = 0
		idx.sync(listOf(NoteRec("n1", "T1", "body1", stamp = 10L)), Embedder { calls++; v1f }, batchLimit = 10)
		assertEquals(0, calls, "stamp 没变不许重嵌入（手机 mtime 同语义）")
		// 孤儿清
		idx.sync(listOf(NoteRec("n1", "T1", "body1", stamp = 10L)), Embedder { v1f }, batchLimit = 10)
		assertEquals(1, idx.size(), "笔记删了向量必须跟着走")
		// 维度不符 = 作废重算
		val re = VectorIndex(dir, "m1", 5)
		re.load()
		assertEquals(0, re.size())
		dir.deleteRecursively()
	}

	// ---------- kb_ask 端到端（假 embedder，零依赖） ----------

	companion object {
		val testModel = EmbeddingModel(
			id = "test-mini", label = "test", dim = 3, approxMb = 1,
			modelUrl = "https://hf-mirror.com/x", extraFiles = emptyList(),
		)
		val v1f = floatArrayOf(1f, 0f, 0f)
	}

	private class FakeModels(store: JsonStore, dir: File, private val ready: Boolean) : ModelStore(store, dir) {
		override fun selected() = testModel
		override fun isReady(model: EmbeddingModel) = ready
	}

	/** 假向量：查询词「期末重点」→v1；含 SEMANTIC_TWIN 标记的笔记→近 v1（零词面重叠的语义命中）；其余→正交。 */
	private val fakeEmbedder = Embedder { text ->
		when {
			text.contains("期末重点") -> floatArrayOf(1f, 0f, 0f)
			text.contains("SEMANTIC_TWIN") -> floatArrayOf(0.95f, 0.31f, 0f)
			else -> floatArrayOf(0f, 0f, 1f)
		}
	}

	private fun kbSetup(ready: Boolean): Triple<JsonStore, ToolExecutor, File> {
		val dir = Files.createTempDirectory("kbask").toFile()
		val store = JsonStore(dir)
		val models = FakeModels(store, dir, ready)
		val kb = SemanticKb(models, embedderFactory = { _, _ -> fakeEmbedder })
		val ex = ToolExecutor(store, ApprovalPolicy("full")).also { e ->
			Batch14Tools(store, File(dir, "exports"), modelRegistry = { listOf("local") }, semantic = kb).registerAll(e)
			e.setApprovalHandler { ToolExecutor.Decision.ALLOW_ONCE }
		}
		return Triple(store, ex, dir)
	}

	@Test
	fun `kb_ask surfaces zero-overlap semantic hit without drowning lexical`() = runBlocking {
		val (store, ex, _) = kbSetup(ready = true)
		store.upsert("notes", JSONObject().put("title", "笔记A").put("body", "期末重点在两章"))
		store.upsert("notes", JSONObject().put("title", "笔记B").put("body", "SEMANTIC_TWIN 相似矩阵那一章"))
		val r = ex.execute("kb_ask", JSONObject().put("query", "期末重点"))
		assertTrue(r.ok, r.content)
		assertTrue(r.content.contains("笔记A"), r.content)     // 词面命中保留
		assertTrue(r.content.contains("笔记B"), "语义命中必须进证据包：${r.content}")
		assertTrue(r.content.contains("语义命中"), r.content)   // 标出它是语义来的
		assertTrue(r.content.contains("语义路开(test-mini"), r.content)
	}

	@Test
	fun `kb_ask falls back honestly when model not downloaded`(): Unit = runBlocking {
		val (store, ex, _) = kbSetup(ready = false)
		store.upsert("notes", JSONObject().put("title", "笔记A").put("body", "期末重点在两章"))
		store.upsert("notes", JSONObject().put("title", "笔记B").put("body", "SEMANTIC_TWIN 与查询零词面重叠"))
		val r = ex.execute("kb_ask", JSONObject().put("query", "期末重点"))
		assertTrue(r.ok, r.content)
		assertTrue(r.content.contains("未下载"), "状态必须如实：${r.content}")
		assertTrue(r.content.contains("笔记A"), r.content)
		assertFalse(r.content.contains("笔记B"), "未启用语义路就不该有语义命中：${r.content}")
	}

	/**
	 * 真模型 E2E（默认跳过，显式开）：`PLANABILITY_KB_E2E=1` → 走真 ModelStore+OnnxEmbedder，
	 * 下 bge-small-zh（24MB）后验「同义余弦 > 无关余弦且 > 0.5」。判据来自手机 v52 实测口径。
	 */
	@Test
	fun `real bge model semantic sanity when enabled`(): Unit = runBlocking {
		if (System.getenv("PLANABILITY_KB_E2E") != "1") {
			println("KB_E2E_SKIP 设 PLANABILITY_KB_E2E=1 跑真模型（会下 24MB）")
			return@runBlocking
		}
		val dir = Files.createTempDirectory("kb-e2e").toFile()
		val store = JsonStore(dir)
		val models = ModelStore(store, dir)
		models.select(EmbeddingModels.LIGHT)
		models.download(EmbeddingModels.LIGHT) { println("KB_E2E $it") }
		val kb = SemanticKb(models)
		val syn1 = checkNotNull(kb.embedNow("手机没电了")) { "真模型应能算出向量" }
		val syn2 = checkNotNull(kb.embedNow("电量耗尽"))
		val unrel = checkNotNull(kb.embedNow("红烧肉怎么做"))
		val c1 = OnnxEmbedder.cosine(syn1!!, syn2)
		val c2 = OnnxEmbedder.cosine(syn1, unrel)
		assertTrue(c1 > 0.5f, "同义句余弦应 >0.5（手机实测 0.72 档），实测 $c1")
		assertTrue(c1 > c2, "同义必须显著高于无关：$c1 vs $c2")
		kb.close(); dir.deleteRecursively()
	}

	// ---------- 重型档（Qwen3-Embedding-0.6B，2026-12-15 用户拍板） ----------

	@Test
	fun `heavy model catalog entry is complete`() {
		val h = EmbeddingModels.HEAVY
		assertEquals("qwen3-embedding-0.6b", h.id)
		assertEquals(1024, h.dim)
		assertTrue(EmbeddingModels.ALL.any { it.id == h.id }, "ALL 里必须登记")
		assertEquals(h, EmbeddingModels.byId(h.id), "kv kb.model=id 必须能解析回它")
		assertEquals(EmbeddingModel.TokenizerKind.BPE_FILES, h.tokenizer)
		assertEquals(EmbeddingModel.Pooling.LAST_TOKEN, h.pooling)
		assertTrue(h.queryPrefix.isNotEmpty(), "重型档必须带官方查询前缀")
		assertEquals(setOf("vocab.json", "merges.txt"), h.extraFiles.map { it.second }.toSet())
		// 下载源逐个过安全三闸（https/白名单/非私网）
		ModelStore.assertAllowedUrl(h.modelUrl)
		h.extraFiles.forEach { (u, _) -> ModelStore.assertAllowedUrl(u) }
	}

	@Test
	fun `isReady requires every tokenizer file`() {
		val dir = Files.createTempDirectory("msready").toFile()
		val ms = ModelStore(JsonStore(dir), dir)
		val m = EmbeddingModel(
			id = "toy", label = "toy", dim = 3, approxMb = 1,
			modelUrl = "https://hf-mirror.com/x",
			extraFiles = listOf(
				"https://hf-mirror.com/v" to "vocab.json",
				"https://hf-mirror.com/m" to "merges.txt",
			),
			tokenizer = EmbeddingModel.TokenizerKind.BPE_FILES,
		)
		val d = ms.dir(m)
		File(d, "model.onnx").writeBytes(ByteArray(920_000))    // ≥ minBytes(1MB)=891,289
		File(d, "vocab.json").writeText("x".repeat(2048))
		File(d, "merges.txt").writeText("a b\n".repeat(300))
		assertTrue(ms.isReady(m), "主权重+全部分词器文件在场应 ready")
		File(d, "merges.txt").delete()
		assertFalse(ms.isReady(m), "缺任一分词器文件不许 ready（重型档没有 vocab.txt）")
		dir.deleteRecursively()
	}

	/**
	 * 真重型模型 E2E（默认跳过，显式开）：`PLANABILITY_KB_E2E_HEAVY=1` → 下 Qwen3-Embedding-0.6B
	 * int8（约 590MB，走真 BPE 词表）后验手机 `HeavyModelInstrumentedTest` 的原口径：
	 * 1024 维 + **相对余量**（同义 > 无关 + 0.1；查询-文档 > 查询-无关 + 0.1；手机 v52 实测
	 * 同义 0.668 / 查询-文档 0.639 / 无关 0.147——0.67 是打印值不是阈值，短口语对的绝对值
	 * 会低到 0.3 档，不能拿它当门），以及**跨语言 top-1**（重型差异化卖点，走 search 全链路）。
	 */
	@Test
	fun `real qwen3 heavy model sanity when enabled`(): Unit = runBlocking {
		if (System.getenv("PLANABILITY_KB_E2E_HEAVY") != "1") {
			println("KB_E2E_HEAVY_SKIP 设 PLANABILITY_KB_E2E_HEAVY=1 跑真重型模型（会下 590MB）")
			return@runBlocking
		}
		// 模型目录可复用（613MB 不想每次重下）：PLANABILITY_KB_E2E_HEAVY_DIR=<目录>
		val dirEnv = System.getenv("PLANABILITY_KB_E2E_HEAVY_DIR")
		val dir = dirEnv?.let { File(it) } ?: Files.createTempDirectory("kb-e2e-heavy").toFile()
		val store = JsonStore(dir)
		val models = ModelStore(store, dir)
		models.select(EmbeddingModels.HEAVY)
		models.download(EmbeddingModels.HEAVY) { println("KB_E2E_HEAVY $it") }
		val kb = SemanticKb(models)
		// 手机端同款探针对（HeavyModelInstrumentedTest.heavyModelEmbedsAndRetrieves）
		val a = checkNotNull(kb.embedNow("线性代数里矩阵的秩怎么求")) { "真重型模型应能算出向量（dir=${models.dir(EmbeddingModels.HEAVY)}）" }
		val b = checkNotNull(kb.embedNow("矩阵的秩的计算方法"))
		val c = checkNotNull(kb.embedNow("今天晚上吃什么比较好"))
		assertEquals(1024, a!!.size, "Qwen3-0.6B 是 1024 维")
		val simRelated = OnnxEmbedder.cosine(a, b)
		val simUnrelated = OnnxEmbedder.cosine(a, c)
		// 查询路（带 instruction 前缀）单独取向量对照
		val raw = OnnxEmbedder(EmbeddingModels.HEAVY, models.modelFile(EmbeddingModels.HEAVY), models.localFiles(EmbeddingModels.HEAVY))
		println("KB_E2E_HEAVY ${raw.describe()}")
		val vq = checkNotNull(raw.embed(EmbeddingModels.HEAVY.queryPrefix + "怎么算一个矩阵的秩"))
		val simQueryDoc = OnnxEmbedder.cosine(vq, a)
		val simQueryOther = OnnxEmbedder.cosine(vq, c)
		val cSelf = OnnxEmbedder.cosine(checkNotNull(kb.embedNow("手机没电了")), checkNotNull(kb.embedNow("手机没电了")))
		println("KB_E2E_HEAVY 诊断 同义=$simRelated 无关=$simUnrelated 查询-文档=$simQueryDoc 查询-无关=$simQueryOther 自相似=$cSelf（手机实测 0.668/0.147/0.639/0.147）")
		raw.close()
		assertTrue(simRelated > simUnrelated + 0.1f, "同义句应明显高于无关句：$simRelated vs $simUnrelated")
		assertTrue(simQueryDoc > simQueryOther + 0.1f, "查询-文档相似度应高于查询-无关文档：$simQueryDoc vs $simQueryOther")
		assertTrue(cSelf > 0.99f, "同句必须自相似≈1（确定性）：$cSelf")
		// 跨语言 top-1：英文查询查中文笔记（查询路带 instruction 前缀 + BPE + last-token 全链路）
		val notes = listOf(
			NoteRec("n1", "", "手机没电了，先去充电", 1L),
			NoteRec("n2", "", "红烧肉的做法", 2L),
		)
		val hits = kb.search("my phone ran out of battery", notes)
		assertTrue(hits.isNotEmpty(), "search 不该空（地板 0.25）：$hits")
		assertEquals("n1", hits.first().first, "跨语言命中应对准中文笔记：$hits")
		kb.close(); if (dirEnv == null) dir.deleteRecursively()   // 复用目录不能删（613MB）
	}
}
