package io.github.m0use001.planability.ai.ptl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v60（2026-11-28 计划整合 P2）源码闸：
 * habitKey 列与迁移、跨段聚合账本、面板折叠、AI 自动生成身份与 merge op。
 */
class PlanHabitGuardTest {

    private fun source(rel: String): String {
        var d = java.io.File("").absoluteFile
        while (d != null && !java.io.File(d, "settings.gradle.kts").exists()) d = d.parentFile
        return java.io.File(d, rel).readText()
    }

    @Test
    fun `v60 迁移与 habitKey 列`() {
        val db = source("app/src/main/java/io/github/m0use001/planability/data/AppDatabase.kt")
        val ver = Regex("version = (\\d+)").find(db)?.groupValues?.get(1)?.toIntOrNull()
        assertTrue("版本必须 ≥60（实际 $ver）", ver != null && ver >= 60)
        assertTrue("迁移体丢了", db.contains("MIGRATION_59_60"))
        assertTrue("迁移没登记", db.contains(", MIGRATION_59_60, MIGRATION_60_61)"))
        assertTrue("todos 必须加 habitKey", db.contains("ADD COLUMN `habitKey` TEXT NOT NULL DEFAULT ''"))
        val entities = source("shared/src/jvmShared/kotlin/io/github/m0use001/planability/data/PlanEntities.kt")
        assertTrue("Todo 实体必须有 habitKey 字段", entities.contains("val habitKey: String = \"\""))
    }

    @Test
    fun `PlanRepo 必须有跨段聚合账本与 merge`() {
        val repo = source("app/src/main/java/io/github/m0use001/planability/data/PlanRepo.kt")
        assertTrue("缺 habitGroups", repo.contains("suspend fun habitGroups()"))
        assertTrue("缺 checkinLedgerForHabit", repo.contains("suspend fun checkinLedgerForHabit"))
        assertTrue("缺 mergeHabit", repo.contains("suspend fun mergeHabit"))
        assertTrue("缺 assignHabitKey", repo.contains("suspend fun assignHabitKey"))
        assertTrue("缺 HabitGroup 数据类", repo.contains("data class HabitGroup"))
    }

    @Test
    fun `打卡面板必须按习惯折叠`() {
        val board = source("app/src/main/java/io/github/m0use001/planability/ui/plan/CheckinBoardScreen.kt")
        assertTrue("面板必须用 habitGroups 而非 supervisionTodos 裸列表", board.contains("Graph.plan.habitGroups()"))
        assertTrue("行要显示段数徽章", board.contains("habitSegments > 1"))
        assertTrue("CheckinBoardItem 要带 habitSegments 字段", board.contains("val habitSegments: Int = 1"))
    }

    @Test
    fun `AI 通道必须自动生成 habitKey 并支持 merge`() {
        val plan = source("app/src/main/java/io/github/m0use001/planability/ai/ptl/PlanTools.kt")
        assertTrue("todo_create 监督+重复要自动生成 habitKey", plan.contains("autoHabit"))
        assertTrue("habit_key 要进 payload", plan.contains("a.put(\"habit_key\", autoHabit)"))
        val importer = source("app/src/main/java/io/github/m0use001/planability/ai/ptl/PendingImporter.kt")
        assertTrue("入库必须落 habitKey", importer.contains("habitKey = a.optString(\"habit_key\").trim()"))
        val ws = source("app/src/main/java/io/github/m0use001/planability/ai/ptl/PlanWorkspaceTools.kt")
        assertTrue("plan_patch 要支持 merge_habit op", ws.contains("\"merge_habit\""))
        val defs = source("shared/src/jvmShared/kotlin/io/github/m0use001/planability/shared/ToolDefs.kt")
        assertTrue("todo_create 要有 habit_key 参数", defs.contains("ToolParam(\"habit_key\""))
        assertTrue("plan_patch ops 描述要含 merge_habit", defs.contains("merge_habit"))
    }

    @Test
    fun `DAO 必须有 ofHabit 与 setHabitKey`() {
        val daos = source("shared/src/jvmShared/kotlin/io/github/m0use001/planability/data/PlanDaos.kt")
        assertTrue("缺 ofHabit", daos.contains("suspend fun ofHabit(habitKey: String)"))
        assertTrue("缺 setHabitKey", daos.contains("suspend fun setHabitKey"))
    }
}
