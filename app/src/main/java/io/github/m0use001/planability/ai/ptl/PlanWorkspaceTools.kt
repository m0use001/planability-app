package io.github.m0use001.planability.ai.ptl

import androidx.room.withTransaction
import io.github.m0use001.planability.core.AppTime
import io.github.m0use001.planability.core.toLocalDate
import io.github.m0use001.planability.data.Graph
import io.github.m0use001.planability.data.Plan
import io.github.m0use001.planability.data.PlanChange
import io.github.m0use001.planability.data.Schedule
import io.github.m0use001.planability.data.Todo
import org.json.JSONObject

/**
 * v59（2026-11-28 计划整合 P1）：专项计划工具。
 *
 * 与既有 todo_create/schedule_create 的关系：
 *  - 那俩仍走「草稿 → 中枢审核」单条通道（适合零散添加）；
 *  - plan_patch 是**计划级批次**：一次 CONFIRM 审批覆盖整组变更（建/改/删/归组/元数据），
 *    带 baseRevision 乐观锁与 clientKey 幂等，事务内全或无——这是「AI 安排/调整一整个
 *    备考计划」的通道，不再逐条散落。
 *  - 所有计划内写入（含 UI 手动编辑）都会经 PlanRepo 自动留 PlanChange；
 *    这里只负责把 actor 标成 ai、把 revision/幂等管住，不再另写一套变更记录。
 */
internal object PlanWorkspaceTools {

    suspend fun run(name: String, a: JSONObject, sessionId: Long): ToolExecResult? {
        return when (name) {
            "plan_create" -> planCreate(a, sessionId)
            "plan_query" -> planQuery(a, sessionId)
            "plan_patch" -> planPatch(a, sessionId)
            "plan_archive" -> planArchive(a, sessionId)
            else -> null
        }
    }

    // ---------- 公共解析 ----------

    private suspend fun sessionActivePlanId(sessionId: Long): Long =
        if (sessionId <= 0) 0L
        else runCatching { Graph.chat.session(sessionId)?.activePlanId ?: 0L }.getOrDefault(0L)

    private suspend fun resolvePlan(a: JSONObject, sessionId: Long): Plan? {
        val id = a.optLong("plan_id", 0L).takeIf { it > 0 } ?: sessionActivePlanId(sessionId)
        return if (id > 0) Graph.plan.planById(id) else null
    }

    private fun planMissingMsg(a: JSONObject, sessionId: Long): String =
        if (a.optLong("plan_id", 0L) > 0) "计划 id=" + a.optLong("plan_id") + " 不存在（先 plan_query 核对）"
        else "本会话还没绑定专项计划。先用 plan_create 建一个（如「四级备考」），或传 plan_id 指定已有计划。"

    // ---------- plan_create ----------

    private suspend fun planCreate(a: JSONObject, sessionId: Long): ToolExecResult {
        val title = a.optString("title").trim()
        if (title.isEmpty()) return ToolExecResult.fail("计划标题为空")
        val goal = a.optString("goal").trim()
        val projectId = a.optLong("project", 0L).takeIf { it > 0 }
            ?: runCatching { Graph.chat.session(sessionId)?.projectId ?: 0L }.getOrDefault(0L)
        val id = Graph.plan.createPlan(
            title = title, goal = goal, projectId = projectId, originSessionId = sessionId
        )
        Graph.chat.setActivePlan(sessionId, id)
        ToolExecutor.registerUndo(
            UndoEntry(sessionId, "归档刚建的计划「$title」并解绑会话") {
                Graph.plan.archivePlan(id)
                runCatching { Graph.chat.setActivePlan(sessionId, 0L) }
            }
        )
        return ToolExecResult.ok(
            "已创建专项计划「$title」（计划 id=$id，revision=1）并绑定到本会话。" +
                "下一步用 plan_patch 批量添加任务/日程（ops 里 create_todo/create_schedule），" +
                "已有条目用 attach 归组；用户后续在本会话内就能看到这份计划的实时状态。",
            "建计划「$title」"
        )
    }

    // ---------- plan_query ----------

