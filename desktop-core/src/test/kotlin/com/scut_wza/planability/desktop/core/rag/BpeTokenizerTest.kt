package io.github.m0use001.planability.desktop.core.rag

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 重型档（Qwen3-Embedding）用的 byte-level BPE 分词——手机端 `BpeTokenizerTest` 同款门。
 *
 * 词表用玩具数据（真表 15 万条、4.4MB，随模型下载）。钉的是**算法**：
 * 预切分边界、按优先级合并、未知片段退 unk、截断。真词表上的表现由 env 门 E2E 覆盖。
 */
class BpeTokenizerTest {

	// tokens 用 GPT-2 的 byte-level 写法：ASCII 原样；unk = "<|endoftext|>"（Qwen 口径）
	private val vocab = mapOf(
		"a" to 0, "b" to 1, "c" to 2, "d" to 3,
		"ab" to 4, "abc" to 5,
		"Ġ" to 6, "Hello" to 7, "," to 8,
		"<|endoftext|>" to 9, "world" to 10
	)
	private val merges = listOf("a" to "b", "ab" to "c")
	private val t = BpeTokenizer(vocab, merges)

	@Test
	fun `merges by priority`() {
		assertEquals(listOf("ab"), t.tokens("ab"))
		assertEquals(listOf("abc"), t.tokens("abc"))
	}

	@Test
	fun `partial merge falls back to pieces`() {
		// "abcd"：ab 合并成 ab，再和 c 合成 abc，d 留单
		assertEquals(listOf("abc", "d"), t.tokens("abcd"))
	}

	@Test
	fun `pretokenizes on space and punctuation`() {
		// byte-level BPE **从单字节起步**，没有合并规则时就是逐字符；
		// 空格记为 "Ġ"（U+0120）——这一条正好证明预切分把空格切成了独立片段。
		assertEquals(
			listOf("H", "e", "l", "l", "o", ",", "Ġ", "w", "o", "r", "l", "d"),
			t.tokens("Hello, world")
		)
	}

	@Test
	fun `encode maps known and unknown`() {
		val ids = t.encode("abc").toList()
		assertEquals(listOf(5L), ids)
		// "z" 不在词表 → unk（"<|endoftext|>" 的 id）
		assertEquals(listOf(9L), t.encode("z").toList())
	}

	@Test
	fun `encode truncates`() {
		val ids = t.encode("aaaaaa", maxLen = 3)
		assertEquals(3, ids.size)
	}

	@Test
	fun `empty text is empty`() {
		assertTrue(t.encode("").isEmpty())
	}

	@Test
	fun `cjk still produces tokens`() {
		// **UTF-8 字节起步铁律**：玩具词表没有 CJK 字节 token，但分词不应崩、也不该返回空；
		// 按字符映射的错误实现会让中文全变 unk（手机实测「所有向量一模一样」事故根源）
		val toks = t.tokens("中文")
		assertTrue(toks.isNotEmpty(), "CJK 至少要切出字节片段")
	}

	@Test
	fun `from json parses real format`() {
		val json = """{"a":0,"b":1,"ab":2,"<|endoftext|>":3}"""
		val mergesTxt = "#version: 0.2\na b\n"
		val parsed = BpeTokenizer.fromJson(json, mergesTxt)
		assertEquals(4, parsed.vocabSize)
		assertEquals(listOf("ab"), parsed.tokens("ab"))
	}
}
