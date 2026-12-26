package io.github.m0use001.planability.desktop.core.rag

/**
 * kb_ask 语义路的可选向量模型登记表（桌面版），对齐手机端 `ai/embed/EmbeddingModels.kt`。
 *
 * 三档（2026-12-15 用户拍板搬重型）：
 * - 轻量中文 bge-small-zh（24MB/512 维/CLS）+ 轻量英文 bge-small-en（33MB/384 维/CLS，
 *   带官方查询前缀）——与手机**同模型同向量空间**，同一条笔记两端向量可互比；
 * - **重型 Qwen3-Embedding-0.6B**（int8 约 590MB/1024 维，last-token 池化 + 查询 instruction
 *   前缀 + BPE 词表随模型下载）：跨语言/长句/抽象问法更强，但下载大、单条 0.3–1s。
 *
 * 不同模型**向量不通用**（维度与空间都不同），索引文件按 modelId 分文件隔离，切换=重算不混用。
 * 下载源硬编码常量，仍逐个校验：仅 https + host 白名单 + 非环回/私网（ModelStore）。
 */
data class EmbeddingModel(
	val id: String,
	val label: String,
	val dim: Int,
	val approxMb: Int,
	/** 主模型文件固定落在 <dir>/model.onnx */
	val modelUrl: String,
	/** 附加文件：url -> 本地文件名（词表 vocab.txt 也走这里，桌面没有 assets） */
	val extraFiles: List<Pair<String, String>>,
	/** 查询侧前缀（bge-en / Qwen3 官方口径；中文档与文档侧不加） */
	val queryPrefix: String = "",
	/** 分词器种类：BERT WordPiece 词表 / byte-level BPE（vocab.json+merges.txt） */
	val tokenizer: TokenizerKind = TokenizerKind.WORDPIECE,
	/** 池化位：bge 取 CLS；Qwen3 取最后一个 token（无 padding 时即语义位） */
	val pooling: Pooling = Pooling.CLS,
) {
	enum class TokenizerKind { WORDPIECE, BPE_FILES }
	enum class Pooling { CLS, LAST_TOKEN }
}

object EmbeddingModels {

	val LIGHT = EmbeddingModel(
		id = "bge-small-zh",
		label = "轻量中文 · bge-small-zh（24MB）",
		dim = 512,
		approxMb = 24,
		modelUrl = "https://hf-mirror.com/Xenova/bge-small-zh-v1.5/resolve/main/onnx/model_int8.onnx",
		extraFiles = listOf("https://hf-mirror.com/Xenova/bge-small-zh-v1.5/resolve/main/vocab.txt" to "vocab.txt"),
	)

	val EN = EmbeddingModel(
		id = "bge-small-en",
		label = "轻量英文 · bge-small-en（33MB）",
		dim = 384,
		approxMb = 33,
		modelUrl = "https://hf-mirror.com/Xenova/bge-small-en-v1.5/resolve/main/onnx/model_int8.onnx",
		extraFiles = listOf("https://hf-mirror.com/Xenova/bge-small-en-v1.5/resolve/main/vocab.txt" to "vocab.txt"),
		queryPrefix = "Represent this sentence for searching relevant passages: ",
	)

	/**
	 * 重型档（v52 手机同款）：多语理解力更强（跨语言/长句/抽象问法），
	 * 代价 = 590MB 下载（建议白天下）、单条 0.3–1s、全库索引按分钟算。
	 * 词表 vocab.json+merges.txt 随模型下载（15 万条，不硬编码）；last-token 池化；
	 * 查询侧加官方 instruction 前缀（文档侧不加——前缀在 SemanticKb 查询路接）。
	 */
	val HEAVY = EmbeddingModel(
		id = "qwen3-embedding-0.6b",
		label = "重型 · Qwen3-Embedding-0.6B（约 590MB）",
		dim = 1024,
		approxMb = 590,
		modelUrl = "https://hf-mirror.com/onnx-community/Qwen3-Embedding-0.6B-ONNX/resolve/main/onnx/model_quantized.onnx",
		extraFiles = listOf(
			"https://hf-mirror.com/onnx-community/Qwen3-Embedding-0.6B-ONNX/resolve/main/vocab.json" to "vocab.json",
			"https://hf-mirror.com/onnx-community/Qwen3-Embedding-0.6B-ONNX/resolve/main/merges.txt" to "merges.txt",
		),
		queryPrefix = "Instruct: Given a note or question, retrieve the notes that answer it\nQuery: ",
		tokenizer = EmbeddingModel.TokenizerKind.BPE_FILES,
		pooling = EmbeddingModel.Pooling.LAST_TOKEN,
	)

	val ALL = listOf(LIGHT, EN, HEAVY)

	fun byId(id: String?): EmbeddingModel = ALL.firstOrNull { it.id == id } ?: LIGHT
}
