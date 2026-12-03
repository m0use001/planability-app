package io.github.m0use001.planability.core

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 瓦片注记 OCR 的纯几何部分（下载/OCR 依赖网络与 Context，不进 JVM 单测）。
 *
 * 用**中性假坐标**（非真实地点）验证 slippy 瓦片换算与往返：真实地点数据不入仓库。
 */
class MapTileOcrTest {

    @Test
    fun knownPointsMapToExpectedTiles() {
        val (x1, y1) = MapTileOcr.latLngToTile(12.000000, 34.000000, 18)
        assertEquals(155830, x1.toInt())
        assertEquals(122269, y1.toInt())
        val (x2, y2) = MapTileOcr.latLngToTile(12.345678, 34.567890, 18)
        assertEquals(156243, x2.toInt())
        assertEquals(122011, y2.toInt())
    }

    @Test
    fun tileRoundTripPreservesCoordinates() {
        val (tx, ty) = MapTileOcr.latLngToTile(12.345678, 34.567890, 18)
        val (lat, lng) = MapTileOcr.tileToLatLng(tx, ty, 18)
        assertEquals(12.345678, lat, 1e-6)
        assertEquals(34.567890, lng, 1e-6)
    }

    @Test
    fun sheetPixelMapsIntoNeighborTileOfCenter() {
        // 拼图左上角（0,0）应落在中心格的西-北邻格左上角
        val (tx, ty) = MapTileOcr.tileOfSheet(0.0, 0.0, 156243, 122011)
        assertEquals(156242.0, tx, 1e-9)
        assertEquals(122010.0, ty, 1e-9)
        // 拼图中心（384,384）= 中心格正中。注意瓦片 y 向**南**递增，
        // 画布顶 dy=-1 是北邻格（cy-1），中心格是 dy=0（cy），故中心点=cy+0.5。
        val (cx, cy) = MapTileOcr.tileOfSheet(384.0, 384.0, 156243, 122011)
        assertEquals(156243.5, cx, 1e-9)
        assertEquals(122011.5, cy, 1e-9)
    }

    @Test
    fun distanceMatchesLatitudeRuleOfThumb() {
        assertEquals(111.2, MapTileOcr.distM(0.0, 0.0, 0.001, 0.0), 1.5)
    }
}