    private suspend fun planQuery(a: JSONObject, sessionId: Long): ToolExecResult {
        val plan = resolvePlan(a, sessionId)
            ?: return ToolExecResult.fail(planMissingMsg(a, sessionId))
        val todos = Graph.plan.planTodosOf(plan.id)
        val schedules = Graph.plan.planSchedulesOf(plan.id)
        val changes = Graph.plan.planChangesOf(plan.id, 5)
        val sb = StringBuilder()
        sb.append("计划#").append(plan.id).append("「").append(plan.title).append("」")
            .append("（rev=").append(plan.revision).append("，状态 ").append(plan.status).append("）")
        if (plan.goal.isNotBlank()) sb.append("\n目标：").append(plan.goal)
        sb.append("\n待办 ").append(todos.size).append(" 条：")
        todos.take(30).forEach { t ->
            val d = if (t.date > 0) t.date.toLocalDate().let { "${it.monthValue}/${it.dayOfMonth}" } else "无日期"
            sb.append("\n- 「").append(t.title).append("」 ").append(d)
                .append(PlanTools.todoRepeatText(t))
                .append(if (t.supervisionEnabled) " [监督]" else "")
                .append(if (t.done) " [已完成]" else "")
                .append("（编号 ").append(t.id).append("）")
        }
        if (todos.size > 30) sb.append("\n…还有 ").append(todos.size - 30).append(" 条待办未列出")
        sb.append("\n日程 ").append(schedules.size).append(" 条：")
        schedules.take(30).forEach { s ->
            val d = s.start.toLocalDate().let { "${it.monthValue}/${it.dayOfMonth}" }
            sb.append("\n- 「").append(s.title).append("」 ").append(d).append(" ")
                .append(AppTime.millisToTime(s.start)).append("-").append(AppTime.millisToTime(s.end))
                .append("（编号 ").append(s.id).append("）")
        }
        if (schedules.size > 30) sb.append("\n…还有 ").append(schedules.size - 30).append(" 条日程未列出")
        if (changes.isNotEmpty()) {
            sb.append("\n最近变更：")
            changes.forEach { c ->
                sb.append("\n- [").append(c.actor).append("] ").append(c.summary)
                    .append("（rev ").append(c.baseRevision).append("→").append(c.newRevision).append("）")
            }
        }
        return ToolExecResult.ok(sb.toString(), "计划「" + plan.title + "」 rev=" + plan.revision)
    }

    // ---------- plan_archive ----------

    private suspend fun planArchive(a: JSONObject, sessionId: Long): ToolExecResult {
        val plan = resolvePlan(a, sessionId)
            ?: return ToolExecResult.fail(planMissingMsg(a, sessionId))
        Graph.plan.archivePlan(plan.id)
        if (sessionActivePlanId(sessionId) == plan.id) Graph.chat.setActivePlan(sessionId, 0L)
        ToolExecutor.registerUndo(
            UndoEntry(sessionId, "恢复计划「" + plan.title + "」为进行中") {
                Graph.db.planDao().setStatus(plan.id, "active", 0L, AppTime.nowMillis())
            }
        )
        return ToolExecResult.ok(
            "已归档计划「" + plan.title + "」：任务与日程已解绑（回到全局计划页，**没有删除任何一条**），" +
                "打卡流水与变更历史完整保留。",
            "归档计划「" + plan.title + "」"
        )
    }

    // ---------- plan_patch ----------

