package io.github.m0use001.planability.desktop.core.rag

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.sqrt

/**
 * kb_ask 语义路（P5，pc-a）：文本 → 归一化向量 → 余弦召回，与词面路做 RRF 融合。
 * 机制逐条对齐手机端 v52（Embedder/NoteVectors/NoteSearch.fuseVector），桌面差异只有两处：
 * 词表随模型下载（无 assets）、向量存文件（无 Room）。
 *
 * **查询前缀不在这里加**：Embedder 只吃裸文本；bge-en / Qwen3 的官方查询前缀由
 * [SemanticKb] 在查询路拼（文档侧不带——手机 isQuery 同语义）。
 */
fun interface Embedder {
	/** 归一化向量；null = 本次失败（调用方降级，不抛）。 */
	fun embed(text: String): FloatArray?
}

/**
 * ONNX Runtime JVM 推理（CPU，2 intra 线程——手机同款折中，桌面也别烤满核）。
 * - bge 系：WordPiece + **CLS 池化** + L2 归一；
 * - Qwen3-Embedding：byte-level BPE + **last-token 池化**（无 padding，末位即语义位）+
 *   显式 `position_ids` + 导出件自带的 `past_key_values` 输入喂 **seq=0 空 KV**（28 层 ×k/v，
 *   做向量化时缓存必须为空——手机实测口径）。
 */
