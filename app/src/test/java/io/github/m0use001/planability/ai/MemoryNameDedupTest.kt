package io.github.m0use001.planability.ai

import io.github.m0use001.planability.data.MemoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 记忆名归一化去重（2026-11-27 重复噪音根修）。
 *
 * 现场：整理器每轮把"当前在做什么"写成场景句当 name，前缀字一变就 miss 精确比对 →
 * 新开一条（B 组「我在/在和/在用户做设定卡迭代」三条）。归一化剥前缀填充词后应能归并。
 */
class MemoryNameDedupTest {

    @Test
    fun `前缀填充词被剥掉 实质词保留`() {
        assertEquals("设定卡迭代", normalizeMemoryName("我在和用户做设定卡迭代"))
        assertEquals("设定卡迭代", normalizeMemoryName("在和用户做设定卡迭代"))
        assertEquals("设定卡迭代", normalizeMemoryName("在用户做设定卡迭代"))
        assertEquals("设定卡迭代", normalizeMemoryName("  我正在设定卡迭代 "))
        assertEquals("偏好-安静", normalizeMemoryName("偏好-安静"))
    }

    @Test
    fun `前缀变体归一到同一 key`() {
        val keys = listOf(
            "我在和用户做设定卡迭代",
            "在和用户做设定卡迭代",
            "在用户做设定卡迭代",
            "我正在设定卡迭代",
            "设定卡迭代"
        ).map { normalizeMemoryName(it) }
        assertTrue("前缀变体必须归一：$keys", keys.toSet().size == 1)
    }

    @Test
    fun `归一化不误伤实质词`() {
        // 「在」作为实质字（如「在线」）不应被剥
        assertEquals("在线状态", normalizeMemoryName("在线状态"))
        // 英文 slug 不动
        assertEquals("prefer-quiet", normalizeMemoryName("prefer-quiet"))
    }

    @Test
    fun `STORE 命中归一化同名走覆盖不新开`() {
        val existing = MemoryEntity(
            id = 1, name = "我在和用户做设定卡迭代", type = "project", description = "描述",
            body = "旧", projectId = 7, createdAt = 0, updatedAt = 0
        )
        val op = MemoryOp(
            op = "STORE", name = "在和用户做设定卡迭代", type = "project", kind = "fact",
            description = "描述", body = "新内容", priority = null, scene = null,
            sourceIds = emptyList(), targets = emptyList()
        )
        val p = planMemoryOps(
            listOf(op), scoped = listOf(existing), projectId = 7, sessionId = 9,
            now = 1_000L, fullReview = false
        )
        assertEquals("归一化同名应走覆盖，不新开 store", 0, p.stores.size)
        assertEquals(1, p.updates.size)
        assertEquals("新内容", p.updates[0].entity.body)
        assertEquals(1L, p.updates[0].entity.id)
    }
}