    private suspend fun planPatch(a: JSONObject, sessionId: Long): ToolExecResult {
        val plan = resolvePlan(a, sessionId)
            ?: return ToolExecResult.fail(planMissingMsg(a, sessionId))
        val ops = a.optJSONArray("ops")
            ?: return ToolExecResult.fail("ops 必填：操作数组，如 [{\"op\":\"create_todo\",\"title\":\"背单词\",\"repeat\":\"daily\",\"supervision\":true}]")
        if (ops.length() == 0) return ToolExecResult.fail("ops 是空数组，没有要执行的操作")
        if (ops.length() > 50) return ToolExecResult.fail("单批最多 50 个操作（现在是 ${ops.length()}），请分批")
        val baseRevision = a.optInt("base_revision", plan.revision)
        val clientKey = a.optString("client_key").trim().ifBlank {
            // 缺省幂等键：同会话+同 baseRevision+同 ops 内容 → 模型重发/网络重试不会执行两次
            "auto:$sessionId:$baseRevision:" + Integer.toHexString(ops.toString().hashCode())
        }
        Graph.db.planChangeDao().byClientKey(plan.id, clientKey)?.let {
            return ToolExecResult.ok(
                "这批修改之前已应用过（rev=" + it.newRevision + "），本次未重复执行。\n" + it.summary,
                "批次幂等"
            )
        }
        if (plan.revision != baseRevision) {
            return ToolExecResult.fail(
                "计划已被改到 rev=" + plan.revision + "（你基于 rev=$baseRevision）。" +
                    "先 plan_query 看当前状态再改——可能用户刚在 UI 里动过，别覆盖掉。"
            )
        }

        val results = mutableListOf<String>()
        try {
            Graph.plan.withPlanActor("ai", sessionId) {
                Graph.db.withTransaction {
                    for (i in 0 until ops.length()) {
                        val op = ops.optJSONObject(i)
                            ?: throw IllegalArgumentException("第 ${i + 1} 项不是 JSON 对象")
                        applyOp(op, plan, sessionId, results)
                    }
                }
            }
        } catch (e: IllegalArgumentException) {
            return ToolExecResult.fail(
                "批次已**全部回滚**，没有写入任何修改。原因：" + (e.message ?: "参数有误")
            )
        }
        val newRev = Graph.plan.planById(plan.id)?.revision ?: baseRevision
        // 批次 marker：幂等查询与「这次 AI 改了什么」的凭据（revision 已随各 op 推进，不再额外 +1）
        Graph.db.planChangeDao().insert(
            PlanChange(
                planId = plan.id, sessionId = sessionId, actor = "ai",
                baseRevision = baseRevision, newRevision = newRev,
                summary = "AI 批次变更 " + ops.length() + " 项",
                opsJson = ops.toString(), clientKey = clientKey,
                createdAt = AppTime.nowMillis()
            )
        )
        return ToolExecResult.ok(
            "已应用 " + ops.length() + " 项到计划「" + plan.title + "」（rev $baseRevision→$newRev）：\n" +
                results.joinToString("\n") +
                "\n向用户复述时按上面的实际操作说；新建的条目已带真实 id。",
            "计划变更 " + ops.length() + " 项"
        )
    }