class OnnxEmbedder(
	private val model: EmbeddingModel,
	private val modelFile: File,
	private val tokenizerFiles: List<File>,
) : Embedder {

	private var env: OrtEnvironment? = null
	private var session: OrtSession? = null
	private var tokenizer: Tokenizer? = null

	@Volatile
	var lastError: String? = null
		private set

	private interface Tokenizer {
		fun encode(text: String, maxLen: Int): LongArray
	}

	private fun ensure(): Boolean {
		if (session != null) return true
		return synchronized(this) {
			if (session != null) return true
			runCatching {
				val e = env ?: OrtEnvironment.getEnvironment().also { env = it }
				val opts = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
				session = e.createSession(modelFile.absolutePath, opts)
				tokenizer = when (model.tokenizer) {
					EmbeddingModel.TokenizerKind.WORDPIECE ->
						// bge 系词表 = 附加文件里那一份 vocab.txt
						WordPieceAdapter(BertWordPiece(tokenizerFiles.first().readLines(Charsets.UTF_8)))
					EmbeddingModel.TokenizerKind.BPE_FILES -> {
						val vocab = tokenizerFiles.first { it.name == "vocab.json" }
						val merges = tokenizerFiles.first { it.name == "merges.txt" }
						BpeAdapter(BpeTokenizer.fromJson(vocab.readText(Charsets.UTF_8), merges.readText(Charsets.UTF_8)))
					}
				}
			}.onFailure {
				lastError = it.javaClass.simpleName + ": " + (it.message ?: "")
				runCatching { session?.close() }
				session = null
			}.isSuccess
		}
	}

	private class WordPieceAdapter(private val t: BertWordPiece) : Tokenizer {
		override fun encode(text: String, maxLen: Int): LongArray = t.encode(text, maxLen)
	}

	private class BpeAdapter(private val t: BpeTokenizer) : Tokenizer {
		override fun encode(text: String, maxLen: Int): LongArray = t.encode(text, maxLen)
	}

	override fun embed(text: String): FloatArray? {
		val body = text.trim()
		if (body.isEmpty()) return null
		if (!ensure()) return null
		val sess = session ?: return null
		val tok = tokenizer ?: return null
		val e = env ?: return null
		return runCatching {
			val ids = tok.encode(body, BertWordPiece.MAX_TOKENS)
			if (ids.isEmpty()) return null
			val shape = longArrayOf(1, ids.size.toLong())
			val mask = LongArray(ids.size) { 1L }
			val types = LongArray(ids.size) { 0L }
			// Qwen3 的 ONNX 导出要求显式 position_ids（0..n-1）；BERT 系没有这个输入，
			// 按 inputNames 决定喂不喂，多出来的张量白建一个也无妨（手机同款）。
			val pos = LongArray(ids.size) { it.toLong() }
			OnnxTensor.createTensor(e, LongBuffer.wrap(ids), shape).use { idsT ->
				OnnxTensor.createTensor(e, LongBuffer.wrap(mask), shape).use { maskT ->
					OnnxTensor.createTensor(e, LongBuffer.wrap(types), shape).use { typeT ->
						OnnxTensor.createTensor(e, LongBuffer.wrap(pos), shape).use { posT ->
							val feeds = HashMap<String, OnnxTensor>(64)
							val past = mutableListOf<OnnxTensor>()
							sess.inputInfo.forEach { (name, info) ->
								when {
									name.contains("input_ids") -> feeds[name] = idsT
									name.contains("attention_mask") -> feeds[name] = maskT
									name.contains("position_ids") -> feeds[name] = posT
									name.contains("token_type_ids") -> feeds[name] = typeT
									// Qwen3 的导出带 KV 缓存输入（28 层 × key/value）。向量化时缓存为空：
									// 喂 seq=0 的空张量（B=1, S=0），形状按导出声明清零动态维。
									name.startsWith("past_key_values") -> {
										val declared = (info.info as? ai.onnxruntime.TensorInfo)?.shape
											?: longArrayOf(1, 8, 0, 128)
										val dims = LongArray(declared.size) { i ->
											if (declared[i] > 0) declared[i] else if (i == 0) 1L else 0L
										}
										val count = dims.fold(1L) { a, b -> a * b }.toInt()
										val t = OnnxTensor.createTensor(e, FloatBuffer.allocate(count), dims)
										past += t
										feeds[name] = t
									}
								}
							}
							try {
								val want = sess.outputNames.firstOrNull { it.contains("last_hidden") }
									?: sess.outputNames.first()
								sess.run(feeds, setOf(want)).use { out ->
									@Suppress("UNCHECKED_CAST")
									// Result.get(index) 直接给值对象（手机 Embedder 同款：可能是 OnnxTensor 或 Map）
									val first = out.get(0)
									val tensor = if (first is OnnxTensor) first
									else (first as? Map<*, *>)?.values?.firstOrNull() as? OnnxTensor
										?: return@use null
									// [1, seq, dim]
									val value = tensor.value as Array<Array<FloatArray>>
									val seq = value[0]
									val pooled = when (model.pooling) {
										EmbeddingModel.Pooling.CLS -> seq[0]
										EmbeddingModel.Pooling.LAST_TOKEN -> seq[seq.size - 1]
									}
									normalize(pooled.copyOf(model.dim))
								}
							} finally {
								past.forEach { runCatching { it.close() } }
							}
						}
					}
				}
			}
		}.onFailure {
			lastError = it.javaClass.simpleName + ": " + (it.message ?: "")
		}.getOrNull()
	}

	fun close() {
		runCatching { session?.close() }
		session = null
	}

	/** 当前会话的输入/输出摘要（面板/测试判断导出形态对不对；手机 describe 同款）。 */
	fun describe(): String = runCatching {
		if (!ensure()) return "会话未建立：$lastError"
		val sess = session ?: return "会话未建立"
		val ins = sess.inputInfo.entries.joinToString(", ") { (k, v) ->
			val shape = (v.info as? ai.onnxruntime.TensorInfo)?.shape?.joinToString("x") ?: "?"
			k + "[" + shape + "]"
		}
		"输入: " + ins + "；输出: " + sess.outputNames.joinToString(", ")
	}.getOrElse { it.message ?: "无法描述模型" }

	companion object {
		fun normalize(v: FloatArray): FloatArray {
			var sum = 0.0
			v.forEach { sum += it.toDouble() * it }
			val norm = sqrt(sum).toFloat()
			if (norm > 1e-6f) for (i in v.indices) v[i] /= norm
			return v
		}

		fun cosine(a: FloatArray, b: FloatArray): Float {
			val n = minOf(a.size, b.size)
			var dot = 0.0; var na = 0.0; var nb = 0.0
			for (i in 0 until n) {
				dot += a[i].toDouble() * b[i]; na += a[i].toDouble() * a[i]; nb += b[i].toDouble() * b[i]
			}
			if (na < 1e-9 || nb < 1e-9) return 0f
			return (dot / (sqrt(na) * sqrt(nb))).toFloat()
		}

		fun toBytes(v: FloatArray): ByteArray {
			val out = ByteArray(v.size * 4)
			java.nio.ByteBuffer.wrap(out).order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer().put(v)
			return out
		}

		fun fromBytes(b: ByteArray): FloatArray {
			val fb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
			val out = FloatArray(b.size / 4)
			fb.get(out)
			return out
		}
	}
}
