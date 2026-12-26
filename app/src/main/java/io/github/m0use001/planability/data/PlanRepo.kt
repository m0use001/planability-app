package io.github.m0use001.planability.data

import io.github.m0use001.planability.core.AppTime
import io.github.m0use001.planability.core.toLocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

/** 一次日程出现（重复展开后） */
data class ScheduleOcc(
    val schedule: Schedule,
    val start: Long,
    val end: Long
)

/** 打卡监督统计 */
data class SupervisionStat(
    val checkedToday: Boolean,
    val streak: Int,
    val total: Int,
    val checkedDays: Set<Long>
)

/** v60（计划整合 P2）：习惯分组——同 habitKey 的多段折叠成一行，统计跨段聚合 */
data class HabitGroup(
    val habitKey: String,
    val title: String,
    val todos: List<Todo>,
    val activeTodo: Todo
)

/** 打卡监督总览行（数据中心 + 计划页完成度） */
data class SupervisionOverview(
    val todoId: Long,
    val title: String,
    val checkedToday: Boolean,
    val streak: Int,
    val totalChecked: Int,
    val expectedDays: Int,
    /** v23：按「迟一天扣 25%」加权后的完成率，不是「打过几天 / 应几天」 */
    val rate: Int,
    /** 未完成天数（已过期判定用） */
    val missedDays: Int = 0,
    /** 补交天数 */
    val lateDays: Int = 0
)

/**
 * v23：一条打卡数据趋势（数据中心画折线用）。
 *
 * [points] 是 (dayKey, 数值) 且按日期升序。time 型的「数值」是当天分钟数（见 plottableValue）。
 */
data class CheckinSeries(
    val todoId: Long,
    val title: String,
    val label: String,
    val kind: String,
    val unit: String,
    val points: List<Pair<Long, Double>>
)

/**
 * 全史实例统计（AI data_history 的 todo 口径，2026-12-03 统一）。
 *
 * 旧口径「历史完成率 = 主记录 done 标记数 / 主记录数」在实例模型下**必然失真**：
 * 重复系列的模板行永远不置 done（完成态只落那天流水），于是天天打卡的习惯被算成「未完成」。
 * 这里改为按**实例**统计——应完成 = 区间内 materializeDates 出现的实例日总数，
 * 已完成 = 这些实例日里在 doneLog（唯一完成事实）中命中过的数量，与首页/计划页/日历同源。
 */
data class HistoryStats(
    val series: Int,      // 未删除待办主记录数（重复系列 + 一次性）
    val oneOff: Int,      // 其中非重复
    val repeating: Int,   // 其中重复系列
    val trashed: Int,     // 回收站
    val expected: Int,    // 区间内应完成实例数
    val done: Int,        // 区间内已完成实例数
)

/** 首页某日数据包 */
data class DayBundle(    val date: LocalDate,
    val schedules: List<ScheduleOcc>,
    val todos: List<Todo>,
    val hourTasks: List<HourTask>,
    val events: List<TimelineEvent>,
    val checks: List<SupervisionCheck>,
    val doneCount: Int
) {
    fun checkedOf(todoId: Long, dayKey: Long): Boolean =
        checks.any { it.todoId == todoId && it.date == dayKey }
}

/** 监督账本反推「应完成日」的最大回溯天数（防止老待办一口气造出几百天欠账） */
private const val MAX_LEDGER_LOOKBACK_DAYS = 90L

/** 占位/泛指文案，不是真地点，登记成地点分类前先挡掉（enforce 与清理共用一份） */
private val PLACEHOLDER_NAMES = setOf(
    "未排地点", "未设置地点", "未安排", "-", "—", "地点", "某处", "未命名", "未知", "待定"
)

/**
 * 一条完成流水还原成「那一天」的**已勾选显示副本**：日期/时段挪到流水当天，done=true。
 *
 * 2026-11-07 用户「背单词待办无法删除」根因就在这：删除只是给行打 trashed=1，
 * 完成流水仍在；三个还原点（loadDay / todosOfDay / doneOccurrences）原来不看 trashed，
 * 已删除的待办照样被流水还原成副本 → 它「删了又回来」，而长按删除删的还是那条
 * 已删的同一行 = 纯空操作。所以**已删除的行一律不还原**（此函数对 trashed 直接返回 null）。
 *
 * 调用方仍然要用 `?.let {}`：这里的 null 就是「这条流水不该出现在视图里」。
 */
internal fun completedDayView(live: Todo, log: TodoDoneLog): Todo? {
    if (live.trashed) return null
    val day = log.date.toLocalDate()
    val dur = if (live.endAt > 0 && live.due > 0) live.endAt - live.due else 0L
    val newDue = if (live.due > 0) {
        val time = java.time.Instant.ofEpochMilli(live.due).atZone(AppTime.zone).toLocalTime()
        day.atTime(time).atZone(AppTime.zone).toInstant().toEpochMilli()
    } else 0L
    return live.copy(
        date = log.date,
        done = true,
        doneAt = log.at,
        due = newDue,
        endAt = if (newDue > 0 && dur > 0) newDue + dur else 0L
    )
}

/**
 * 把行日期收回系列范围内（2026-11-19 用户「早已结束的待办突然出现在今天」）。
 *
 * 单行滚期模型里 `date` 代表**当前这一期**。系列有截止（`repeatEnd`）时，`date` 晚于
 * 截止就是非法状态：它不是任何一期，而 `overdueRepeating` / `overdueDayView` 又都以
 * 「系列已结束」为理由把它判死 —— 结果是一条 11/7 就该结束的待办被钉在今天，
 * 既不会滚走也不会消失，天天占着今日视图（用户实测）。
 *
 * 三种写法都能造出这种行：编辑器保存时按「今天」落了 date、长按改期挪到今天、
 * 撤销完成时把「完成流水那天」的显示副本原样写回行。与其在每处各堵一遍（迟早漏一处），
 * 在这里统一收口：`date` 压回 `repeatEnd`，`due`/`endAt` 按同一位移平移
 * （时刻与时长不变，日粒度位移不会引入跨天误差），其余列一个不动。
 *
 * 永久（`permanent`）与无截止（`repeatEnd<=0`）的待办不受影响 —— 没有"系列之外"这回事。
 */
internal fun clampIntoSeries(t: Todo): Todo {
    val end = t.repeatEnd
    if (t.permanent || end <= 0 || t.date <= 0 || t.date <= end) return t
    val shift = end - t.date
    return t.copy(
        date = end,
        due = if (t.due > 0) t.due + shift else 0L,
        endAt = if (t.endAt > 0) t.endAt + shift else 0L
    )
}