    /** 单个 op 执行。抛 IllegalArgumentException = 本批失败（外层事务整体回滚）。 */
    private suspend fun applyOp(
        op: JSONObject, plan: Plan, sessionId: Long, results: MutableList<String>
    ) {
        when (op.optString("op")) {
            "create_todo" -> {
                val title = op.optString("title").trim()
                require(title.isNotEmpty()) { "create_todo 缺 title" }
                val dayKey = op.optString("date").takeIf { it.isNotBlank() }
                    ?.let {
                        AppTime.dayKeyOf(
                            ToolExecImpls.parseDateTime(it)
                                ?: throw IllegalArgumentException("create_todo「$title」的 date 看不懂：$it")
                        )
                    } ?: AppTime.dayKey(AppTime.today())
                val due = op.optString("due").takeIf { it.isNotBlank() }
                    ?.let {
                        ToolExecImpls.parseDateTime(it)
                            ?: throw IllegalArgumentException("create_todo「$title」的 due 看不懂：$it")
                    } ?: 0L
                val (rec, recErr) = PlanTools.repeatOf(op)
                if (recErr != null) throw IllegalArgumentException(recErr)
                val (tagId, tagErr) = PlanTools.tagIdOf(op)
                if (tagErr != null) throw IllegalArgumentException(tagErr)
                val p = ToolExecImpls.priorityOfOrNull(op)
                var t = Todo(
                    title = title, date = dayKey, due = due, planId = plan.id,
                    priority = p ?: 1,
                    importance = p?.let { io.github.m0use001.planability.data.PriorityMap.importanceOf(it) } ?: -1,
                    urgency = ToolExecImpls.urgencyOfOrNull(op) ?: -1,
                    note = op.optString("note"), place = op.optString("place"),
                    tagId = tagId, labels = op.optString("labels")
                )
                if (rec != null) t = PlanTools.todoWithRepeat(t, rec)
                // v60：监督型重复待办自动生成习惯身份（跨段聚合统计的基础）
                val habitKey = op.optString("habit_key").trim().ifBlank {
                    if (op.optBoolean("supervision", false) && rec?.repeats == true)
                        "h-" + java.util.UUID.randomUUID().toString().take(8)
                    else ""
                }
                if (habitKey.isNotBlank()) t = t.copy(habitKey = habitKey)
                val (sv, svErr) = PlanTools.todoWithSupervision(t, op)
                if (svErr != null) throw IllegalArgumentException(svErr)
                val id = Graph.plan.saveTodo(sv)
                results += "+ 待办「$title」（id=$id）"
            }
            "create_schedule" -> {
                val title = op.optString("title").trim()
                require(title.isNotEmpty()) { "create_schedule 缺 title" }
                val start = ToolExecImpls.parseDateTime(op.optString("start"))
                    ?: throw IllegalArgumentException("create_schedule「$title」的 start 看不懂")
                val end = op.optString("end").takeIf { it.isNotBlank() }
                    ?.let {
                        ToolExecImpls.parseDateTime(it)
                            ?: throw IllegalArgumentException("create_schedule「$title」的 end 看不懂：$it")
                    } ?: (start + 3600_000L)
                val (rec, recErr) = PlanTools.repeatOf(op)
                if (recErr != null) throw IllegalArgumentException(recErr)
                val p = ToolExecImpls.priorityOfOrNull(op)
                val s = Schedule(
                    title = title, start = start, end = maxOf(end, start + 300_000L), planId = plan.id,
                    priority = p ?: 1,
                    importance = p?.let { io.github.m0use001.planability.data.PriorityMap.importanceOf(it) } ?: -1,
                    urgency = ToolExecImpls.urgencyOfOrNull(op) ?: -1,
                    note = op.optString("note"), place = op.optString("place"),
                    repeatRule = rec?.let { io.github.m0use001.planability.data.Recurrence.toScheduleRule(it) } ?: ""
                )
                val id = Graph.plan.saveSchedule(s)
                results += "+ 日程「$title」（id=$id）"
            }
            "update_todo" -> {
                val r = ToolExecImpls.execute(sessionId, "todo_edit", op)
                if (!r.ok) throw IllegalArgumentException(r.payload)
                results += "~ " + r.payload
            }
            "delete_todo" -> {
                val r = ToolExecImpls.execute(sessionId, "todo_delete", op)
                if (!r.ok) throw IllegalArgumentException(r.payload)
                results += "- " + r.payload
            }
            "update_schedule" -> {
                val r = ToolExecImpls.execute(sessionId, "schedule_update", op)
                if (!r.ok) throw IllegalArgumentException(r.payload)
                results += "~ " + r.payload
            }
            "delete_schedule" -> {
                val r = ToolExecImpls.execute(sessionId, "schedule_delete", op)
                if (!r.ok) throw IllegalArgumentException(r.payload)
                results += "- " + r.payload
            }
            "attach" -> {
                val kind = op.optString("kind")
                val ids = op.optJSONArray("ids")
                    ?: throw IllegalArgumentException("attach 需要 ids 数组")
                if (kind != "todo" && kind != "schedule") {
                    throw IllegalArgumentException("attach 的 kind 要 todo 或 schedule")
                }
                for (i in 0 until ids.length()) {
                    val id = ids.optLong(i)
                    val ok = if (kind == "todo") Graph.plan.attachTodoToPlan(id, plan.id)
                    else Graph.plan.attachScheduleToPlan(id, plan.id)
                    if (!ok) throw IllegalArgumentException("attach 的 $kind id=$id 不存在")
                }
                results += "归组 " + ids.length() + " 条" + (if (kind == "todo") "待办" else "日程") + "到本计划"
            }
            "update_plan" -> {
                var p = Graph.plan.planById(plan.id)
                    ?: throw IllegalArgumentException("计划不存在")
                op.optString("title").takeIf { it.isNotBlank() }?.let { p = p.copy(title = it.trim()) }
                if (op.has("goal")) p = p.copy(goal = op.optString("goal"))
                op.optString("status").takeIf { it in setOf("active", "done", "archived") }
                    ?.let { p = p.copy(status = it) }
                Graph.plan.updatePlanMeta(p, "更新计划信息")
                results += "更新计划信息"
            }
            // v60（计划整合 P2）：把多个散段归并成同一习惯——打卡统计自动跨段聚合
            "merge_habit" -> {
                val ids = op.optJSONArray("ids")
                    ?: throw IllegalArgumentException("merge_habit 需要 ids 数组")
                require(ids.length() >= 2) { "merge_habit 至少 2 个 id" }
                val idList = (0 until ids.length()).map { ids.optLong(it) }
                val key = Graph.plan.mergeHabit(idList)
                results += "合并 ${idList.size} 条为同一习惯（key=$key）"
            }
            else -> throw IllegalArgumentException(
                "不支持的 op「" + op.optString("op") + "」。可用：create_todo/update_todo/delete_todo/" +
                    "create_schedule/update_schedule/delete_schedule/attach/update_plan"
            )
        }
    }
}
