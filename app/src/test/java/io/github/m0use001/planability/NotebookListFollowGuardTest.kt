package io.github.m0use001.planability

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 笔记本详情列表跟随守卫（2026-12-10 新增，phone-a 代 phone-b 落地）。
 *
 * 背景（真机实拍）：NotesListBoard 的笔记列表查询 LaunchedEffect 原来只有
 * `LaunchedEffect(version, inTrash)` 两个 key——BoardDeck 各板**常驻组合**（lastBook 设计，
 * 见 BoardDeck.kt 头注释），从「体育」退回网格再点「政治」时组合实例不换、dataVersion
 * 也不变，列表沿用上一个笔记本的查询结果：「乒乓球」（体育）显示在「政治」标题下，
 * 而政治自己的「论文要点」反而消失。
 *
 * 这条守卫用源码结构断言钉住：两处 effect（列表 + 笔记本内搜索）的 key 必须含 notebook.id。
 * 已验证能红：把 `notebook.id` 从 LaunchedEffect 参数里删掉 → 红；还原 → 绿。
 * 坑位提醒：CRLF 仓库，断言前先归一化行尾（与既有结构守卫同一套做法）。
 */
class NotebookListFollowGuardTest {

    private fun notesScreenSource(): String {
        // 从工作目录向上找仓库根（app/src/test 的 cwd = app/，仓库根在其上级）
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val f = File(dir, "app/src/main/java/io/github/m0use001/planability/ui/notes/NotesScreen.kt")
            if (f.isFile) return f.readText().replace("\r\n", "\n")
            dir = dir.parentFile
        }
        throw AssertionError("找不到 NotesScreen.kt（cwd=${System.getProperty("user.dir")}）")
    }

    @Test
    fun `笔记列表查询的 effect 必须把 notebook_id 放进 key`() {
        val src = notesScreenSource()
        val line = src.lines().firstOrNull { it.contains("LaunchedEffect(version, inTrash") }
            ?: throw AssertionError("NotesScreen.kt 里找不到笔记列表的 LaunchedEffect(version, inTrash…) 行")
        assertTrue(
            "笔记列表 LaunchedEffect 缺 notebook.id key——切换笔记本时列表沿用上一个本的查询结果" +
                "（2026-12-10 真机实录：乒乓球显示在政治下）",
            line.contains("notebook.id")
        )
    }

    @Test
    fun `笔记本内搜索的 effect 必须把 notebook_id 放进 key`() {
        val src = notesScreenSource()
        val line = src.lines().firstOrNull { it.contains("LaunchedEffect(query, version, inTrash") }
            ?: throw AssertionError("NotesScreen.kt 里找不到笔记本内搜索的 LaunchedEffect(query, version, inTrash…) 行")
        assertTrue(
            "搜索 LaunchedEffect 缺 notebook.id key——切换笔记本后搜索结果仍是上一个本的 FTS 范围",
            line.contains("notebook.id")
        )
    }
}
