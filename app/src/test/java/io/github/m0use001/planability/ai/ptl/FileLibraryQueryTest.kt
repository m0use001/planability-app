package io.github.m0use001.planability.ai.ptl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 文件库的「过滤 + 最接近候选」（2026-12-16）。
 *
 * 真机◆（微积分）实录：用户让 AI 读课件 →
 * ① 模型全量 file_library_list **38 次**（每次 22–36KB）→ 自己说「文件库太长读不了文件」；
 * ② 猜文件名 `Chp7` / `项目文件/Chp7.pptx` → 两次「不在文件库」（文件其实根本不存在）。
 *
 * 所以两条能力必须有网：清单**能按关键词过滤**；找不到时**给得出最接近的真实文件名**。
 */
class FileLibraryQueryTest {

    /** (子目录, 文件名) —— 与 ProjectFileRepo 的 (sub, name) 同形 */
    private val lib = listOf(
        "资料/chapter 1 Limits  A课件/chapter 1 Limits  A" to "1.1Introduction to Limits.ppt",
        "资料/chapter 1 Limits  A课件/chapter 1 Limits  A" to "1.5.5 infinite limits.ppt",
        "资料/微积分教材/微积分" to "Calculus(9th Edition).pdf",
        "项目文件" to "266abfb4b1452aee957f53d5854f5ea2_7582269461259305005_m.pptx",
    )

    private fun rel(pair: Pair<String, String>) =
        if (pair.first.isBlank()) pair.second else pair.first + "/" + pair.second

    @Test
    fun `关键词过滤命中路径里的任何一段`() {
        assertTrue(FileLibraryQuery.matchesFilter(rel(lib[0]), "课件"))
        assertTrue(FileLibraryQuery.matchesFilter(rel(lib[0]), "chapter 1"))
        assertTrue(FileLibraryQuery.matchesFilter(rel(lib[2]), "教材"))
        assertTrue(!FileLibraryQuery.matchesFilter(rel(lib[2]), "课件"))
        // 空查询 = 全量（保持旧行为）
        assertTrue(FileLibraryQuery.matchesFilter(rel(lib[0]), ""))
    }

    @Test
    fun `找不到时给出最接近的真实文件名`() {
        // 模型猜的 "1.5.5 limits.ppt" 不存在；真名是 "1.5.5 infinite limits.ppt"
        val near = FileLibraryQuery.nearest("1.5.5 limits.ppt", lib, limit = 3)
        assertTrue("应给候选而不是空手而归：$near", near.isNotEmpty())
        assertTrue("候选必须是真实存在的相对路径：$near", near.all { p -> lib.any { rel(it) == p } })
        assertTrue("候选应带子目录（模型要按相对路径读）：$near", near.all { it.contains('/') })
        assertTrue("应命中同名文件：$near", near.any { it.endsWith("1.5.5 infinite limits.ppt") })
    }

    @Test
    fun `主干相同的排第一`() {
        val near = FileLibraryQuery.nearest("Calculus(9th Edition).pdf", lib, limit = 3)
        assertEquals("Calculus(9th Edition).pdf", near.first().substringAfterLast('/'))
    }

    @Test
    fun `共享词块也能命中`() {
        val near = FileLibraryQuery.nearest("infinite limits 课件", lib, limit = 2)
        assertTrue("应命中同名文件：$near", near.any { it.contains("1.5.5") })
    }

    @Test
    fun `完全无关的查询不给候选`() {
        // 真机实录：模型猜的 "Chp7.pptx" 库里根本没有 → 不该硬凑候选，
        // 由错误文案引导它去 file_library_list(query=…) 看真实清单。
        val near = FileLibraryQuery.nearest("zzzzzzzz", lib, limit = 3)
        assertTrue("不该硬凑候选：$near", near.isEmpty())
    }

    @Test
    fun `目录名命中也算候选（真机 Chp7 现场）`() {
        // 真机：文件叫「2026 chapter 7 - 2」，但住在 资料/Chp7/ 里，
        // 模型查的是「Chp7」——只看文件名一个都匹配不上，必须连目录一起比。
        val real = listOf("资料/Chp7" to "2026 chapter 7 - 2.pptx")
        val near = FileLibraryQuery.nearest("Chp7", real, limit = 3)
        assertTrue("目录名命中就该给候选：$near", near.isNotEmpty())
        assertEquals("资料/Chp7/2026 chapter 7 - 2.pptx", near.first())
    }
}
