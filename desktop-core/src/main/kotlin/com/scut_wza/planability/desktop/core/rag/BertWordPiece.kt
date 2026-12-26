package io.github.m0use001.planability.desktop.core.rag

/**
 * BERT WordPiece 分词（kb_ask 语义路）——逐行移植手机端 `ai/embed/BertTokenizer.kt`
 * （v51/v53 真机验收过的那份），规则不许漂：
 *
 * 1. 清洗：去 NUL/替换符/控制符，空白归一，小写；
 * 2. 切分：空白 + 标点断开，**CJK 字符逐字切开**——手机端头号翻车点：整句中文不逐字切
 *    就查不到词表、全变 UNK，向量恒等（所有句子算出来一个样）；
 * 3. WordPiece 贪心最长匹配，`##` 续接；整词只要有一段落不了地就退 UNK；
 * 4. 编码 = CLS + pieces + SEP，截断 MAX_TOKENS=256（手机实测单条推理钉在 20ms 内）。
 *
 * 词表来源与手机不同：手机在 APK assets，桌面随模型下载（ModelStore.tokenizerFiles），
 * 这里只吃 List<String>；行数 <1000 判「读残」直接抛——手机原话：宁可退回词法检索，
 * 也别把整句编码成 UNK。
 */
class BertWordPiece(vocab: List<String>) {

	private val ids: Map<String, Int> = vocab.withIndex().associate { (i, w) -> w to i }

	init {
		require(vocab.size >= 1000) { "词表不完整（${vocab.size} 条）——宁可退回词法检索，也别整句编码成 UNK" }
	}

	val vocabSize: Int get() = ids.size
	val unkId: Int get() = ids["[UNK]"] ?: 100
	val clsId: Int get() = ids["[CLS]"] ?: 101
	val sepId: Int get() = ids["[SEP]"] ?: 102

	/** 编码为模型输入 id（CLS + ... + SEP，超长截断）。 */
	fun encode(text: String, maxLen: Int = MAX_TOKENS): LongArray {
		val pieces = mutableListOf<Int>()
		pieces += clsId
		tokens(text).forEach { tok ->
			if (pieces.size >= maxLen - 1) return@forEach
			pieces += (ids[tok] ?: unkId)
		}
		pieces += sepId
		return pieces.map { it.toLong() }.toLongArray()
	}

	/** 切词（不查 id），单测直接验这一步。 */
	fun tokens(text: String): List<String> {
		val out = mutableListOf<String>()
		basicTokens(text).forEach { w -> wordPiece(w).forEach { out += it } }
		return out
	}

	companion object {
		/** 语义检索只喂前 256 个字元：够表达主题，也把单条推理钉在 20ms 内（手机同款）。 */
		const val MAX_TOKENS = 256
	}

	private fun basicTokens(text: String): List<String> {
		val cleaned = StringBuilder(text.length)
		text.forEach { c ->
			when {
				c == '\u0000' || c == '\uFFFD' -> {}
				c.isWhitespace() -> cleaned.append(' ')
				isControl(c) -> {}
				else -> cleaned.append(c)
			}
		}
		val lower = cleaned.toString().lowercase()
		val out = mutableListOf<String>()
		val cur = StringBuilder()
		fun flush() {
			if (cur.isNotEmpty()) {
				out += cur.toString()
				cur.setLength(0)
			}
		}
		lower.forEach { ch ->
			when {
				ch == ' ' -> flush()
				isCjk(ch) -> { flush(); out += ch.toString() }
				isPunctuation(ch) -> { flush(); out += ch.toString() }
				else -> cur.append(ch)
			}
		}
		flush()
		return out
	}

	private fun isCjk(c: Char): Boolean {
		val cp = c.code
		return (cp in 0x4E00..0x9FFF) ||      // CJK 统一表意
			(cp in 0x3400..0x4DBF) ||          // 扩展 A
			(cp in 0xF900..0xFAFF) ||          // 兼容表意
			(cp in 0x3040..0x30FF) ||          // 日文假名
			(cp in 0xAC00..0xD7AF)             // 韩文
	}

	private fun isPunctuation(c: Char): Boolean {
		if (c.isLetterOrDigit()) return false
		val type = Character.getType(c)
		return type == Character.CONNECTOR_PUNCTUATION.toInt() || type == Character.DASH_PUNCTUATION.toInt() ||
			type == Character.START_PUNCTUATION.toInt() || type == Character.END_PUNCTUATION.toInt() ||
			type == Character.INITIAL_QUOTE_PUNCTUATION.toInt() || type == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
			type == Character.OTHER_PUNCTUATION.toInt() || type == Character.MATH_SYMBOL.toInt() ||
			type == Character.CURRENCY_SYMBOL.toInt() || type == Character.MODIFIER_SYMBOL.toInt() ||
			type == Character.OTHER_SYMBOL.toInt()
	}

	private fun isControl(c: Char): Boolean {
		if (c == '\t' || c == '\n' || c == '\r') return false
		val type = Character.getType(c)
		return type == Character.CONTROL.toInt() || type == Character.FORMAT.toInt()
	}

	// ---------- WordpieceTokenizer（手机同款：落不了地的词整段退 UNK） ----------

	private fun wordPiece(word: String): List<String> {
		if (word.length > 100) return listOf("[UNK]")
		val out = mutableListOf<String>()
		var start = 0
		while (start < word.length) {
			var end = word.length
			var piece: String? = null
			while (start < end) {
				val sub = if (start > 0) "##" + word.substring(start, end) else word.substring(start, end)
				if (ids.containsKey(sub)) {
					piece = sub
					break
				}
				end--
			}
			if (piece == null) return listOf("[UNK]")
			out += piece
			start = end
		}
		return out
	}
}
