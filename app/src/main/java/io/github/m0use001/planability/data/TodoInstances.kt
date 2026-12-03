package io.github.m0use001.planability.data

import io.github.m0use001.planability.core.AppTime
import io.github.m0use001.planability.core.toLocalDate
import java.time.LocalDate

/**
 * **待办实例行模型的纯核心**（2026-11-30 根治重构 · Stage 0）。
 *
 * 背景：旧模型「一条重复待办只有一行，勾完把 date 前进到下一期」+ 4 张 (todoId,date) 流水 +
 * 读时合成显示副本 —— 一份事实拆多份，任意视图/交互组合就对不上（多天打卡反复出 bug 的根）。
 *
 * 新模型（仿日程 [PlanRepo.scheduleOccurrences] 的「系列模板 + 按需物化」范式）：
 * - `todos` 行 = **系列模板**（只管规则，不滚）；
 * - 每个出现日一条**真实实例行**（自带 date/done/percentDone，存 `todo_instances`）；
 * - 读某天 = 物化该天实例 + 直接查实例行（单一来源）；完成 = 改那一天的实例行，不滚。
 *
 * 本文件只放**无 IO 的纯函数**，便于穷举单测（见 TodoInstanceStateTest）钉死不变量：
 * - [materializeDates]：一套规则在某区间应落成哪些天的实例（复用统一 [Recurrence] 引擎）；
 * - [dayRatio]：一天里若干实例的完成率（复用 [TodoProgress.contribution] 唯一权重口径）。
 *
 * 这些纯函数是后续 Stage（DB 物化 / loadDay / 写方）共同依赖的唯一真源——改一处忘一处会立刻在穷举网变红。
 */
object TodoInstances {

    /**
     * 模板在 `[from, to]`（含端点）区间内**应出现的实例日 dayKey 列表**（升序、去重、剔除例外日）。
     *
     * - 非重复（repeatType blank/none）：只在模板自身 `date` 那天出现一次（date<=0 视为未排期→空）；
     * - 重复：用 [Recurrence.parseTodoRule] 解析规则，按锚点（date 优先，否则 createdAt）展开
     *   `[from,to]` 的出现日，再剔除 `excludedDates`；
     * - 已删除(trashed)模板 → 空。
     *
     * 与「旧单行滚期」无关：这里只回答"哪些天该有实例"，不碰 done/percent（那些落到实例行上）。
     */
    fun materializeDates(template: Todo, from: LocalDate, to: LocalDate): List<Long> {
        if (template.trashed) return emptyList()
        if (to.isBefore(from)) return emptyList()
        val rule = template.repeatType.trim().lowercase()
        if (rule.isEmpty() || rule == "none") {
            if (template.date <= 0) return emptyList()
            val d = template.date.toLocalDate()
            return if (!d.isBefore(from) && !d.isAfter(to)) listOf(template.date) else emptyList()
        }
        val rec = Recurrence.parseTodoRule(template)
        if (!rec.repeats) {
            if (template.date <= 0) return emptyList()
            val d = template.date.toLocalDate()
            return if (!d.isBefore(from) && !d.isAfter(to)) listOf(template.date) else emptyList()
        }
        val anchor = (if (template.date > 0) template.date else template.createdAt).toLocalDate()
        val excluded = template.excludedDates.split(",").mapNotNull { it.trim().toLongOrNull() }.toSet()
        return rec.occurrences(anchor, from, to)
            .map { AppTime.dayKey(it) }
            .filter { it !in excluded }
            .distinct()
            .sorted()
    }

    /**
     * 一天的完成率（0f..1f）：`Σ contribution(实例) + extraDone` 除以 `实例数 + extraTotal`，封顶 1。
     *
     * 权重口径**唯一**走 [TodoProgress.contribution]（启用百分比=percent/100，未启用 done→1.0）——
     * 这样「15% 打卡」只算 15%，不再被当满（用户 2026-11-30 定稿）；胶囊填充/首页评分/小组件/日历全用它，
     * 三处口径不再分裂。[extraDone]/[extraTotal] 供小时任务（hourTasks）等额外条目折算，避免调用方各算各的。
     */
    fun dayRatio(
        instances: List<TodoProgressItem>,
        extraDone: Double = 0.0,
        extraTotal: Int = 0,
    ): Float {
        val total = instances.size + extraTotal
        if (total <= 0) return 0f
        val done = instances.sumOf { TodoProgress.contribution(it.done, it.percentDone) } + extraDone
        return (done / total).coerceIn(0.0, 1.0).toFloat()
    }

