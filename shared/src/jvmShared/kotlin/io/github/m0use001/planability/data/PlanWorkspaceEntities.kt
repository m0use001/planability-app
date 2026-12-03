package io.github.m0use001.planability.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

/**
 * v59（2026-11-28 计划整合 P1）：**轻量专项计划**。
 *
 * 定位（调研结论，勿与 v38 被删的「长期计划」混淆）：
 *  - Plan 只是**归组与协作元数据**——标题/目标/归属/版本；Todo/Schedule 仍是唯一执行实体，
 *    没有 plan_steps、没有第二套状态机、没有依赖与自动复盘提醒；
 *  - 删除计划只**解绑**（items.planId=0），绝不级联删 Todo/Schedule——v40 课表事故的硬约束；
 *  - projectId 是可选的上层工作区，不强制；originSessionId 只记来源，不是所有权。
 */
@Entity(tableName = "plans", indices = [Index("status"), Index("originSessionId")])
data class Plan(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val goal: String = "",
    /** 可选上层项目（0=不属于任何项目；删项目只把计划 detach，不删计划） */
    val projectId: Long = 0,
    /** 来源会话（0=手动/其他路径创建） */
    val originSessionId: Long = 0,
    /** active / done / archived */
    val status: String = "active",
    /** 可选起止日（dayKey millis；0=不限） */
    val startDay: Long = 0,
    val endDay: Long = 0,
    /** 单调递增修订号：每次计划相关写入 +1（一批多操作可前进多格）。
     *  AI 的 plan_patch 带 baseRevision 做乐观锁，防覆盖用户刚做的修改。 */
    val revision: Int = 1,
    /** 跨端稳定 id（P3 dump v3 用；本地关联仍用 Long id） */
    val uid: String = "",
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val archivedAt: Long = 0
)

/**
 * v59：计划变更流水（append-only）。
 *
 * 每次计划相关写入记录一条（actor=user 的 UI 修改也记——这是「用户在 UI 改完、
 * AI 下轮不用重新解释」的数据基础）。当前状态始终以 todos/schedules 为准，
 * 这张表只回答「谁、什么时候、改了什么、从哪一版到哪一版」。
 */
@Entity(tableName = "plan_changes", indices = [Index("planId"), Index("planId", "clientKey")])
data class PlanChange(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val planId: Long,
    /** 来源会话（0=非会话路径） */
    val sessionId: Long = 0,
    /** user / ai / system */
    val actor: String = "user",
    val baseRevision: Int = 0,
    val newRevision: Int = 0,
    /** 人话摘要（一行，如「调整 听力 19:00→20:00」） */
    val summary: String = "",
    /** 操作明细（JSON 数组；create/update/delete/attach 等，含 before/after 关键字段） */
    val opsJson: String = "",
    /** 幂等键：plan_patch 重试时同 planId+clientKey 直接返回上次结果，不重复执行 */
    val clientKey: String = "",
    val createdAt: Long = 0
)

@Dao
interface PlanDao {
    @Query("SELECT * FROM plans WHERE id = :id")
    suspend fun byId(id: Long): Plan?

    @Query("SELECT * FROM plans WHERE status = 'active' ORDER BY updatedAt DESC")
    suspend fun active(): List<Plan>

    @Query("SELECT * FROM plans ORDER BY updatedAt DESC")
    suspend fun all(): List<Plan>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: Plan): Long

    @Query("UPDATE plans SET status = :status, archivedAt = :archivedAt, updatedAt = :now WHERE id = :id")
    suspend fun setStatus(id: Long, status: String, archivedAt: Long, now: Long)

    /** 解绑：计划归档/删除前的清理——只把 items 的 planId 置 0，不删任务本身 */
    @Query("UPDATE todos SET planId = 0 WHERE planId = :planId")
    suspend fun detachTodos(planId: Long)

    @Query("UPDATE schedules SET planId = 0 WHERE planId = :planId")
    suspend fun detachSchedules(planId: Long)
}

@Dao
interface PlanChangeDao {
    @Query("SELECT * FROM plan_changes WHERE planId = :planId ORDER BY id DESC LIMIT :limit")
    suspend fun ofPlan(planId: Long, limit: Int): List<PlanChange>

    @Query("SELECT * FROM plan_changes WHERE planId = :planId AND clientKey = :clientKey ORDER BY id DESC LIMIT 1")
    suspend fun byClientKey(planId: Long, clientKey: String): PlanChange?

    @Insert
    suspend fun insert(item: PlanChange): Long

    @Query("SELECT COUNT(*) FROM plan_changes WHERE planId = :planId")
    suspend fun countOfPlan(planId: Long): Int
}
