package io.github.m0use001.planability.desktop.core.rag

/**
 * 笔记**全库搜索 + 问笔记**的检索核心（桌面壳 UI 用，2026-12-20 phone-c 第十七批）。
 *
 * 手机真源 = `ai/rag/NoteSearch.kt`（双路 FTS + RRF）+ `ai/rag/KbAsk.kt`（多轮扩查 + 覆盖度拒答）。
 * 桌面数据层是 JsonStore（无 Room/FTS4），这里用**同机制的词法近似**：
 * 分词（ASCII 词 + CJK 二元组，手机 MemoryRepo.tokenize 同式）→ 逐词命中计数评分
 * → 融合语义路（[RagFuse.fuseVector]，模型没下载 = 纯词面）→ 覆盖度判定 + 拒答。
 *
 * 全部纯函数（JVM 单测直打，不碰 JsonStore）——召回输入由调用方注入 `List<NoteRec>`。
 */
object NoteSearchCore {

    /** 检索分词：ASCII 词 + CJK 连续串拆二元组（手机 MemoryRepo.tokenize 直译） */
    fun tokenize(query: String, maxTerms: Int = 10): List<String> {
        val out = mutableListOf<String>()
        Regex("[A-Za-z0-9_]{2,}").findAll(query).forEach { out += it.value.lowercase() }
        Regex("[\\u2E80-\\u9FFF\\u3000-\\u303F]+").findAll(query).forEach { run ->
            val s = run.value
            if (s.length == 1) out += s
            else for (i in 0 until s.length - 1) out += s.substring(i, i + 2)
        }
        return out.distinct().take(maxTerms)
    }

    /** 词法评分排序的笔记 id 序列：命中词元数降序、命中不同词元数次之、原序兜底 */
    fun lexicalIds(query: String, recs: List<NoteRec>, limit: Int = 30): List<String> {
        val terms = tokenize(query)
        if (terms.isEmpty() || recs.isEmpty()) return emptyList()
        val scored = recs.mapIndexed { idx, r ->
            val hay = (r.title + "\n" + r.body).lowercase()
            val hits = terms.count { hay.contains(it) }
            // 标题命中加权（手机 titleWeight=0.72 的词法近似：标题再命中一次计 0.7 分）
            val titleHits = terms.count { r.title.lowercase().contains(it) }
            Triple(r.id, hits + titleHits * 0.7, idx)
        }.filter { it.second > 0 }
            .sortedWith(compareByDescending<Triple<String, Double, Int>> { it.second }.thenBy { it.third })
        return scored.take(limit).map { it.first }
    }

    /** 证据片段：首个命中词元附近 ±窗口；无命中退首行（手机 NoteSearch.snippet 同形） */
    fun snippet(rec: NoteRec, query: String, window: Int = 80): String {
        val text = rec.body
        if (text.isBlank()) return rec.title.take(window * 2)
        val terms = tokenize(query, 4).ifEmpty { listOf(query.trim()) }
        val pos = terms.firstNotNullOfOrNull { t ->
            text.indexOf(t, ignoreCase = true).takeIf { it >= 0 }
        } ?: return text.replace("\n", " ").trim().take(window * 2)
        val start = (pos - window / 2).coerceAtLeast(0)
        val end = (pos + window).coerceAtMost(text.length)
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < text.length) "…" else ""
        return prefix + text.substring(start, end).replace("\n", " ") + suffix
    }

    /** 覆盖率：查询词元在文本里的命中比例（手机 KbAsk.coverageRatio 同式） */
    fun coverageRatio(query: String, text: String): Double {
        val terms = tokenize(query, 10)
        if (terms.isEmpty()) return 0.0
        val lower = text.lowercase()
        val hit = terms.count { lower.contains(it.lowercase()) }
        return hit.toDouble() / terms.size
    }

    /**
     * 问笔记判定（手机 KbAsk.inDomainOf 同语义）：有证据且（词面覆盖 ≥0.34 或语义 ≥0.45）才算
     * 「有相关记录」；覆盖干净为零 = 纯噪声当「没查到」（手机 isNoise 同口径）。
     */
    const val SEMANTIC_GATE = 0.45f
    const val COVERAGE_GATE = 0.34

    fun inDomain(evidenceEmpty: Boolean, coverage: Double, semanticBest: Float): Boolean =
        !evidenceEmpty && (coverage >= COVERAGE_GATE || semanticBest >= SEMANTIC_GATE)

    /** 纯噪声：门未过且覆盖率干净为零 */
    fun isNoise(inDomain: Boolean, coverage: Double): Boolean = !inDomain && coverage <= 0.0
}