class PlanRepo(
    private val db: AppDatabase,
    private val version: MutableVersion,
    private val scope: CoroutineScope
) {
    private val scheduleDao = db.scheduleDao()
    private val todoDao = db.todoDao()
    private val supervisionDao = db.supervisionDao()
    private val checkinDao = db.checkinDao()
    private val percentDao = db.percentLogDao()
    private val doneLogDao = db.doneLogDao()
    private val hourTaskDao = db.hourTaskDao()
    private val eventDao = db.timelineEventDao()
    private val countdownDao = db.countdownDao()
    private val categoryDao = db.categoryDao()
    private val labelColorDao = db.labelColorDao()

    private fun changed() {
        version.bump()
        scope.launch { Graph.achievements.checkAll() }
    }

    // ---------- 日程 ----------

    /** v21：所有日程/待办写入都在这里盖时间戳。
     *  新建（id=0）：createdAt = updatedAt = now；
     *  已有：createdAt 保留原值（旧数据为 0 时补成 now），updatedAt = now。
     *  dump v1 的合并靠这两个字段判新旧，少盖一次就等于「这次改动不存在」。 */
    private fun Schedule.stamped(now: Long): Schedule =
        if (id == 0L) copy(createdAt = now, updatedAt = now)
        else copy(createdAt = if (createdAt > 0) createdAt else now, updatedAt = now)

    private fun Todo.stamped(now: Long): Todo =
        if (id == 0L) copy(createdAt = now, updatedAt = now)
        else copy(createdAt = if (createdAt > 0) createdAt else now, updatedAt = now)

    suspend fun saveSchedule(item: Schedule): Long {
        val isNew = item.id == 0L
        // 2026-10-21：日程**不再与项目挂钩**。事故复盘：课表导入把 13 条课程挂在了
        // 一个（测试用）项目下，用户删项目时整张课表跟着没了。
        // 日历数据是用户自己的，不该由项目容器决定生死——这里统一写 projectId = 0。
        val id = scheduleDao.upsert(item.copy(projectId = 0).stamped(AppTime.nowMillis()))
        // 绑定地名优先（placePoi = 地图选中的 POI 名），没有才退回显示地名
        ensurePlaceCategory(item.placePoi.ifBlank { item.place }, item.lat, item.lng)
        if (isNew) runCatching { XpCenter.add(2) }
        // v59：计划内日程自动留痕（planId>0 才有开销）
        if (item.planId > 0) {
            val old = if (isNew) null else scheduleDao.byId(id)
            traceScheduleChange(old, item.copy(id = id))
        }
        changed()
        return id
    }

    /**
     * 把用到的地点登记进「分类管理 → 地点」（kind=1）。
     *
     * 2026-10-21 用户反馈：在编辑器里新选了「华工国际校区未来技术学院」，
     * 分类管理里却没有这个地点——因为地点只写进了日程的 place 字段，
     * 从没回写到 categories。这里保存日程/待办时顺手补登记，
     * 已有同名条目则只在它缺坐标时补坐标（不覆盖用户改过的名字/颜色）。
     */
    private suspend fun ensurePlaceCategory(place: String, lat: Double, lng: Double) {
        val name = place.trim()
        if (name.isEmpty()) return
        // 导入器/编辑器里的占位文案不是真地点，别登记成分类
        if (name in PLACEHOLDER_NAMES) return
        runCatching {
            val all = categoryDao.byKind(1)
            // ① 已有同名绑定地点：缺坐标时补坐标（不覆盖用户改过的名字/颜色/显示名）
            val existing = all.firstOrNull { it.name == name }
            if (existing != null) {
                if (existing.lat == 0.0 && existing.lng == 0.0 && (lat != 0.0 || lng != 0.0))
                    categoryDao.upsert(existing.copy(lat = lat, lng = lng))
                return@runCatching
            }
            // ② 这个名是某绑定地点下已挂的「显示地名」（如 ◆ 下的 ◆-210）：沿用父地点，
            //    绝不另建成并列顶层地点——这是「AI 用房间号当 place 又造出 ◆-312」的根修（2026-11-24）
            val parent = all.firstOrNull { p -> displayNamesOf(p).any { it == name } }
            if (parent != null) {
                if (parent.lat == 0.0 && parent.lng == 0.0 && (lat != 0.0 || lng != 0.0))
                    categoryDao.upsert(parent.copy(lat = lat, lng = lng))
                return@runCatching
            }
            // ③ 全新地点：建顶层
            categoryDao.upsert(CategoryEntity(name = name, kind = 1, lat = lat, lng = lng))
        }
    }

    suspend fun deleteSchedule(id: Long) {
        scheduleDao.trash(id, AppTime.nowMillis())
        changed()
    }

    suspend fun scheduleById(id: Long): Schedule? = scheduleDao.byId(id)
    suspend fun trashedSchedules(): List<Schedule> = scheduleDao.trashed()
    suspend fun restoreSchedule(id: Long) {
        scheduleDao.restore(id, AppTime.nowMillis())
        changed()
    }

    suspend fun purgeSchedule(id: Long) {
        scheduleDao.delete(id)
        changed()
    }

    suspend fun emptyScheduleTrash() {
        scheduleDao.emptyTrash()
        changed()
    }

    /** 展开重复日程到日期区间（含端点）：统一 Recurrence 引擎 + 例外日跳过 */
    suspend fun scheduleOccurrences(from: LocalDate, to: LocalDate): List<ScheduleOcc> {
        val zone = AppTime.zone
        val rangeStart = from.atStartOfDay(zone).toInstant().toEpochMilli()
        val rangeEnd = to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
        val all = scheduleDao.activeUntil(rangeEnd)
        val result = mutableListOf<ScheduleOcc>()
        for (s in all) {
            val excluded = s.excludedDates.split(",").mapNotNull { it.trim().toLongOrNull() }.toSet()
            val startDt = java.time.Instant.ofEpochMilli(s.start).atZone(zone).toLocalDateTime()
            val dur = (s.end - s.start).coerceAtLeast(0)
            val anchor = startDt.toLocalDate()
            val rec = Recurrence.parseScheduleRule(s.repeatRule)
            val dates = if (rec.repeats) {
                rec.occurrences(anchor, from, to).filter { AppTime.dayKey(it) !in excluded }
            } else {
                listOf(anchor).filter {
                    val occStart = it.atTime(startDt.hour, startDt.minute).atZone(zone).toInstant().toEpochMilli()
                    occStart in rangeStart..rangeEnd
                }
            }
            dates.forEach { d ->
                val occ = d.atTime(startDt.hour, startDt.minute).atZone(zone).toInstant().toEpochMilli()
                if (occ >= s.start) result += ScheduleOcc(s, occ, occ + dur)
            }
        }
        return result.sortedBy { it.start }
    }

    /** 重复日程「仅修改今天」：例外日 + 生成一次性副本，返回副本 id */
    suspend fun excludeScheduleForToday(s: Schedule, date: LocalDate): Long {
        val dayKey = AppTime.dayKey(date)
        val now = AppTime.nowMillis()
        val marks = s.excludedDates.split(",").mapNotNull { it.trim().toLongOrNull() }.toMutableSet()
        marks.add(dayKey)
        scheduleDao.update(s.copy(excludedDates = marks.joinToString(",") { it.toString() }).stamped(now))
        val newId = scheduleDao.upsert(
            s.copy(id = 0, repeatRule = "", excludedDates = "", trashed = false, trashedAt = 0).stamped(now)
        )
        changed()
        return newId
    }

    /** 重复待办「仅修改今天」：例外日 + 一次性副本 */
    suspend fun excludeTodoForToday(t: Todo, date: LocalDate): Long {
        val dayKey = AppTime.dayKey(date)
        val now = AppTime.nowMillis()
        val marks = t.excludedDates.split(",").mapNotNull { it.trim().toLongOrNull() }.toMutableSet()
        marks.add(dayKey)
        todoDao.update(t.copy(excludedDates = marks.joinToString(",") { it.toString() }).stamped(now))
        val newId = todoDao.upsert(
            t.copy(id = 0, date = dayKey, repeatType = "none", excludedDates = "", done = false, doneAt = 0).stamped(now)
        )
        changed()
        return newId
    }

    // ---------- v54.4-P4：单次与系列分开（发生级操作） ----------

    /**
     * 重复待办「仅删这一份」：那天进 excludedDates（**实例模型下不滚模板行**——模板 `date` 是
     * 系列锚点，滚动它会移动整条系列的相位，比原 bug 更糟）。顺带清掉那天万一已有的完成流水/
     * 百分比/监督卡/数据记录（删掉的那一份不该在统计里留痕）。非重复待办「删这一份」= 整条删除。
     */
    suspend fun excludeTodoOccurrence(t: Todo, date: LocalDate) {
        val dayKey = AppTime.dayKey(date)
        val template = todoDao.byId(t.id) ?: return
        if (template.repeatType.isBlank() || template.repeatType == "none") { deleteTodo(template.id); return }
        val now = AppTime.nowMillis()
        val marks = template.excludedDates.split(",").mapNotNull { it.trim().toLongOrNull() }.toMutableSet()
        if (!marks.add(dayKey)) return
        todoDao.update(template.copy(excludedDates = marks.joinToString(",") { it.toString() }).stamped(now))
        clearDayProgress(template.id, date)
        changed()
    }

    /**
     * 重复待办「仅改/仅挪这一份」：那天进 excludedDates + 生成那天的**单次副本**（repeatType=none）。
     * 实例模型下不滚模板行（同上，滚会移动整条系列相位）。副本以「那天已解析的实例」t 为蓝本——
     * `t.date` 已是那天、`due/endAt` 已按那天平移、`done/percent` 反映当天状态，拆出来的就是"这一份"的当前态。
     */
    suspend fun splitTodoOccurrence(t: Todo, date: LocalDate): Long {
        val dayKey = AppTime.dayKey(date)
        val template = todoDao.byId(t.id) ?: return t.id
        if (template.repeatType.isBlank() || template.repeatType == "none") return template.id
        val now = AppTime.nowMillis()
        val marks = template.excludedDates.split(",").mapNotNull { it.trim().toLongOrNull() }.toMutableSet()
        marks.add(dayKey)
        todoDao.update(template.copy(excludedDates = marks.joinToString(",") { it.toString() }).stamped(now))
        // 以"这一天已解析的实例"为蓝本生成单次副本：保留当天完成/进度/时段，只把 id/repeatType 改掉。
        val newId = todoDao.upsert(
            t.copy(
                id = 0, date = dayKey, repeatType = "none", excludedDates = "",
                planId = template.planId, habitKey = template.habitKey,
                done = t.done, doneAt = t.doneAt, percentDone = t.percentDone
            ).stamped(now)
        )
        // 原模板在那天的流水清掉（副本用行状态承载那天）
        clearDayProgress(template.id, date)
        changed()
        return newId
    }

    /** 重复日程「仅删这一份」：那天进例外日（日程场次是规则生成的虚例，无需滚行）。 */
    suspend fun excludeScheduleOccurrence(s: Schedule, date: LocalDate) {
        val dayKey = AppTime.dayKey(date)
        val now = AppTime.nowMillis()
        val marks = s.excludedDates.split(",").mapNotNull { it.trim().toLongOrNull() }.toMutableSet()
        if (!marks.add(dayKey)) return
        scheduleDao.update(s.copy(excludedDates = marks.joinToString(",") { it.toString() }).stamped(now))
        changed()
    }

    /**
     * 日程系列「此条及以后都删」：规则截止改到那天之前一天。
     * 锚点已不早于那天 = 场次全在删除范围内，等价整个系列，直接回收；
     * 已过去的场次不受影响（历史保留在「已过去」视图里）。
     */
    suspend fun endScheduleFrom(s: Schedule, date: LocalDate) {
        val rec = Recurrence.parseScheduleRule(s.repeatRule)
        if (!rec.repeats) return
        val anchor = java.time.Instant.ofEpochMilli(s.start).atZone(AppTime.zone).toLocalDate()
        if (!anchor.isBefore(date)) {
            deleteSchedule(s.id)
            return
        }
        val untilKey = AppTime.dayKey(date) - 86_400_000L
        scheduleDao.update(
            s.copy(repeatRule = Recurrence.toScheduleRule(rec.copy(untilDayKey = untilKey))).stamped(AppTime.nowMillis())
        )
        changed()
    }

    // ---------- 待办 ----------

    suspend fun saveTodo(item: Todo): Long {
        // 同日程：待办也不与项目挂钩（2026-10-21 事故后统一解耦）
        // 2026-11-19：**所有保存的唯一闸口**——日期越过系列截止时一律收回截止日
        // （编辑器保存 / 长按改期 / AI 工具 / 待办导入四条路都从这里过，见 clampIntoSeries）。
        val safe = clampIntoSeries(item)
        val isNew = item.id == 0L
        val id = todoDao.upsert(safe.copy(projectId = 0).stamped(AppTime.nowMillis()))
        ensurePlaceCategory(item.placePoi.ifBlank { item.place }, item.lat, item.lng)
        // v59：计划内待办自动留痕（planId>0 才有开销）
        if (item.planId > 0) {
            val old = if (isNew) null else todoDao.byId(id)
            traceTodoChange(old, item.copy(id = id))
        }
        changed()
        return id
    }

    suspend fun deleteTodo(id: Long) {
        todoDao.trash(id, AppTime.nowMillis())
        changed()
    }

    suspend fun todoById(id: Long): Todo? = todoDao.byId(id)

    /**
     * 百分比进度快捷设置（2026-11-03 用户：首页轻点启用了百分比的待办弹滑条菜单）。
     * 只动 percentDone（0..100），不碰 done——100% 表示「做完了但没打卡」，
     * 勾选/撤销仍走 completeTodo 的滚期与流水路径。changed() 让首页/组件/计划页刷新。
     *
     * 2026-11-04 用户「切到昨天填完完成率，自动填进今天当打卡了」：进度按**视图那天**落账。
     * [dayKey] 由调用方传所看那天的 dayKey；只有「今天」的进度才写回行的 percentDone
     * （行值代表当前期），看历史天调进度只写那天的流水，不许改写今天。
     */
    suspend fun setPercentDone(id: Long, value: Int, dayKey: Long = AppTime.dayKey(AppTime.today())) {
        val t = todoDao.byId(id) ?: return
        val v = value.coerceIn(0, 100)
        // v48.6：百分比**只改进度、永不碰勾选**（浮层文案本来就是「不改变勾选状态」）。
        // 之前把 100% 耦合到 done 上，造成三联事故：①重复待办打卡后原行已滚到下一期，
        // 在今天的显示副本上改 100% 会把**下一期**标成完成；②撤销打卡后 percent 停在 100，
        // 用户觉得"锁死"；③打卡/撤销的联动全走 completeTodo，百分比不该有第二条完成通道。
        val todayKey = AppTime.dayKey(AppTime.today())
        todoDao.update(
            t.copy(
                percentDone = if (dayKey == todayKey) v else t.percentDone,
                updatedAt = AppTime.nowMillis()
            )
        )
        // v48：每次设置百分比都进流水（同日覆盖）——列表/AI 的百分比曲线靠它
        recordPercent(id, v, dayKey)
        changed()
    }

    // ---------- v48：百分比进度流水 ----------

    /**
     * 记一笔百分比（同一天覆盖，dayKey 缺省=今天）。
     * 语义见 [TodoPercentLog]：循环/长期待办按每个打卡日一条，形成「百分比列表」。
     */
    suspend fun recordPercent(todoId: Long, percent: Int, dayKey: Long = AppTime.dayKey(AppTime.today())) {
        val v = percent.coerceIn(0, 100)
        // replace = 删+插同事务（并发写入时 delete/insert 交错会撞唯一索引，真机闪退过）。
        // 流水是辅助数据：写失败只记日志，不能把百分比保存/打卡带崩。
        runCatching {
            percentDao.replace(
                TodoPercentLog(todoId = todoId, date = dayKey, percent = v, at = AppTime.nowMillis())
            )
        }.onFailure { android.util.Log.w("PlanRepo", "percent log 写失败：${it.message}") }
        changed()
    }

    /** 某待办的百分比流水（新→旧） */
    suspend fun percentsOf(todoId: Long, limit: Int = 60): List<TodoPercentLog> =
        percentDao.ofTodo(todoId, limit)

    /** 撤销打卡时删掉那天的百分比流水（与勾选对称） */
    suspend fun dropPercentOfDay(todoId: Long, dayKey: Long) {
        percentDao.deleteOfDay(todoId, dayKey)
        changed()
    }

    suspend fun activeTodos(): List<Todo> = todoDao.active()

    // ---------- v59（2026-11-28 计划整合 P1）：专项计划工作区 ----------
    //
    // 定位：Plan 只是归组/目标/版本元数据，Todo/Schedule 仍是唯一执行实体。
    // 两个硬约束：
    //  ① 归档计划只解绑（items.planId=0），绝不级联删任务（v40 课表事故教训）；
    //  ② 任何 planId>0 的写入都自动留 PlanChange——UI 手动改也记（actor=user），
    //    这是「用户在 UI 改完、AI 下轮不用重新解释」的数据基础。

    private val planDao get() = db.planDao()
    private val planChangeDao get() = db.planChangeDao()

    /** 当前写操作的行为人（默认 user）。AI 工具用 [withPlanActor] 包一层，UI 不用包。 */
    private val planActorLocal = ThreadLocal<Pair<String, Long>?>()

    suspend fun <T> withPlanActor(actor: String, sessionId: Long, block: suspend () -> T): T =
        kotlinx.coroutines.withContext(
            planActorLocal.asContextElement(actor to sessionId)
        ) { block() }

    private fun currentPlanActor(): Pair<String, Long> = planActorLocal.get() ?: ("user" to 0L)

    suspend fun planById(id: Long): Plan? = if (id <= 0) null else planDao.byId(id)
    suspend fun activePlans(): List<Plan> = planDao.active()
    suspend fun allPlans(): List<Plan> = planDao.all()

    /** 计划当前内容（实时读，不是快照——会话面板与 AI 共用这一份） */
    suspend fun planTodosOf(planId: Long): List<Todo> = todoDao.ofPlan(planId)
    suspend fun planSchedulesOf(planId: Long): List<Schedule> = scheduleDao.ofPlan(planId)
    suspend fun planChangesOf(planId: Long, limit: Int = 10): List<PlanChange> =
        planChangeDao.ofPlan(planId, limit)

    suspend fun createPlan(
        title: String,
        goal: String = "",
        projectId: Long = 0,
        originSessionId: Long = 0,
        startDay: Long = 0,
        endDay: Long = 0
    ): Long {
        val now = AppTime.nowMillis()
        val id = planDao.upsert(
            Plan(
                title = title.trim(), goal = goal, projectId = projectId,
                originSessionId = originSessionId, startDay = startDay, endDay = endDay,
                uid = java.util.UUID.randomUUID().toString(), createdAt = now, updatedAt = now
            )
        )
        changed()
        return id
    }

    /** 计划元数据修改（标题/目标/状态）——同样留变更 */
    suspend fun updatePlanMeta(plan: Plan, summary: String) {
        val old = planDao.byId(plan.id) ?: return
        planDao.upsert(plan.copy(updatedAt = AppTime.nowMillis()))
        recordPlanChange(plan.id, summary, "{\"op\":\"update_plan\",\"title\":\"" + plan.title + "\"}", old.revision)
    }

    /**
     * 归档计划：**只解绑，不删任务**。items 的 planId 置 0 后任务回到全局计划页，
     * 打卡流水/历史一条不动。计划本身保留（archived），可回看变更历史。
     */
    suspend fun archivePlan(planId: Long) {
        val plan = planDao.byId(planId) ?: return
        planDao.detachTodos(planId)
        planDao.detachSchedules(planId)
        planDao.setStatus(planId, "archived", AppTime.nowMillis(), AppTime.nowMillis())
        recordPlanChange(planId, "归档计划「" + plan.title + "」（任务已解绑，未删除）",
            "{\"op\":\"archive_plan\"}", plan.revision)
    }

    /** 把既有待办/日程归入计划（历史散计划归组的入口）。幂等：已在本计划的重做无操作。 */
    suspend fun attachTodoToPlan(todoId: Long, planId: Long): Boolean {
        val t = todoDao.byId(todoId) ?: return false
        if (t.planId == planId) return true
        saveTodo(t.copy(planId = planId))
        return true
    }

    suspend fun attachScheduleToPlan(scheduleId: Long, planId: Long): Boolean {
        val s = scheduleDao.byId(scheduleId) ?: return false
        if (s.planId == planId) return true
        saveSchedule(s.copy(planId = planId))
        return true
    }

    /** 记录一条计划变更并推进 revision。opsJson 由调用方给操作明细。 */
    private suspend fun recordPlanChange(planId: Long, summary: String, opsJson: String, baseRevision: Int? = null) {
        val plan = planDao.byId(planId) ?: return
        val (actor, sessionId) = currentPlanActor()
        val base = baseRevision ?: plan.revision
        val next = base + 1
        val now = AppTime.nowMillis()
        planDao.upsert(plan.copy(revision = next, updatedAt = now))
        planChangeDao.insert(
            PlanChange(
                planId = planId, sessionId = sessionId, actor = actor,
                baseRevision = base, newRevision = next, summary = summary,
                opsJson = opsJson, createdAt = now
            )
        )
        changed()
    }

    /** saveTodo/saveSchedule 的自动留痕：只对 planId>0 的项，普通待办零开销。 */
    private suspend fun traceTodoChange(old: Todo?, new: Todo) {
        if (new.planId <= 0) return
        val op = if (old == null) "create_todo" else "update_todo"
        val summary = if (old == null) "新增待办「" + new.title + "」"
        else if (old.title != new.title) "待办「" + old.title + "」改名为「" + new.title + "」"
        else "更新待办「" + new.title + "」"
        val ops = buildString {
            append("{\"op\":\"").append(op).append("\",\"id\":").append(new.id)
            append(",\"title\":\"").append(new.title.replace("\"", "'")).append("\"")
            if (old != null && old.date != new.date) append(",\"date\":").append(new.date)
            if (old != null && old.due != new.due) append(",\"due\":").append(new.due)
            if (old != null && old.supervisionEnabled != new.supervisionEnabled)
                append(",\"supervision\":").append(new.supervisionEnabled)
            append("}")
        }
        recordPlanChange(new.planId, summary, ops)
    }

    private suspend fun traceScheduleChange(old: Schedule?, new: Schedule) {
        if (new.planId <= 0) return
        val op = if (old == null) "create_schedule" else "update_schedule"
        val summary = if (old == null) "新增日程「" + new.title + "」"
        else if (old.title != new.title) "日程「" + old.title + "」改名为「" + new.title + "」"
        else "更新日程「" + new.title + "」"
        val ops = buildString {
            append("{\"op\":\"").append(op).append("\",\"id\":").append(new.id)
            append(",\"title\":\"").append(new.title.replace("\"", "'")).append("\"")
            if (old != null && old.start != new.start) append(",\"start\":").append(new.start)
            append("}")
        }
        recordPlanChange(new.planId, summary, ops)
    }

    /** v58（计划整合 P0）：全部未回收日程（AI 建草稿前对正式表查重用；Long.MAX_VALUE=全部） */
    suspend fun schedulesActiveUntil(rangeEnd: Long): List<Schedule> = scheduleDao.activeUntil(rangeEnd)
    suspend fun scheduleCount(): Int = scheduleDao.count()

    // ---------- v60（2026-11-28 计划整合 P2）：习惯身份与跨段聚合 ----------
    //
    // 痛点：AI 多轮重建/手动复制让「背单词」碎成几个不同 todoId，打卡面板按 todoId
    // 分别显示，历史断续。现在给 todos 加 habitKey，同 key 的多段在统计层合并成一份
    // 账本（历史 SupervisionCheck/CheckinRecord 不动，仍按原 todoId 存）。不建独立
    // habits 表——轻量身份列即可，避免第二套习惯系统。

    /** 习惯分组：把监督待办按 habitKey 折叠。空 key 各自独立（兼容无身份的旧待办）。 */
    suspend fun habitGroups(): List<HabitGroup> {
        val sup = todoDao.supervisionTodos()
        // 空 key 逐条成组；非空 key 合并
        val byKey = sup.groupBy { it.habitKey.ifBlank { "solo-${it.id}" } }
        return byKey.map { (key, todos) ->
            val active = todos.firstOrNull { !it.done && (it.date <= 0 || it.date >= AppTime.dayKey(AppTime.today()) || it.permanent || it.repeatType != "none") }
                ?: todos.first()
            HabitGroup(
                habitKey = if (key.startsWith("solo-")) "" else key,
                title = active.title,
                todos = todos.sortedByDescending { it.updatedAt },
                activeTodo = active
            )
        }.sortedBy { it.title }
    }

    /** 同习惯的全部 Todo（含已完成/归档段，统计用） */
    suspend fun todosOfHabit(habitKey: String): List<Todo> =
        if (habitKey.isBlank()) emptyList() else todoDao.ofHabit(habitKey)

    /**
     * 跨段合并账本：把同 habitKey 的多段 SupervisionCheck/CheckinRecord 按**日期**合并。
     * 同一天多段 → 取最早那次（按时优先）；应打日 = 各段 expectedDays 的并集。
     * 历史流水不重写 todoId，只在统计层合并——既不丢数据也不动存储。
     */
    suspend fun checkinLedgerForHabit(habitKey: String): List<CheckinDay> {
        if (habitKey.isBlank()) return emptyList()
        val todos = todoDao.ofHabit(habitKey)
        if (todos.isEmpty()) return emptyList()
        val today = AppTime.today()
        // 合并 checks: date → 最早 at（按时那段优先）
        val allChecks = todos.flatMap { supervisionDao.ofTodo(it.id) }
        val checkMap = allChecks.groupBy { it.date }
            .mapValues { e -> e.value.minOf { c -> c.at } }
        // records: date → 任一（多段同天取第一条）
        val recMap = todos.flatMap { checkinDao.ofTodo(it.id) }
            .associateBy { it.date }
        // 每天真实进度%（跨段合并，同天取任一）：percent 习惯的「那天真相」
        val pctMap = runCatching {
            todos.flatMap { percentDao.ofTodo(it.id, 2000) }.associate { it.date to it.percent }
        }.getOrDefault(emptyMap())
        // 范围：最早段 origin 到今天
        val originDates = todos.mapNotNull { it.createdAt.takeIf { c -> c > 0 }?.toLocalDate() } +
            allChecks.map { it.date.toLocalDate() } +
            todos.mapNotNull { it.date.takeIf { d -> d > 0 }?.toLocalDate() }
        val origin = originDates.minOrNull() ?: today.minusDays(MAX_LEDGER_LOOKBACK_DAYS)
        val start = maxOf(today.minusDays(MAX_LEDGER_LOOKBACK_DAYS), origin)
        val end = today
        // 任一段 daily/permanent → 按逐日账本；否则按 expectedDays 并集
        val daily = todos.any { it.permanent || it.repeatType == "daily" }
        if (daily) {
            return CheckinLedger.build(start, end, checkMap, recMap, pctMap, AppTime.zone)
        }
        val expected = todos.flatMap {
            CheckinLedger.expectedDays(it, supervisionDao.ofTodo(it.id), today, MAX_LEDGER_LOOKBACK_DAYS)
        }.toSet()
        val keys = (checkMap.keys + recMap.keys + expected).toSortedSet()
        val todayKey = AppTime.dayKey(today)
        return keys.toList().asReversed().map { key ->
            val at = checkMap[key]
            val delay = at?.let { CheckinLedger.delayDays(key, it, AppTime.zone) } ?: 0
            CheckinDay(
                date = key,
                dayNo = java.time.temporal.ChronoUnit.DAYS.between(start, key.toLocalDate()).toInt() + 1,
                state = when {
                    at == null && key == todayKey -> CheckinDay.PENDING
                    at == null -> CheckinDay.MISSED
                    delay > 0 -> CheckinDay.LATE
                    else -> CheckinDay.DONE
                },
                delayDays = delay,
                credit = if (at == null) 0 else CheckinLedger.credit(delay),
                record = recMap[key],
                percent = pctMap[key]
            )
        }
    }

    /** 设习惯身份（单条）。merge 操作的底层。 */
    suspend fun assignHabitKey(todoId: Long, habitKey: String) {
        todoDao.setHabitKey(todoId, habitKey, AppTime.nowMillis())
        changed()
    }

    /**
     * 合并多个待办成同一习惯：生成共享 key 写到各 todo。用户/AI 显式确认才调
     * （不按标题猜）。历史打卡不动；之后统计层自动跨段聚合。
     */
    suspend fun mergeHabit(todoIds: List<Long>): String {
        require(todoIds.isNotEmpty()) { "mergeHabit 至少一个 id" }
        val key = "h-" + java.util.UUID.randomUUID().toString().take(8)
        val now = AppTime.nowMillis()
        todoIds.forEach { todoDao.setHabitKey(it, key, now) }
        changed()
        return key
    }
    suspend fun todoCount(): Int = todoDao.count()
    suspend fun todoDoneCount(): Int = todoDao.doneCount()

    /**
     * 全史实例统计（AI data_history todo 分支的唯一口径）。见 [HistoryStats]。
     *
     * 应完成日一律用 [TodoInstances.materializeDates]（与某天视图/日历同引擎，含 excludedDates/相位/截止），
     * 完成日一律取 doneLog（completeTodo/setDayProgress/backfill 都写它，undo 都删它 = 唯一完成事实）。
     * 跨全部未删除待办、封顶 [lookbackDays] 天，聚合 expected/done；完成率交给调用方算，避免再分裂。
     */
    suspend fun historyStats(lookbackDays: Int = 365): HistoryStats {
        val today = AppTime.today()
        val span = lookbackDays.coerceIn(1, 3650)
        val from = today.minusDays((span - 1).toLong())
        val fromKey = AppTime.dayKey(from)
        val todayKey = AppTime.dayKey(today)
        val all = todoDao.all()
        val live = all.filter { !it.trashed }
        val oneOffCount = live.count { it.repeatType.isBlank() || it.repeatType == "none" }
        val doneByTodo = doneLogDao.between(fromKey, todayKey)
            .groupBy { it.todoId }
            .mapValues { e -> e.value.map { it.date }.toSet() }
        var expected = 0
        var done = 0
        for (t in live) {
            val days = TodoInstances.materializeDates(t, from, today)
            if (days.isEmpty()) continue
            expected += days.size
            doneByTodo[t.id]?.let { ds -> done += days.count { it in ds } }
        }
        return HistoryStats(
            series = live.size,
            oneOff = oneOffCount,
            repeating = live.size - oneOffCount,
            trashed = all.size - live.size,
            expected = expected,
            done = done,
        )
    }

    /**
     * 「某天」的待办视图（提醒排程 / 今日与多天总览组件 / 编辑器冲突检查用）。
     * 2026-11-03 与 [loadDay] 对齐为同一口径（此前只按 date 精确匹配，同为
     * 「漏勾即消失」的洞——小组件统计不含欠账、欠账的当天提醒不响）：
     * ①当日列表（excludedDates 例外剔除——此前 todosOfDay 不滤例外，例外日也会提醒）；
     * ②当日完成流水还原的显示副本（今天勾过的滚期件此前计入不了 done）；
     * ③过期未勾重复待办、今天命中相位的显示副本（见 [overdueDayView]）。
     */
    suspend fun todosOfDay(dayKey: Long): List<Todo> = dayInstances(dayKey)

    /**
     * 某区间内每一天的实例行（按天展开；供计划页「7天/30天/全部」分组折叠用）。
     * 逐天复用 [dayInstances] 的同一套判定（isActiveOn + resolveDay + 当天流水），
     * 所以和首页/打卡完全同源。区间由调用方控制（计划页 all 用 90 天窗口，避免撑爆）。
     */
    suspend fun todosBetween(fromDayKey: Long, toDayKey: Long): List<Todo> {
        if (toDayKey < fromDayKey) return emptyList()
        val out = ArrayList<Todo>()
        var d = fromDayKey.toLocalDate()
        val end = toDayKey.toLocalDate()
        var guard = 0
        while (!d.isAfter(end) && guard < 400) {
            out += dayInstances(AppTime.dayKey(d))
            d = d.plusDays(1); guard++
        }
        return out
    }
    suspend fun trashedTodos(): List<Todo> = todoDao.trashed()
    suspend fun restoreTodo(id: Long) {
        todoDao.restore(id, AppTime.nowMillis())
        changed()
    }

    suspend fun purgeTodo(id: Long) {
        supervisionDao.deleteOfTodo(id)
        checkinDao.deleteOfTodo(id)
        todoDao.delete(id)
        changed()
    }

    suspend fun emptyTodoTrash() {
        todoDao.emptyTrash()
        changed()
    }

    /**
     * 勾选完成：重复待办按周期滚动生成下一期并记录完成流水；
     * 开启打卡监督的同时记一笔打卡。
     */
    suspend fun completeTodo(todo: Todo, onDate: LocalDate): Todo? {
        val now = AppTime.nowMillis()
        val dayKey = AppTime.dayKey(onDate)
        if (todo.done) {
            // 取消勾选 = 撤销那次打卡：按打卡发生的那天删（不是按今天），
            // 否则昨天打的卡今天取消，昨天的连续天数/数据记录会赖着不走。
            // 2026-12-11 根修（用户「未设置时间的待办没法撤回」+库取证 todo115）：
            // 打卡流水记在 **selectedDate** 名下（completeTodo(dayKey=onDate)），
            // 而 doneAt 是**挂钟时刻**——今天在昨天的视图里打卡（未设置时间的待办
            // 在旧日期视图补卡），doneAt=今天、流水=昨天，按 doneAt 删=删错天=撤销永远无效。
            // 视图副本（resolveDay/completedDayView）的 date 就是被打卡那天，**优先按它删**；
            // date 缺失才退回 doneAt/onDate 旧启发。
            val undoDay = when {
                todo.date > 0 -> todo.date.toLocalDate()
                todo.doneAt > 0 -> java.time.Instant.ofEpochMilli(todo.doneAt).atZone(AppTime.zone).toLocalDate()
                else -> onDate
            }
            val undoKey = AppTime.dayKey(undoDay)
            if (todo.supervisionEnabled) {
                supervisionDao.deleteCheck(todo.id, undoKey)
            }
            // 2026-10-29：完成流水与勾选对称——不删的话撤销后「已完成」条目还挂着，
            // 再勾一次又插一条，同一天同一件事变成两条流水。
            doneLogDao.deleteOfDay(todo.id, undoKey)
            // 2026-11-14：数据记录与百分比流水**无条件**撤。原来挂在传入快照的
            // dataRecordEnabled / percentDone 上——开关后来被关掉、或快照是旧值时，
            // 那天的记录就赖着不走：浮层「改记录数据」与 AI 在没开数据记录的待办上
            // 仍看得到记录（用户实测「我没开数据记录，却让我记录数据」）。删除幂等。
            checkinDao.deleteOfDay(todo.id, undoKey)
            percentDao.deleteOfDay(todo.id, undoKey)
            // 滚期型待办撤销时，调用方传进来的是「那一天的显示副本」（date=那天、due 按那天算），
            // 这里整体写回 = 原行被拉回那一天并恢复未完成 —— 正是"撤销滚期"。
            // 2026-11-14：行上百分比一并**清空**（TodoProgress.undoRollbackPercent）——
            // 用户定稿「撤销打卡后百分比与胶囊都要清空」：撤销后留个 80% 的填充分不清
            // 是撤销成功还是没生效（时间轴暗色没了、胶囊却还填着）。未启用（-1）原样。
            // 2026-11-30 根治重构：模板行不再滚动。撤销 = 只删那天的流水（上面已删）。
            // 非重复待办仍需把行上 done 翻回（行即实例）；重复模板行保持不动，那天完成态由流水决定。
            if (todo.repeatType == "none" || todo.repeatType.isBlank()) {
                todoDao.update(
                    todo.copy(
                        done = false, doneAt = 0,
                        percentDone = TodoProgress.undoRollbackPercent(todo.percentDone)
                    ).stamped(now)
                )
            }
            changed()
            return todoDao.byId(todo.id)
        }
        // 2026-12-02：percent 习惯的「打卡」必须带真实进度，**禁止 0%**（0% 打卡没意义且会污染当天进度）。
        // 未开百分比(-1)不受限；这里只兜底挡住「开了百分比但进度≤0」的打卡（UI 也置灰按钮）。
        if (TodoProgress.isEnabled(todo.percentDone) && todo.percentDone <= 0) {
            return todoDao.byId(todo.id)
        }
        // 2026-11-04 幂等（用户「点一下出现一个一模一样的待办」）：同 (todoId, dayKey)
        // 只留一条完成流水——欠账副本（overdueDayView）完成时会再走一遍这条路径，
        // 重复点按/多端重放会在同一天堆叠 N 条一模一样的流水，视图上就是一排复制体。
        doneLogDao.deleteOfDay(todo.id, dayKey)
        doneLogDao.insert(TodoDoneLog(todoId = todo.id, title = todo.title, date = dayKey, at = now))
        // v48：**每个打卡日记录当天百分比**（循环/长期待办的核心诉求）——
        // 启用百分比的待办打卡时把当天值落流水（同一天覆盖）；未启用（-1）不记。
        // replace = 事务内删+插：与 setPercentDone 并发（浮层"打卡并记录"）也不会撞唯一索引。
        // 兜底 runCatching：流水是辅助数据，写失败也不能把打卡带崩（曾因此闪退）。
        if (TodoProgress.isEnabled(todo.percentDone)) {
            runCatching {
                // 2026-11-30「设 15% 打卡后显示 0%」根修：打卡**不该覆盖当天已设好的百分比流水**。
                // 浮层是「先 setPercentDone(所选天,15) 再打卡」；打卡若拿行上旧值（且滚期会把行
                // percentDone 归零，见本函数下方 rolledPercent）回写当日流水，就把刚设的 15% 冲成 0%。
                // 当天已有值就保留，绝不覆盖。
                val exists = percentDao.ofDay(dayKey).any { it.todoId == todo.id }
                if (!exists) {
                    percentDao.replace(TodoPercentLog(todoId = todo.id, date = dayKey, percent = todo.percentDone, at = now))
                }
            }
        }
        runCatching { XpCenter.add(3) }
        if (todo.supervisionEnabled) {
            val exists = supervisionDao.ofTodo(todo.id).any { it.date == dayKey }
            if (!exists) supervisionDao.insert(SupervisionCheck(todoId = todo.id, date = dayKey, at = now))
            // v22：零输入格式（time）在这里直接落库，不等 UI 弹框；
            // 需手填的格式由 UI 录完调 addCheckin（判据 CheckinKind.needsInput）
            if (todo.dataRecordEnabled && !CheckinKind.needsInput(todo.dataRecordKind)) {
                checkinDao.deleteOfDay(todo.id, dayKey)
                checkinDao.insert(CheckinFormat.blank(todo, dayKey, now))
            }
        }
        // 2026-11-30 根治重构：**不再滚期**。完成只写当天流水（doneLog/percent/supervision 上面已写），
        // 模板行 date/done 不再前进；非重复待办才直接在行上置 done。
        if (todo.repeatType == "none" || todo.repeatType.isBlank()) {
            todoDao.update(todo.copy(done = true, doneAt = now).stamped(now))
        }
        changed()
        return todoDao.byId(todo.id)
    }

    /** 打卡监督统计（连续天数等） */
    /** v54.4 打卡面板用：所有开监督的待办（DAO 本有此查询，补一个仓库包装） */
    suspend fun supervisionTodos(): List<Todo> = todoDao.supervisionTodos()

    suspend fun supervisionStat(todoId: Long): SupervisionStat {
        val checks = supervisionDao.ofTodo(todoId)
        val days = checks.map { it.date }.toSortedSet()
        val today = AppTime.dayKey(AppTime.today())
        val checkedToday = days.contains(today)
        var streak = 0
        var cursor = if (checkedToday) AppTime.today() else AppTime.today().minusDays(1)
        while (days.contains(AppTime.dayKey(cursor))) {
            streak++
            cursor = cursor.minusDays(1)
        }
        return SupervisionStat(checkedToday, streak, days.size, days.toSet())
    }

    /**
     * 「撤销某天」的唯一入口（2026-11-14 统一，原三处 UI 各自 removeCheckin + toggleCheck 已废）。
     *
     * 旧写法有三个洞（打卡面板 / 计划页已过期 / 编辑器补交弹窗同犯）：
     * ①`toggleCheck` 是**切换**——那天没有监督卡时「撤销」反而打出一张卡（撤销变打卡）；
     * ②计划页那处连监督开关都不判，没开监督的待办也会被写/删卡；
     * ③三处都不碰 done 与完成流水——那天真的勾过（completeTodo 打的卡），撤销后
     *   时间轴那块仍暗着、胶囊仍有勾、完成率仍算完成（用户视角「撤销没生效」）。
     *
     * 现在统一：该天有完成流水 → 还原那天的显示副本走 [completeTodo] 撤销分支
     * （done/完成流水/监督卡/数据记录/百分比流水一体撤）；纯补交卡（没勾过）→ 只撤
     * 监督卡与数据记录——百分比流水不是补交写的，不连带删。
     */
    suspend fun undoCheckinDay(todoId: Long, date: LocalDate) {
        val dayKey = AppTime.dayKey(date)
        val t = todoDao.byId(todoId) ?: return
        val log = doneLogDao.byDate(dayKey).firstOrNull { it.todoId == todoId }
        if (log != null && !t.trashed) {
            completedDayView(t, log)?.let { completeTodo(it, date) }
            return
        }
        supervisionDao.deleteCheck(todoId, dayKey)
        checkinDao.deleteOfDay(todoId, dayKey)
        changed()
    }

    // ---------- v23：账本（缺卡 / 补交 / 加权完成率） ----------

    /**
     * 统计区间：起点取「首次打卡日」与「待办开始日」的较早者，终点取今天与重复截止的较早者。
     *
     * 为什么终点要卡重复截止：已经到期的重复待办不该再往后累计缺卡，
     * 否则一个 7 月截止的待办在 10 月会显示"欠了 90 天"，全是废话。
     */
    private fun ledgerRange(todo: Todo, firstCheck: Long?): Pair<LocalDate, LocalDate> =
        // 2026-12-14：口径提纯进 CheckinLedger.range（纯函数、有单测）。
        // 开始日在未来且无打卡史 → start>end → build 出空账本；
        // 以前这里 maxOf(start, end) 把终点抬回未来，凭空造出还没到的天并判 MISSED=「欠1天」。
        CheckinLedger.range(todo, firstCheck, AppTime.today())

    /**
     * 逐日账本。常驻或每天重复的监督待办逐日列全；其他重复频率按**重复规则反推应完成日**
     * （2026-10-29 改：原来只列"有记录的那几天"，weekly 这类永远造不出 MISSED，
     * 「过期 N」对它们恒为 0 —— 用户实测就是"过期机制没用"）。
     *
     * 反推口径：`Recurrence.occurrencesSince` 相位对齐往回枚举，起点取
     * max(今天−90 天, 创建日, 首次打卡日) —— 不早于待办存在之前、也不无限往前造欠账；
     * 截止到 `repeatEnd`（规则自身 until）。今天没打且是应完成日 → PENDING 不算欠账
     * （与 [CheckinLedger.build] 同口径）。
     */
    suspend fun checkinLedger(todo: Todo): List<CheckinDay> {
        val checks = supervisionDao.ofTodo(todo.id)
        if (checks.isEmpty() && todo.date <= 0) return emptyList()
        val checkMap = checks.associate { it.date to it.at }
        val recMap = checkinDao.ofTodo(todo.id).associateBy { it.date }
        // 每天真实进度%：percent 习惯的「那天真相」就是它（优先于迟到信用分展示，两处才一致）
        val pctMap = runCatching { percentDao.ofTodo(todo.id, 2000).associate { it.date to it.percent } }
            .getOrDefault(emptyMap())
        val (start, end) = ledgerRange(todo, checks.minOfOrNull { it.date })
        val daily = todo.permanent || todo.repeatType == "daily"
        if (daily) {
            return CheckinLedger.build(start, end, checkMap, recMap, pctMap, AppTime.zone)
        }
        val expected = expectedDays(todo, checks)
        // 各行：应完成日 ∪ 实际有记录的日子
        val keys = (checkMap.keys + recMap.keys + expected).toSortedSet()
        val todayKey = AppTime.dayKey(AppTime.today())
        return keys.toList().asReversed().map { key ->
            val at = checkMap[key]
            val delay = at?.let { CheckinLedger.delayDays(key, it, AppTime.zone) } ?: 0
            CheckinDay(
                date = key,
                dayNo = java.time.temporal.ChronoUnit.DAYS.between(start, key.toLocalDate()).toInt() + 1,
                state = when {
                    // 今天还没过完，不算欠
                    at == null && key == todayKey -> CheckinDay.PENDING
                    at == null -> CheckinDay.MISSED
                    delay > 0 -> CheckinDay.LATE
                    else -> CheckinDay.DONE
                },
                delayDays = delay,
                credit = if (at == null) 0 else CheckinLedger.credit(delay),
                record = recMap[key],
                percent = pctMap[key]
            )
        }
    }

    /** 非逐日重复待办的应完成日集合 —— 口径在 [CheckinLedger.expectedDays]（纯函数、有单测） */
    private fun expectedDays(todo: Todo, checks: List<SupervisionCheck>): Set<Long> =
        CheckinLedger.expectedDays(todo, checks, AppTime.today(), MAX_LEDGER_LOOKBACK_DAYS)

    /** 批量取账本（已过期列表用），按缺卡数倒序 */
    suspend fun checkinLedgers(todos: List<Todo>): List<Pair<Todo, List<CheckinDay>>> =
        todos.mapNotNull { t -> checkinLedger(t).takeIf { it.isNotEmpty() }?.let { t to it } }

    /** 补交某一天：打卡 + 可选载荷。at 一律记实际提交时刻 → 延迟天数自动算出来 */
    suspend fun backfillCheck(
        todoId: Long,
        date: LocalDate,
        record: CheckinRecord? = null,
        at: Long = AppTime.nowMillis()
    ) {
        val dayKey = AppTime.dayKey(date)
        supervisionDao.deleteCheck(todoId, dayKey)
        supervisionDao.insert(SupervisionCheck(todoId = todoId, date = dayKey, at = at))
        record?.let {
            checkinDao.deleteOfDay(todoId, dayKey)
            checkinDao.insert(it.copy(todoId = todoId, date = dayKey, at = at))
        }
        // 2026-12-02：percent 习惯的「补交」也要记当天进度%——否则进度掉 0/回退成迟到信用分，
        // 首页与计划页两处不一致。取「那天已有进度」优先，否则用当前行上的进度；≤0 不写（禁止 0%）。
        val t = todoDao.byId(todoId)
        if (t != null && TodoProgress.isEnabled(t.percentDone)) {
            val existing = runCatching {
                percentDao.ofTodo(todoId, 2000).firstOrNull { it.date == dayKey }?.percent
            }.getOrNull()
            val pct = existing ?: t.percentDone
            if (pct > 0) runCatching {
                percentDao.replace(TodoPercentLog(todoId = todoId, date = dayKey, percent = pct, at = at))
            }
        }
        changed()
    }

    /**
     * 2026-12-03 简化（用户「这就一列表的事」）：percent 习惯的「某天」只用一个进度%表达。
     * 设某天进度并算完成（>0）；≤0 视为未打卡 → 转 [clearDayProgress]（禁止 0%）。
     * 不再走"补交/数据记录/迟到信用分"那套。首页/计划页/统计都读同一份 percentLog，天然一致。
     */
    suspend fun setDayProgress(todoId: Long, date: LocalDate, percent: Int) {
        val p = percent.coerceIn(0, 100)
        if (p <= 0) { clearDayProgress(todoId, date); return }
        val dayKey = AppTime.dayKey(date)
        val now = AppTime.nowMillis()
        val t = todoDao.byId(todoId) ?: return
        doneLogDao.deleteOfDay(todoId, dayKey)
        doneLogDao.insert(TodoDoneLog(todoId = todoId, title = t.title, date = dayKey, at = now))
        runCatching { percentDao.replace(TodoPercentLog(todoId = todoId, date = dayKey, percent = p, at = now)) }
        if (t.supervisionEnabled) {
            supervisionDao.deleteCheck(todoId, dayKey)
            supervisionDao.insert(SupervisionCheck(todoId = todoId, date = dayKey, at = now))
        }
        changed()
    }

    /** percent 习惯：清掉某天（完成流水 + 百分比 + 监督卡 + 数据记录）；非重复行若正好是这天也复位。 */
    suspend fun clearDayProgress(todoId: Long, date: LocalDate) {
        val dayKey = AppTime.dayKey(date)
        val now = AppTime.nowMillis()
        val t = todoDao.byId(todoId) ?: return
        doneLogDao.deleteOfDay(todoId, dayKey)
        percentDao.deleteOfDay(todoId, dayKey)
        supervisionDao.deleteCheck(todoId, dayKey)
        checkinDao.deleteOfDay(todoId, dayKey)
        if ((t.repeatType == "none" || t.repeatType.isBlank()) && t.date == dayKey && t.done) {
            todoDao.update(
                t.copy(done = false, doneAt = 0, percentDone = TodoProgress.undoRollbackPercent(t.percentDone)).stamped(now)
            )
        }
        changed()
    }

    /** 某天已有记录（补交预填用） */
    suspend fun checkinOn(todoId: Long, date: LocalDate): CheckinRecord? =
        checkinDao.ofTodo(todoId).firstOrNull { it.date == AppTime.dayKey(date) }

    /**
     * 数据中心趋势用：每个开了数据记录的待办 → 一串 (dayKey, 值)。
     *
     * 只给能画成折线的格式（时间/数值/计数）；短文本和多选没有"量纲"，
     * 强行折线只会画出一堆噪声，那两类仍在编辑器/已过期里看原文。
     */
    suspend fun checkinSeries(): List<CheckinSeries> {
        val ids = checkinDao.todoIds()
        if (ids.isEmpty()) return emptyList()
        return ids.mapNotNull { id ->
            val t = todoDao.byId(id) ?: return@mapNotNull null
            if (t.trashed || !t.dataRecordEnabled) return@mapNotNull null
            val rs = CheckinFormat.sortForDisplay(checkinDao.ofTodo(id))
            val kind = t.dataRecordKind.ifBlank { CheckinKind.TIME }
            if (!isPlottable(kind)) return@mapNotNull null
            val pts = rs.mapNotNull { r ->
                val v = plottableValue(r, kind) ?: return@mapNotNull null
                r.date to v
            }.sortedBy { it.first }
            if (pts.size < 2) return@mapNotNull null   // 一个点画不出趋势
            CheckinSeries(
                todoId = id,
                title = t.title,
                label = t.dataRecordLabel,
                kind = kind,
                unit = t.dataRecordUnit,
                points = pts
            )
        }.sortedBy { it.title }
    }

    /** 能画折线的格式 */
    private fun isPlottable(kind: String): Boolean =
        kind == CheckinKind.TIME || kind == CheckinKind.NUMBER || kind == CheckinKind.COUNT

    /**
     * 折线用的数值。
     * time 型换算成「当天分钟数」—— 否则 08:00 和 20:00 之间没有可比的轴，
     * 而且跨天后的小时数会自己往回跳（23:59 → 00:01），折线会画出一根尖刺。
     */
    private fun plottableValue(r: CheckinRecord, kind: String): Double? = when (kind) {
        CheckinKind.TIME -> {
            val at = r.at
            if (at <= 0) null else {
                val z = java.time.Instant.ofEpochMilli(at).atZone(AppTime.zone).toLocalTime()
                z.hour * 60 + z.minute + z.second / 60.0
            }
        }
        CheckinKind.NUMBER, CheckinKind.COUNT -> r.numValue
        else -> null
    }

    // ---------- v22：打卡数据记录 ----------

    suspend fun checkinsOf(todoId: Long): List<CheckinRecord> =
        CheckinFormat.sortForDisplay(checkinDao.ofTodo(todoId))

    /** 一天一条：先删同天再插。否则重复打卡（改完数据再保存一次）会叠出两行，统计就重了。 */
    suspend fun addCheckin(record: CheckinRecord) {
        checkinDao.deleteOfDay(record.todoId, record.date)
        checkinDao.insert(record)
        changed()
    }

    suspend fun removeCheckin(todoId: Long, dayKey: Long) {
        checkinDao.deleteOfDay(todoId, dayKey)
        changed()
    }

    /**
     * 开了数据记录且真有记录的待办 → (待办, 记录)，按记录条数倒序。
     * 给 AI 的 chip 与 data_history 共用同一份取数，避免两处口径漂移。
     */
    suspend fun checkinPairs(limitPerTodo: Int = 14): List<Pair<Todo, List<CheckinRecord>>> {
        val ids = checkinDao.todoIds()
        if (ids.isEmpty()) return emptyList()
        // 待办可能已被删（记录还在），或用户关了数据记录 —— 两种都不该出现在 AI 视野里
        val todos = ids.mapNotNull { todoDao.byId(it) }.filter { !it.trashed && it.dataRecordEnabled }
        if (todos.isEmpty()) return emptyList()
        val byTodo = checkinDao.ofTodos(todos.map { it.id }).groupBy { it.todoId }
        return todos.mapNotNull { t ->
            val rs = byTodo[t.id].orEmpty()
            if (rs.isEmpty()) null else t to CheckinFormat.sortForDisplay(rs.take(limitPerTodo))
        }.sortedByDescending { it.second.size }
    }

    /** 打卡监督总览：所有开启监督的待办的连续/累计/完成度（数据中心 + 计划页用） */
    suspend fun supervisionOverview(): List<SupervisionOverview> {
        val today = AppTime.today()
        return todoDao.supervisionTodos().map { t ->
            val days = supervisionDao.ofTodo(t.id).map { it.date }.toSortedSet()
            val streak = run {
                var s = 0
                var cursor = if (days.contains(AppTime.dayKey(today))) today else today.minusDays(1)
                while (days.contains(AppTime.dayKey(cursor))) {
                    s++
                    cursor = cursor.minusDays(1)
                }
                s
            }
            // 统计起点：首次打卡日 / 待办开始日 的较早者；终点：今天与截止的较早者
            val start = days.firstOrNull()?.toLocalDate()
                ?: (if (t.date > 0) t.date.toLocalDate() else today)
            val end = if (t.repeatEnd > 0 && !t.permanent) {
                minOf(today, t.repeatEnd.toLocalDate())
            } else today
            val expected = ChronoUnit.DAYS.between(start, end).toInt() + 1
            val total = days.size
            // v23：完成率改成「迟一天扣 25 分」的加权分，而不是「打过几天 / 应几天」。
            // 老数据 at=0 按 0 天延迟算，结果与旧口径一致 —— 只有真补交过的才会掉分。
            val ledger = CheckinLedger.build(
                start, end,
                supervisionDao.ofTodo(t.id).associate { it.date to it.at },
                emptyMap(), emptyMap(), AppTime.zone
            )
            SupervisionOverview(
                todoId = t.id, title = t.title,
                checkedToday = days.contains(AppTime.dayKey(today)),
                streak = streak, totalChecked = total,
                expectedDays = expected.coerceAtLeast(1),
                rate = CheckinLedger.rate(ledger),
                missedDays = CheckinLedger.missedCount(ledger),
                lateDays = CheckinLedger.lateCount(ledger)
            )
        }.sortedByDescending { it.rate }
    }

    suspend fun doneLogs(from: LocalDate, to: LocalDate): List<TodoDoneLog> =
        doneLogDao.between(AppTime.dayKey(from), AppTime.dayKey(to))

    suspend fun doneCountOn(dayKey: Long): Int = doneLogDao.countOn(dayKey)

    // ---------- 整点任务 / 自由事件 ----------

    suspend fun hourTasksOf(dayKey: Long): List<HourTask> = hourTaskDao.byDate(dayKey)
    suspend fun saveHourTask(item: HourTask) {
        hourTaskDao.upsert(item)
        changed()
    }

    suspend fun toggleHourTask(item: HourTask) {
        hourTaskDao.upsert(item.copy(done = !item.done))
        changed()
    }

    suspend fun deleteHourTask(id: Long) {
        hourTaskDao.delete(id)
        changed()
    }

    suspend fun eventsOf(dayKey: Long): List<TimelineEvent> = eventDao.byDate(dayKey)
    suspend fun saveEvent(item: TimelineEvent) {
        eventDao.upsert(item)
        changed()
    }

    suspend fun deleteEvent(id: Long) {
        eventDao.delete(id)
        changed()
    }

    // ---------- 倒数日 ----------

    /** 按下一次目标日排序（每周几型取本/下周该日） */
    suspend fun countdowns(): List<Countdown> {
        val today = AppTime.today()
        return countdownDao.allOrdered().sortedBy { it.nextDate(today) }
    }
    suspend fun saveCountdown(item: Countdown) {
        countdownDao.upsert(item)
        changed()
    }

    suspend fun deleteCountdown(id: Long) {
        countdownDao.delete(id)
        changed()
    }

    /**
     * 把现有日程/待办里的地点一次性登记进「分类管理 → 地点」。
     *
     * 用于 2026-10-21 之前的存量数据：那时地点只存在 place 字段里，
     * 用户在编辑器里新选的地点不会出现在分类管理。
     */
    suspend fun backfillPlaceCategories() {
        val places = LinkedHashMap<String, Pair<Double, Double>>()
        runCatching {
            scheduleDao.all().filter { !it.trashed && (it.place.isNotBlank() || it.placePoi.isNotBlank()) }.forEach {
                val name = it.placePoi.ifBlank { it.place }.trim()
                if (name.isNotEmpty()) places.putIfAbsent(name, it.lat to it.lng)
            }
            todoDao.all().filter { !it.trashed && (it.place.isNotBlank() || it.placePoi.isNotBlank()) }.forEach {
                val name = it.placePoi.ifBlank { it.place }.trim()
                if (name.isNotEmpty()) places.putIfAbsent(name, it.lat to it.lng)
            }
        }
        places.forEach { (name, ll) -> ensurePlaceCategory(name, ll.first, ll.second) }
        if (places.isNotEmpty()) changed()
    }

    /** 清掉占位文案被误登记成地点分类的条目（"未排地点"这类） */
    suspend fun dropPlaceholderPlaces() {
        runCatching {
            categoryDao.byKind(1).filter { it.name.trim() in PLACEHOLDER_NAMES }.forEach { categoryDao.delete(it.id) }
        }
        changed()
    }

    // ---------- 分类 ----------

    suspend fun categories(kind: Int): List<CategoryEntity> = categoryDao.byKind(kind)
    suspend fun allCategories(): List<CategoryEntity> = categoryDao.all()
    suspend fun saveCategory(item: CategoryEntity) {
        categoryDao.upsert(item)
        changed()
    }

    /**
     * 改某条地点分类的坐标，**只动 lat/lng 两列**（2026-10-29）。
     * 改坐标的入口（分类管理点行重选点 / 新建地点重名合并）一律走这里：
     * 整行 `saveCategory(旧快照.copy(lat, lng))` 会把面板打开期间新加的显示地名覆盖掉
     * （ensureDisplayName 直改 displayNames 列，快照里没有）。
     */
    suspend fun updatePlaceCoords(id: Long, lat: Double, lng: Double) {
        categoryDao.updateCoords(id, lat, lng)
        changed()
    }

    suspend fun deleteCategory(id: Long) {
        categoryDao.delete(id)
        changed()
    }

    // ---------- 地点两级模型（v44：绑定地名 → 多个显示地名） ----------

    /** 绑定地点下挂的显示地名（换行分隔，过滤空行） */
    fun displayNamesOf(c: CategoryEntity): List<String> =
        c.displayNames.split('\n').map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * 把显示地名挂到绑定地名下（按绑定名匹配；绑定不存在就先建一条）。
     * 选点/新建显示名都走这里，保证「一个绑定名 → 多个显示名」只有一处写入口。
     */
    suspend fun ensureDisplayName(bound: String, display: String, lat: Double = 0.0, lng: Double = 0.0) {
        val b = bound.trim()
        val d = display.trim()
        if (b.isEmpty() || d.isEmpty()) return
        val cur = categories(1).firstOrNull { it.name == b }
        if (cur == null) {
            categoryDao.upsert(CategoryEntity(name = b, kind = 1, lat = lat, lng = lng, displayNames = d))
            changed()
            return
        }
        val list = displayNamesOf(cur)
        if (list.contains(d)) return
        categoryDao.upsert(cur.copy(displayNames = (list + d).joinToString("\n")))
        changed()
    }

    /** 从绑定地点下删掉一个显示地名 */
    suspend fun removeDisplayName(categoryId: Long, display: String) {
        val cur = categories(1).firstOrNull { it.id == categoryId } ?: return
        val list = displayNamesOf(cur).filter { it != display }
        categoryDao.upsert(cur.copy(displayNames = list.joinToString("\n")))
        changed()
    }

    /**
     * 显示地名改名（2026-10-25 用户要求）。原位替换保持挂载顺序；
     * 改成已存在的名字视为合并（distinct 去重），不会出现两条同名胶囊。
     */
    suspend fun renameDisplayName(categoryId: Long, from: String, to: String) {
        val old = from.trim()
        val new = to.trim()
        if (old.isEmpty() || new.isEmpty() || old == new) return
        val cur = categories(1).firstOrNull { it.id == categoryId } ?: return
        val list = displayNamesOf(cur).map { if (it == old) new else it }.distinct()
        categoryDao.upsert(cur.copy(displayNames = list.joinToString("\n")))
        changed()
    }

    /**
     * 绑定真实地点时给分类**改名**（2026-11-24：用户「绑定真实地点后真名被覆盖」）。
     *
     * 语义：把用户这次选中的真实地名 [newName] 转正为分类名，**旧的（AI 占位的）名字不丢**，
     * 沉为一条「显示地名」别名。若已存在同名分类（另一条），则不新建、直接合并到那条
     * （显示名并集、坐标沿用有值的一方），并删掉当前占位行——彻底避免「B区运动场」与
     * 「真实地点名」两条并列。只动 name/displayNames（坐标由调用方 updatePlaceCoords 单独写）。
     */
    suspend fun renamePlaceKeepOldAsAlias(id: Long, newName: String) {
        val nn = newName.trim()
        if (nn.isEmpty()) return
        val cur = categories(1).firstOrNull { it.id == id } ?: return
        if (nn == cur.name) return
        val old = cur.name
        val names = displayNamesOf(cur).toMutableList()
        if (old.isNotBlank() && old != nn && old !in names) names += old
        val dup = categories(1).firstOrNull { it.name == nn && it.id != id }
        if (dup != null) {
            val merged = (displayNamesOf(dup) + names).distinct()
            val lat = if (dup.lat == 0.0 && dup.lng == 0.0) cur.lat else dup.lat
            val lng = if (dup.lat == 0.0 && dup.lng == 0.0) cur.lng else dup.lng
            categoryDao.upsert(dup.copy(lat = lat, lng = lng, displayNames = merged.joinToString("\n")))
            categoryDao.delete(cur.id)
        } else {
            categoryDao.upsert(cur.copy(name = nn, displayNames = names.joinToString("\n")))
        }
        changed()
    }

    // ---------- 自由标签颜色（v28） ----------

    /** name → hue。查不到的标签由调用方回退默认色（210f），与"没存过"语义一致 */
    suspend fun labelColors(): Map<String, Float> =
        labelColorDao.all().associate { it.name to it.hue }

    /** 设颜色；[hue] = null 表示恢复默认（删掉记录，而不是存一个"默认色"占位） */
    suspend fun setLabelColor(name: String, hue: Float?) {
        val key = name.trim()
        if (key.isEmpty()) return
        if (hue == null) labelColorDao.delete(key) else labelColorDao.upsert(LabelColor(key, hue))
        changed()
    }

    // ---------- 聚合 ----------

    /**
     * 某天的全部**实例行**（单一来源：模板 + isActiveOn + resolveDay + 当天边表流水）。
     * 模板行不再滚动；done/percent 直接取自当天流水（doneLog/percentLog），不再三路合成。
     */
    private suspend fun dayInstances(dayKey: Long): List<Todo> {
        val doneByTodo = doneLogDao.byDate(dayKey).associate { it.todoId to it.at }
        val percentByTodo = percentDao.ofDay(dayKey).associate { it.todoId to it.percent }
        return todoDao.active()
            .filter { TodoInstances.isActiveOn(it, dayKey) }
            .map { TodoInstances.resolveDay(it, dayKey, doneByTodo[it.id] ?: 0L, percentByTodo[it.id]) }
    }

    suspend fun loadDay(date: LocalDate): DayBundle {
        val dayKey = AppTime.dayKey(date)
        // 2026-11-30 根治重构：某天视图不再有「正主 + 完成副本 + 欠账副本」三路合并。
        // 模板行不滚，实例状态（done/percent）取自当天流水（见 dayInstances）；
        // doneCount 随滚期消失（当日列表已含当天全部实例，无需再补位）。
        return DayBundle(
            date = date,
            schedules = scheduleOccurrences(date, date),
            todos = dayInstances(dayKey),
            hourTasks = hourTaskDao.byDate(dayKey),
            events = eventDao.byDate(dayKey),
            checks = supervisionDao.byDate(dayKey),
            doneCount = 0
        )
    }
    /**
     * 单行滚期**自愈**（2026-11-04「背单词今天看不到」）：旧 bug 会把重复待办的行滚进未来，
     * 而未来日期在两个当日查询（`byDate(今天)` / `overdueRepeating(date<今天)`）里都不存在，
     * 于是这条待办对首页/计划页/组件彻底隐身，直到未来那天到来——自己永远滚不回来。
     *
     * 只修**每日重复**，因为它的合法状态是可判定的：今天没完成 → 行日期=今天；
     * 今天完成了 → 明天。比这更远一定是滚过头。（周/月/隔日重复的未来日期是正常相位，
     * 无法与"用户把系列改到未来开始"区分，这里不动，避免误伤。）
     * 从未完成过（无完成流水）的不动——那可能是用户故意设的未来开始日。
     */
    suspend fun repairRolledPast(today: LocalDate = AppTime.today()) {
        val todayKey = AppTime.dayKey(today)
        val now = AppTime.nowMillis()
        var fixed = 0
        for (t in todoDao.repeatAheadOf(todayKey)) {
            if (t.repeatType != "daily" || t.permanent) continue
            val last = doneLogDao.lastDoneUpTo(t.id, todayKey) ?: continue
            // 今天已完成 → 下一期是明天；否则今天那一期还欠着
            var target = if (last >= todayKey) today.plusDays(1) else today
            val excluded = t.excludedDates.split(",").mapNotNull { it.trim().toLongOrNull() }.toSet()
            var guard = 0
            while (AppTime.dayKey(target) in excluded && guard < 60) {
                target = target.plusDays(1)
                guard++
            }
            val targetKey = AppTime.dayKey(target)
            if (targetKey < t.date) {
                todoDao.update(t.copy(date = targetKey).stamped(now))
                fixed++
            }
        }
        if (fixed > 0) {
            android.util.Log.i("PlanRepo", "repairRolledPast: 拉回 $fixed 条被滚到未来的每日重复待办")
            changed()
        }
    }

    /**
     * 「系列之外的行」自愈（2026-11-19 用户「早已结束的待办突然出现在今天」）。
     *
     * `date > repeatEnd` 是模型外的状态（见 [clampIntoSeries]），存量库里可能已经有这种行
     * ——编辑器保存/改期/撤销完成三处都能造出来。启动时统一收回 `repeatEnd`，
     * 让这些行回到「系列已结束 → 不可见」的正常结局，不必等用户自己发现再手动改期。
     *
     * 只在真的存在这种行时才写库 + bump 版本（正常情况下一次读都没有额外开销）。
     */
    suspend fun repairDeadSeries() {
        val now = AppTime.nowMillis()
        var fixed = 0
        for (t in todoDao.active()) {
            val c = clampIntoSeries(t)
            if (c === t) continue
            todoDao.update(c.stamped(now))
            fixed++
        }
        if (fixed > 0) {
            android.util.Log.i("PlanRepo", "repairDeadSeries: 收回 $fixed 条越过系列截止的待办")
            changed()
        }
    }
}
