package io.github.m0use001.planability.ai.ptl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **文件库清单过滤：目录链保留**（2026-12-17 用户实报根修）。
 *
 * ## 用户实报
 * 「我项目文件都设置在微积分文件夹，为什么非得跑到其他地方读文件然后说没有」
 * ——微积分项目绑定 `/sdcard/大学文件/高等数学/微积分/`，课件在
 * `项目数据/项目文件/资料/Chp7/2026 chapter 7 - 2/` 下的 ppt 文件，
 * **路径解析完全正确**，但 `file_library_list(query="Chp7")` 列不到它。
 *
 * ## 病根
 * 过滤是**两套口径**：
 * - 目录剪枝看**目录自己的名字**（`项目文件` 不含 "Chp7" → 剪掉 → 整棵子树不展开）；
 * - 文件过滤看**完整相对路径**（`项目文件/资料/Chp7/…/x.ppt` 含 "Chp7" → 命中）。
 * 父目录被剪 → 文件**永远走不到**过滤那一步 → 模型看不到 → 去猜别的路径 → 说「读不到」。
 *
 * 正解：目录**不剪枝**，只保留「子树里有命中文件」的目录（父目录链完整）。
 *
 * 纯函数门，直接引用生产实现（不复制——复制就会漂）。
 */
class FileLibraryQueryFilterTest {

    /** 真机目录形态（相对「项目数据」根） */
    private fun microEntries(): List<FileLibraryQuery.LibEntry> = listOf(
        FileLibraryQuery.LibEntry(0, true, "项目文件", "项目文件", 3),
        FileLibraryQuery.LibEntry(1, true, "资料", "项目文件/资料", 2),
        FileLibraryQuery.LibEntry(2, true, "Chp7", "项目文件/资料/Chp7", 2),
        FileLibraryQuery.LibEntry(3, true, "2026 chapter 7 - 2", "项目文件/资料/Chp7/2026 chapter 7 - 2", 2),
        FileLibraryQuery.LibEntry(4, false, "chapter7-2a.pptx", "项目文件/资料/Chp7/2026 chapter 7 - 2/chapter7-2a.pptx", sizeLabel = "二进制"),
        FileLibraryQuery.LibEntry(4, false, "chapter7-2b.pptx", "项目文件/资料/Chp7/2026 chapter 7 - 2/chapter7-2b.pptx", sizeLabel = "二进制"),
        FileLibraryQuery.LibEntry(1, true, "中文讲义", "项目文件/中文讲义", 1),
        FileLibraryQuery.LibEntry(2, false, "Ch4.1-4.4_定积分与基本定理.md", "项目文件/中文讲义/Ch4.1-4.4_定积分与基本定理.md", sizeLabel = "1824 字"),
        FileLibraryQuery.LibEntry(0, true, "项目记忆", "项目记忆", 1),
        FileLibraryQuery.LibEntry(1, false, "calc-read-chp7-ppt-request-1217.md", "项目记忆/calc-read-chp7-ppt-request-1217.md", sizeLabel = "300 字"),
    )

    @Test
    fun 用户实录_查Chp7能列出课件文件() {
        val out = FileLibraryQuery.filterLibEntries(microEntries(), "Chp7")
        val files = out.filter { !it.isDir }.map { it.relPath }
        assertTrue(
            "查 Chp7 必须列出课件文件，实际：$files",
            files.any { it.contains("chapter7-2a.pptx") },
        )
    }

    @Test
    fun 用户实录_父目录链完整保留() {
        val out = FileLibraryQuery.filterLibEntries(microEntries(), "Chp7")
        val dirs = out.filter { it.isDir }.map { it.relPath }
        // 从根到叶的整条链都要在——否则模型拿不到路径就拼不出来
        assertTrue("缺顶层目录 项目文件：$dirs", dirs.contains("项目文件"))
        assertTrue("缺中间目录 项目文件/资料：$dirs", dirs.contains("项目文件/资料"))
        assertTrue("缺目标目录 项目文件/资料/Chp7：$dirs", dirs.contains("项目文件/资料/Chp7"))
    }

    @Test
    fun 用户实录_目录名不含关键词也不该剪掉子树() {
        // 「项目文件」「资料」都不含 Chp7，但它们的子树里有命中文件 → 必须保留
        val out = FileLibraryQuery.filterLibEntries(microEntries(), "Chp7")
        val dirs = out.filter { it.isDir }.map { it.relPath }
        assertTrue("目录名不含关键词被误剪了：$dirs", dirs.contains("项目文件"))
        assertTrue("目录名不含关键词被误剪了：$dirs", dirs.contains("项目文件/资料"))
    }

    @Test
    fun 无关目录不出现() {
        val out = FileLibraryQuery.filterLibEntries(microEntries(), "Chp7")
        val dirs = out.filter { it.isDir }.map { it.relPath }
        assertTrue("无关目录不该出现：$dirs", !dirs.contains("项目文件/中文讲义"))
    }

    @Test
    fun 空query返回全部() {
        val all = microEntries()
        assertEquals(all.size, FileLibraryQuery.filterLibEntries(all, "").size)
        assertEquals(all.size, FileLibraryQuery.filterLibEntries(all, "   ").size)
    }

    @Test
    fun 无命中返回空() {
        val out = FileLibraryQuery.filterLibEntries(microEntries(), "不存在的关键词xyz")
        assertTrue("无命中应返回空，实际：$out", out.isEmpty())
    }

    @Test
    fun 目录名本身命中也保留其子文件() {
        // query 命中目录名时，目录下的文件（路径含该目录名）也命中
        val out = FileLibraryQuery.filterLibEntries(microEntries(), "资料")
        assertTrue("目录名命中时其子文件应列出", out.any { !it.isDir && it.relPath.contains("资料") })
    }
}
