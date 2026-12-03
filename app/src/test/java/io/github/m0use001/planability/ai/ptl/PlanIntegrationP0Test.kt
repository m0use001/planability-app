package io.github.m0use001.planability.ai.ptl

import io.github.m0use001.planability.data.PendingDedup
import io.github.m0use001.planability.data.PendingItem
import io.github.m0use001.planability.data.Todo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-28 计划整合 P0 的防回归钉（用户报障：AI 安排的四级备考计划散乱、
 * 「背单词」碎成多段断续打卡监督、改计划要重新向 AI 解释）。
 *
 * 三处接缝：
 * 1. **正式表判重**：AI 第二轮重建计划时旧条已 imported，草稿池查不到 → 又插新 id。
 *    现在 create 前先对正式 todos/schedules 跑同一套相似度判（[PendingDedup.virtualOf]）。
 * 2. **入库回写真实 id**：草稿入库后写 importedEntityId/Type，AI 才有「我刚建了哪条」的权威编号。
 * 3. **监督随创建配齐**：AI「监督我坚持」不必再让用户去编辑器手动开（[PlanTools.todoWithSupervision]）。
 */
class PlanIntegrationP0Test {

    // ---------- 1. 正式行 → 虚拟草稿的判重口径 ----------

    @Test
    fun `正式待办与同日同名草稿判为重复`() {
        val formal = PendingDedup.virtualOf("todo", "背单词", dayKeyOf(2026, 11, 4))
        val incoming = PendingItem(title = "背单词", kind = "todo", timeText = "11月4日")
        assertTrue("同名同日必须判重（否则 AI 重建会插新 id）", PendingDedup.isDuplicate(formal, incoming))
    }

    @Test
    fun `同名不同日不算重复`() {
        val formal = PendingDedup.virtualOf("todo", "背单词", dayKeyOf(2026, 11, 4))
        val incoming = PendingItem(title = "背单词", kind = "todo", timeText = "11月11日")
        assertFalse("每周一次的同类任务不能被误判成重复", PendingDedup.isDuplicate(formal, incoming))
    }

    @Test
    fun `编号不同的同类任务不算重复`() {
        val formal = PendingDedup.virtualOf("todo", "背单词60个", dayKeyOf(2026, 11, 4))
        val incoming = PendingItem(title = "背单词70个", kind = "todo", timeText = "11月4日")
        assertFalse("数字不同=不同目标量，保留新条", PendingDedup.isDuplicate(formal, incoming))
    }

    @Test
    fun `类型不同不判重`() {
        val formal = PendingDedup.virtualOf("schedule", "四级听力", dayKeyOf(2026, 11, 4))
        val incoming = PendingItem(title = "四级听力", kind = "todo", timeText = "11月4日")
        assertFalse(PendingDedup.isDuplicate(formal, incoming))
    }

    @Test
    fun `virtualOf 的日期文本能被既有的月日解析识别`() {
        // dayKey → 「M月D日」必须落进 MONTH_DAY_CN，否则日期集合恒空、每一天都判重
        val dk = dayKeyOf(2026, 12, 9)
        val v = PendingDedup.virtualOf("todo", "真题精听", dk)
        assertTrue("日期文本要能被解析成月日", PendingDedup.monthDaySet(v.timeText).isNotEmpty())
        assertEquals(setOf(1209), PendingDedup.monthDaySet(v.timeText))
    }

    // ---------- 2. 监督/数据记录参数 ----------

    private fun args(vararg kv: Pair<String, Any>): JSONObject =
        JSONObject().apply { kv.forEach { (k, v) -> put(k, v) } }

    private fun todo() = Todo(title = "背单词", date = 0)

    @Test
    fun `不传参数时原行不变`() {
        val t = todo()
        val (out, err) = PlanTools.todoWithSupervision(t, args())
        assertNull(err)
        assertEquals("没提监督就不该动", t, out)
    }

    @Test
    fun `supervision=true 开出监督且不动数据记录`() {
        val (out, err) = PlanTools.todoWithSupervision(todo(), args("supervision" to true))
        assertNull(err)
        assertTrue(out.supervisionEnabled)
        assertFalse("只开监督不该顺带开记录", out.dataRecordEnabled)
        assertEquals("", out.dataRecordKind)
    }

    @Test
    fun `record 未开监督时显式失败而不是静默入库`() {
        val (_, err) = PlanTools.todoWithSupervision(todo(), args("record" to true))
        assertNotNull("记录挂在监督下面，缺监督必须报错让模型补参数", err)
        assertTrue(err!!.contains("supervision"))
    }

    @Test
    fun `record_kind 落在白名单内并可缺省 time`() {
        val (out, err) = PlanTools.todoWithSupervision(todo(), args("supervision" to true, "record" to true))
        assertNull(err)
        assertTrue(out.dataRecordEnabled)
        assertEquals("缺省 time=只记时刻档", "time", out.dataRecordKind)
        assertEquals("缺字段名时用标题补，打卡面板才可读", "背单词", out.dataRecordLabel)
    }

