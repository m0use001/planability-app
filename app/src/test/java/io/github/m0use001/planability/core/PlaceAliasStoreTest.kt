package io.github.m0use001.planability.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 地点本地别名的纯几何部分（JSON IO 依赖 Graph/Context，不进 JVM 单测）。
 *
 * 用**中性假坐标**（赤道附近 0°/0° 一带）验证「不同别名点必须不能互相命中」的几何规则——
 * 真实地点数据不入仓库。
 */
class PlaceAliasStoreTest {

    @Test
    fun distanceMatchesLatitudeRuleOfThumb() {
        // 纬度每 0.001° ≈ 111.2m（赤道附近口径）
        val d = PlaceAliasStore.distanceM(0.0, 0.0, 0.001, 0.0)
        assertEquals(111.2, d, 1.5)
    }

    @Test
    fun matchPicksNearestInsideRadius() {
        val a = PlaceAliasStore.Alias("A楼", 0.0110, 0.0083, 1)
        val b = PlaceAliasStore.Alias("B楼", 0.0120, 0.0090, 2)
        // 点位离 a ~5m、离 b ~130m：命中 a
        val hit = PlaceAliasStore.matchAt(listOf(a, b), 0.01105, 0.00835, 60.0)
        assertEquals("A楼", hit?.name)
    }

    @Test
    fun matchIgnoresBeyondRadius() {
        // 点位离唯一别名约 300m 量级：不同楼，绝不能命中
        val a = PlaceAliasStore.Alias("C楼", 0.0110, 0.0083, 1)
        assertNull(PlaceAliasStore.matchAt(listOf(a), 0.0137, 0.0034, 60.0))
    }

    @Test
    fun matchEmptyListIsNull() {
        assertNull(PlaceAliasStore.matchAt(emptyList(), 0.0, 0.0, 60.0))
    }
}
