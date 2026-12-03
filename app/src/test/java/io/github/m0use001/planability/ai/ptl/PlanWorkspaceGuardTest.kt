package io.github.m0use001.planability.ai.ptl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v59（2026-11-28 计划整合 P1）源码闸：
 * 迁移三件套、归档不级联删、工具注册五处（ToolDefs/execute/PermPolicy/FLOOR/DOMAINS）、
 * saveTodo/saveSchedule 自动留痕、单条通道继承 activePlanId、上下文 chip 在位。
 */
class PlanWorkspaceGuardTest {

    private fun source(rel: String): String {
        var d = java.io.File("").absoluteFile
        while (d != null && !java.io.File(d, "settings.gradle.kts").exists()) d = d.parentFile
        return java.io.File(d, rel).readText()
    }

    @Test
    fun `v59 迁移三件套与三处加列`() {
        val db = source("app/src/main/java/io/github/m0use001/planability/data/AppDatabase.kt")
        val ver = Regex("version = (\\d+)").find(db)?.groupValues?.get(1)?.toIntOrNull()
        assertTrue("版本必须 ≥59（实际 $ver）", ver != null && ver >= 59)
        assertTrue("迁移体丢了", db.contains("MIGRATION_58_59"))
        // 链尾后面还会继续加迁移（v60 起），断言到 58_59 为止即可
        assertTrue("迁移没登记", db.contains(", MIGRATION_58_59"))
        assertTrue("plans 表必须建", db.contains("CREATE TABLE IF NOT EXISTS `plans`"))
        assertTrue("plan_changes 表必须建", db.contains("CREATE TABLE IF NOT EXISTS `plan_changes`"))
        for (col in listOf("todos", "schedules", "chat_sessions")) {
            val field = if (col == "chat_sessions") "activePlanId" else "planId"
            assertTrue(
                "$col 必须加 $field",
                db.contains("ALTER TABLE `$col` ADD COLUMN `$field` INTEGER NOT NULL DEFAULT 0")
            )
        }
        assertTrue("Plan/PlanChange 必须注册进 @Database", db.contains("Plan::class, PlanChange::class"))
    }

    @Test
    fun `归档只解绑不级联删`() {
        val repo = source("app/src/main/java/io/github/m0use001/planability/data/PlanRepo.kt")
        val archive = repo.substringAfter("suspend fun archivePlan").substringBefore("suspend fun attachTodoToPlan")
        assertTrue("归档必须解绑待办", archive.contains("detachTodos"))
        assertTrue("归档必须解绑日程", archive.contains("detachSchedules"))
        assertFalse("归档路径不得删除待办（课表事故硬约束）", archive.contains("deleteTodo"))
        assertFalse("归档路径不得删除日程", archive.contains("deleteSchedule"))
    }

    @Test
    fun `四个计划工具五处注册齐全`() {
        val defs = source("shared/src/jvmShared/kotlin/io/github/m0use001/planability/shared/ToolDefs.kt")
        val exec = source("app/src/main/java/io/github/m0use001/planability/ai/ptl/ToolExecImpls.kt")
        val perm = source("shared/src/jvmShared/kotlin/io/github/m0use001/planability/shared/PermPolicy.kt")
        val router = source("shared/src/jvmShared/kotlin/io/github/m0use001/planability/shared/ToolRouter.kt")
        for (n in listOf("plan_create", "plan_query", "plan_patch", "plan_archive")) {
            assertTrue("ToolDefs 缺 $n", defs.contains("name = \"$n\""))
            assertTrue("execute 分发缺 $n", exec.contains("\"$n\""))
        }
        for (n in listOf("plan_create", "plan_patch", "plan_archive")) {
            assertTrue("WRITE_TOOLS 缺 $n（计划模式会漏拦）", perm.contains("\"$n\""))
        }
        assertTrue("plan_query 必须进路由地板", router.contains("\"plan_query\""))
        assertTrue("todo 域必须含计划工具", defs.contains("\"plan_create\", \"plan_query\", \"plan_patch\", \"plan_archive\""))
    }

    @Test
    fun `计划内写入自动留痕`() {
        val repo = source("app/src/main/java/io/github/m0use001/planability/data/PlanRepo.kt")
        assertTrue("saveTodo 必须 trace", repo.contains("traceTodoChange(old, item.copy(id = id))"))
        assertTrue("saveSchedule 必须 trace", repo.contains("traceScheduleChange(old, item.copy(id = id))"))
        assertTrue("actor 必须可切换（AI 通道标 ai）", repo.contains("withPlanActor"))
        assertTrue("留痕必须推进 revision", repo.contains("revision = next"))
    }

    @Test
    fun `单条通道入库继承activePlanId`() {
        val importer = source("app/src/main/java/io/github/m0use001/planability/ai/ptl/PendingImporter.kt")
        assertTrue("必须读来源会话的 activePlanId", importer.contains("activePlanId"))
        assertEquals(
            "todo 与 schedule 两个分支都要带 planId",
            2, Regex("planId = planId").findAll(importer).count()
        )
        val life = source("app/src/main/java/io/github/m0use001/planability/ai/ptl/LifeTools.kt")
        assertTrue("AI 入库要标 actor=ai", life.contains("withPlanActor(\"ai\", sessionId)"))
    }

    @Test
    fun `上下文active_plan chip与工具规则在位`() {
        val ctx = source("app/src/main/java/io/github/m0use001/planability/ai/ContextEngine.kt")
        assertTrue("缺 active_plan chip", ctx.contains("\"active_plan\""))
        assertTrue("chip 必须读 session.activePlanId", ctx.contains("session.activePlanId"))
        assertTrue("chip 必须含最近变更（user 也要）", ctx.contains("planChangesOf"))
        assertTrue("工具段必须教 plan_create/plan_patch 用法", ctx.contains("plan_create") && ctx.contains("plan_patch"))
    }
}