    @Test
    fun `record_kind 非法值显式失败`() {
        val (_, err) = PlanTools.todoWithSupervision(
            todo(), args("supervision" to true, "record" to true, "record_kind" to "photo")
        )
        assertNotNull("未知类型不能被静默吞成空串", err)
    }

    @Test
    fun `supervision=false 连带关闭数据记录`() {
        val t = todo().copy(
            supervisionEnabled = true, dataRecordEnabled = true,
            dataRecordKind = "number", dataRecordLabel = "体重", dataRecordUnit = "kg"
        )
        val (out, err) = PlanTools.todoWithSupervision(t, args("supervision" to false))
        assertNull(err)
        assertFalse(out.supervisionEnabled)
        assertFalse("监督关了记录无意义，必须一起关", out.dataRecordEnabled)
        assertEquals("", out.dataRecordKind)
    }

    @Test
    fun `编辑保留原有记录类型`() {
        val t = todo().copy(supervisionEnabled = true, dataRecordEnabled = true, dataRecordKind = "number")
        val (out, err) = PlanTools.todoWithSupervision(t, args("record_label" to "单词量"))
        assertNull(err)
        assertEquals("number", out.dataRecordKind)
        assertEquals("单词量", out.dataRecordLabel)
    }

    // ---------- 3. 迁移与实体（源码闸） ----------

    private fun source(rel: String): String {
        var d = java.io.File("").absoluteFile
        while (d != null && !java.io.File(d, "settings.gradle.kts").exists()) d = d.parentFile
        return java.io.File(d, rel).readText()
    }

    @Test
    fun `v58 迁移三件套齐全`() {
        val db = source("app/src/main/java/io/github/m0use001/planability/data/AppDatabase.kt")
        val ver = Regex("version = (\\d+)").find(db)?.groupValues?.get(1)?.toIntOrNull()
        assertTrue("版本必须 ≥58（实际 $ver）", ver != null && ver >= 58)
        assertTrue("迁移体丢了", db.contains("MIGRATION_57_58"))
        // 链尾后面还会继续加迁移（v59 起），断言到 57_58 为止即可
        assertTrue("迁移没登记进 addMigrations", db.contains(", MIGRATION_57_58"))
        assertTrue(
            "两列都必须 NOT NULL + DEFAULT（实体侧不声明 defaultValue）",
            db.contains("ADD COLUMN `importedEntityId` INTEGER NOT NULL DEFAULT 0") &&
                db.contains("ADD COLUMN `importedEntityType` TEXT NOT NULL DEFAULT ''")
        )
    }

    @Test
    fun `入库必须回写真实 id 且撤销要清零`() {
        val importer = source("app/src/main/java/io/github/m0use001/planability/ai/ptl/PendingImporter.kt")
        assertTrue(
            "日程入库要回写 importedEntityId",
            importer.contains("importedEntityId = sid, importedEntityType = \"schedule\"")
        )
        assertTrue(
            "待办入库要回写 importedEntityId",
            importer.contains("importedEntityId = tid, importedEntityType = \"todo\"")
        )
        assertTrue(
            "撤销入库必须清零回写列，否则草稿指向已删实体",
            importer.contains("importedEntityId = 0, importedEntityType = \"\"")
        )
        assertTrue("回执要带真实 id 才能让模型后续按 id 改", importer.contains("id=\$tid"))
    }

    @Test
    fun `三个建计划入口都要先对正式表查重`() {
        val plan = source("app/src/main/java/io/github/m0use001/planability/ai/ptl/PlanTools.kt")
        val life = source("app/src/main/java/io/github/m0use001/planability/ai/ptl/LifeTools.kt")
        assertEquals(
            "todo_create 与 schedule_create 都必须调用 formalDuplicateText（2 处）",
            2, Regex("formalDuplicateText\\(item\\)").findAll(plan).count()
        )
        assertTrue("pending_add 也是建计划通道，同样要查重", life.contains("PlanTools.formalDuplicateText(item)"))
    }

    @Test
    fun `上下文必须注入本会话已入库计划`() {
        val ctx = source("app/src/main/java/io/github/m0use001/planability/ai/ContextEngine.kt")
        assertTrue("缺 session_plan chip，AI 又只剩对话印象", ctx.contains("\"session_plan\""))
        assertTrue("必须按 originSessionId 过滤", ctx.contains("it.originSessionId == sessionId"))
        assertTrue("必须按回写的真实 id 回读当前状态", ctx.contains("it.importedEntityId > 0"))
    }

    @Test
    fun `监督参数必须出现在两个工具契约里`() {
        val defs = source("shared/src/jvmShared/kotlin/io/github/m0use001/planability/shared/ToolDefs.kt")
        assertEquals(
            "todo_create / todo_edit 都要有 supervision 参数",
            2, Regex("ToolParam\\(\"supervision\"").findAll(defs).count()
        )
        assertEquals(
            "record_kind 同样两处",
            2, Regex("ToolParam\\(\"record_kind\"").findAll(defs).count()
        )
    }

    private fun dayKeyOf(y: Int, m: Int, d: Int): Long =
        io.github.m0use001.planability.core.AppTime.dayKey(java.time.LocalDate.of(y, m, d))
}
