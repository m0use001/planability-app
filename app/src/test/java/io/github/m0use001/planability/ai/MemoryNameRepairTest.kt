package io.github.m0use001.planability.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 存量脏名修复（2026-12-16）。
 *
 * 真机库实证的脏名形态：`用户 #1146 学习微积分`（发言编号当名）、
 * `我在和用户做英语作文` / `在用户做个人小说写作 - ◆…`（scene 句当名）、
 * `在 11-13 日用户发言后，助手确认…`（整段叙事当名）。
 * 脏名经 `safeSlug(name)+".md"` 变成项目记忆目录里的**文件名**。
 */
class MemoryNameRepairTest {

    private fun row(id: Long, pid: Long, name: String, desc: String = "") =
        MemoryNameRepair.Row(id, pid, name, desc)

    @Test
    fun `发言编号与场景句被拉回短名`() {
        val p = MemoryNameRepair.plan(
            listOf(
                row(1, 13, "用户 #1146 学习微积分"),
                row(2, 14, "我在和用户做英语作文"),
                row(3, 13, "在用户做个人小说写作 - ◆宇宙平行世界设定"),
            )
        )
        assertEquals(3, p.size)
        assertTrue("编号要剥掉：${p[0].to}", !p[0].to.contains("#"))
        assertTrue("场景句只留宾语：${p[1].to}", p[1].to.length <= 12)
        assertTrue("副标题要被截掉：${p[2].to}", !p[2].to.contains("◆"))
    }

    @Test
    fun `合规英文 slug 原样保留`() {
        val p = MemoryNameRepair.plan(
            listOf(
                row(1, 13, "calc-ch5-materials"),
                row(2, 13, "handoff-current"),
                row(3, 12, "essay-format-hard-constraint"),
            )
        )
        assertTrue("合规 slug 不该被改：$p", p.isEmpty())
    }

    @Test
    fun `撞名时加后缀而不是覆盖别人`() {
        // 同项目已有 "体测目标"，另一条脏名规范化后也叫 "体测目标"
        val p = MemoryNameRepair.plan(
            listOf(
                row(1, 17, "体测目标"),
                row(2, 17, "用户 #7324 体测目标"),
            )
        )
        assertEquals(1, p.size)
        assertEquals("撞名必须加后缀（唯一索引 REPLACE 会覆盖掉别人）", "体测目标-2", p[0].to)
    }

    @Test
    fun `跨项目同名互不影响`() {
        val p = MemoryNameRepair.plan(
            listOf(
                row(1, 10, "我在和用户做设定卡迭代"),
                row(2, 14, "我在和用户做设定卡迭代"),
            )
        )
        assertEquals("两个项目各自改名，不该互相撞名", 2, p.size)
        assertEquals(p[0].to, p[1].to)
    }

    @Test
    fun `整段叙事在描述为空时也能收敛成短名`() {
        val p = MemoryNameRepair.plan(
            listOf(row(9, 13, "在 11-13 日用户发言后，助手确认用户 #6920 指出正常人用三角法算 d"))
        )
        assertEquals(1, p.size)
        assertTrue("名字必须收敛：${p[0].to}", p[0].to.length <= 12)
        assertTrue("不能留编号：${p[0].to}", !p[0].to.contains("#"))
    }

    /**
     * **预览**（不是断言）：把真机导出的全量记忆跑一遍计划，打印会改哪些。
     * 仅本地跑（tmp/mems.tsv 由 adb 读库生成），不进 CI 断言。
     */
    @Test
    fun `预览真机全量改名计划`() {
        val f = File("tmp/mems.tsv")
        if (!f.isFile) return
        val rows = f.readLines(Charsets.UTF_8).mapNotNull { line ->
            val p = line.split("|")
            if (p.size < 5) return@mapNotNull null
            MemoryNameRepair.Row(
                p[0].toLongOrNull() ?: return@mapNotNull null,
                p[2].toLongOrNull() ?: return@mapNotNull null,
                p[1],
                p[3],
            )
        }
        val plan = MemoryNameRepair.plan(rows)
        println("PREVIEW-总条数=${rows.size} 计划改名=${plan.size}")
        plan.forEach { println("PREVIEW ${it.id} | ${it.from} -> ${it.to} | proj=${it.projectId}") }
    }
}