    /**
     * 模板在某天**是否该出现一个实例**（读某天的成员判定）。
     *
     * - 非重复（none/空）：只有 `date == dayKey` 那天；
     * - 重复：用 [Recurrence.parseTodoRule]，按锚点相位判该天命中（用 [Recurrence.occurrencesSince]
     *   **相位对齐反推**——所以即便模板行已被旧逻辑滚到未来，也能正确反推历史/今天是否命中）；
     * - 剔除 `excludedDates`；截止日之后（非永久）不出现；已删除不出现。
     *
     * 这正是旧 `overdueDayView + byDate + rolledOffBetween` 三路合并的**统一替代**：任何一天同一套判定。
     */
    fun isActiveOn(template: Todo, dayKey: Long): Boolean {
        if (template.trashed) return false
        val rule = template.repeatType.trim().lowercase()
        if (rule.isEmpty() || rule == "none") return template.date == dayKey
        val rec = Recurrence.parseTodoRule(template)
        if (!rec.repeats) return template.date == dayKey
        if (!template.permanent && template.repeatEnd in 1 until dayKey) return false
        // 不许在"任务还不存在"的日子造实例：创建日之前一律不出现（occurrencesSince 会相位反推，
        // 不加这道闸会把创建前的日子也算成命中）。
        if (template.createdAt > 0 && dayKey < AppTime.dayKey(template.createdAt.toLocalDate())) return false
        val excluded = template.excludedDates.split(",").mapNotNull { it.trim().toLongOrNull() }.toSet()
        if (dayKey in excluded) return false
        val anchor = (if (template.date > 0) template.date else template.createdAt).toLocalDate()
        return rec.occurrencesSince(anchor, dayKey.toLocalDate(), dayKey.toLocalDate()).isNotEmpty()
    }

    /**
     * 把「模板 + 那一天的状态」解析成**那一天的实例显示行**（done/percent 来自边表流水）。
     *
     * 关键：实例的完成/进度**只**取当天流水（[doneAt]>0 即完成；[percent] 是当天 percentLog 值，null=无），
     * 不再看模板行上滚动的 done/percentDone —— 一个事实一处来源。非重复待办仍可从模板行兜底取值（历史兼容）。
     * 重复实例的 due/endAt 把模板的"一天内时刻"平移到这一天（时长不变），非重复原样。
     */
    fun resolveDay(template: Todo, dayKey: Long, doneAt: Long, percent: Int?): Todo {
        val d = dayKey.toLocalDate()
        val rule = template.repeatType.trim().lowercase()
        val repeating = !(rule.isEmpty() || rule == "none")
        val timeOf = { ms: Long -> java.time.Instant.ofEpochMilli(ms).atZone(AppTime.zone).toLocalTime() }
        val dur = if (template.endAt > 0 && template.due > 0) template.endAt - template.due else 0L
        val newDue = if (repeating && template.due > 0)
            d.atTime(timeOf(template.due)).atZone(AppTime.zone).toInstant().toEpochMilli()
        else template.due
        val newEnd = when {
            !repeating -> template.endAt
            newDue <= 0 -> 0L
            dur > 0 -> newDue + dur
            else -> newDue + 30L * 60 * 1000
        }
        val done = doneAt > 0 || (!repeating && template.done)
        val doneAtOut = when {
            doneAt > 0 -> doneAt
            !repeating && template.done -> template.doneAt
            else -> 0L
        }
        val percentOut = percent ?: when {
            !repeating -> template.percentDone
            TodoProgress.isEnabled(template.percentDone) -> 0  // 重复且启用百分比：当天默认 0%（不是 -1 停用）
            else -> TodoProgress.DISABLED
        }
        return template.copy(
            date = dayKey,
            due = newDue,
            endAt = newEnd,
            done = done,
            doneAt = doneAtOut,
            percentDone = percentOut,
        )
    }
}
