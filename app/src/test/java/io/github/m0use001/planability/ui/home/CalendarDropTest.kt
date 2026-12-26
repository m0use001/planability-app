package io.github.m0use001.planability.ui.home

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * v73 日历 3 天/周视图拖块改时间：[computeDropMillis] 纯函数几何钉。
 * 用户拍板：不改时长（只平移）、15 分钟吸附、支持跨天、越界钳在当天内。
 */
class CalendarDropTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    /** 固定基准：2026-11-21 10:00 → 11:00（60 分钟时长，40dp/小时口径） */
    private fun base(): Pair<Long, Long> {
        val s = LocalDateTime.of(2026, 11, 21, 10, 0).atZone(zone).toInstant().toEpochMilli()
        return s to s + 60L * 60000
    }

    private fun LocalDateTime.ms(): Long = atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `同列下移40dp等于下移1小时 时长不变`() {
        val (s, e) = base()
        val (ns, ne) = computeDropMillis(s, e, 0f, 40f, 140f, 40f, zone)
        assertEquals(LocalDateTime.of(2026, 11, 21, 11, 0).ms(), ns)
        assertEquals(LocalDateTime.of(2026, 11, 21, 12, 0).ms(), ne)
        assertEquals(e - s, ne - ns) // 时长铁律
    }

    @Test
    fun `5分钟吸附_33dp约49分钟吸附到50分`() {
        val (s, e) = base()
        // 33dp = 49.5 分钟 → Math.round 50 → 50 分（默认 5 分钟网格）
        val (ns, _) = computeDropMillis(s, e, 0f, 33f, 140f, 40f, zone)
        assertEquals(LocalDateTime.of(2026, 11, 21, 10, 50).ms(), ns)
    }

    @Test
    fun `关掉吸附后自由1分钟落点`() {
        val (s, e) = base()
        // 33dp = 49.5 → round 50；snapStep=0 不吸附 → 10:50（本例恰好同值，换个非5倍数位移）
        // 17dp = 25.5 → round 26 → 10:26（吸附开=10:25，关=10:26）
        val (on, _) = computeDropMillis(s, e, 0f, 17f, 140f, 40f, zone, snapStep = 5)
        val (off, _) = computeDropMillis(s, e, 0f, 17f, 140f, 40f, zone, snapStep = 0)
        assertEquals(LocalDateTime.of(2026, 11, 21, 10, 25).ms(), on)
        assertEquals(LocalDateTime.of(2026, 11, 21, 10, 26).ms(), off)
    }

    @Test
    fun `snapMinute 纯函数 5分钟网格与关闭`() {
        assertEquals(0, snapMinute(2, 5))       // 2 分 → 0
        assertEquals(5, snapMinute(3, 5))       // 3 分（≥半格）→ 5
        assertEquals(1320, snapMinute(1318, 5)) // 21:58 → 22:00
        assertEquals(1318, snapMinute(1318, 0))  // step=0 关吸附 → 原样
        assertEquals(15, snapMinute(16, 15))    // 任意 step 通用
    }

    @Test
    fun `跨天右移一列 日期加一天 时间不变`() {
        val (s, e) = base()
        val (ns, ne) = computeDropMillis(s, e, 140f, 0f, 140f, 40f, zone)
        assertEquals(LocalDateTime.of(2026, 11, 22, 10, 0).ms(), ns)
        assertEquals(LocalDateTime.of(2026, 11, 22, 11, 0).ms(), ne)
    }

    @Test
    fun `上移越界钳在当天0点 时长仍不变`() {
        val (s, e) = base()
        // 10:00 上移 -20 小时（-800dp）→ 钳到 0:00，end=1:00
        val (ns, ne) = computeDropMillis(s, e, 0f, -800f, 140f, 40f, zone)
        assertEquals(LocalDateTime.of(2026, 11, 21, 0, 0).ms(), ns)
        assertEquals(LocalDateTime.of(2026, 11, 21, 1, 0).ms(), ne)
    }

    @Test
    fun `下移越界钳在当天结束前 时长仍不变`() {
        val (s, e) = base()
        // 10:00 下移 +20 小时 → start 钳到 23:00（end=24:00），不跨到次日
        val (ns, ne) = computeDropMillis(s, e, 0f, 800f, 140f, 40f, zone)
        assertEquals(LocalDateTime.of(2026, 11, 21, 23, 0).ms(), ns)
        assertEquals(LocalDateTime.of(2026, 11, 22, 0, 0).ms(), ne)
    }

    // ---------- 2026-12-20 用户「移动计划死活比整点多5分钟」根修：绝对网格吸附 ----------

    /** 带尾数基准：2026-12-20 21:50 → 22:50（线代笔记实锤；40dp/小时口径） */
    private fun raggedBase(): Pair<Long, Long> {
        val s = LocalDateTime.of(2026, 12, 20, 21, 50).atZone(zone).toInstant().toEpochMilli()
        return s to s + 60L * 60000
    }

    @Test
    fun `带尾数的块下拖到整点附近吸附回整点`() {
        val (s, e) = raggedBase()
        // 21:50 下拖 7dp@40dp/h=10.5min→round 11→raw 22:01→5分钟网格 → 22:00
        // （5 分钟网格下整点仍是合法刻度；旧 15 分钟相对式这里会给 22:05）
        val (ns, ne) = computeDropMillis(s, e, 0f, 7f, 140f, 40f, zone)
        assertEquals(LocalDateTime.of(2026, 12, 20, 22, 0).ms(), ns)
        assertEquals(LocalDateTime.of(2026, 12, 20, 23, 0).ms(), ne)
        assertEquals(e - s, ne - ns) // 时长铁律
    }

    @Test
    fun `带尾数的块轻拖尾数被5分钟网格吃掉`() {
        val (s, e) = raggedBase()
        // 0dp 原位 raw=21:50，落在 5 分钟网格上（50%5=0）→ 21:50 不动；
        // 轻拖 2dp（3 分钟）raw=21:53 → 5 分钟网格四舍五入 → 21:55
        val (stay, _) = computeDropMillis(s, e, 0f, 0f, 140f, 40f, zone)
        assertEquals(LocalDateTime.of(2026, 12, 20, 21, 50).ms(), stay)
        val (snapped, _) = computeDropMillis(s, e, 0f, 2f, 140f, 40f, zone)
        assertEquals(LocalDateTime.of(2026, 12, 20, 21, 55).ms(), snapped)
    }

    @Test
    fun `整点块吸附语义不变`() {
        val (s, e) = base()
        // 10:00 下拖 15dp@40dp/h=22.5min → Math.round 23 → raw 10:23 → 5 分钟网格 → 10:25
        val (ns, _) = computeDropMillis(s, e, 0f, 15f, 140f, 40f, zone)
        assertEquals(LocalDateTime.of(2026, 11, 21, 10, 25).ms(), ns)
    }
}
