package app.ui.home

import androidx.compose.ui.graphics.Color

/**
 * 时间轴的纵向布局与块模型 —— 从手机端 `ui/home/TimelineLayout.kt` + TimelineGrid.kt 顶部
 * 直译（P2 首页）。纯几何，无数据层依赖。
 *
 * ## 口径（手机端 2026-11-19 拍板）
 * **24 小时恒 [HOUR_HEIGHT_DP]（64dp）**，不压缩、不分档——v59 试过「白天 64dp / 夜里压
 * 22dp」的分档，用户判定「越改问题越大」后撤掉。TimelineLayout 保留 build 的参数形状，
 * 桌面版与手机版同一份映射：位置、现在线、命中测试共用 [TimelineLayout.minuteToDp]，
 * 各算一套就是当年「时间轴和首页对不上」的病根。
 */
class TimelineLayout private constructor(
    /** 每个小时占多高（dp）：恒 64（保留数组形状供渲染按小时取）。 */
    val hourHeightsDp: IntArray,
    /** 每个小时的顶边（dp），长度 25（最后一个是整条轴的底）。 */
    val hourTopsDp: FloatArray
) {
    /** 整条时间轴的高度（dp）。 */
    val totalHeightDp: Float get() = hourTopsDp[24]

    /** 真实分钟 → 轴上的 y（dp）。恒定高度下是纯线性。 */
    fun minuteToDp(minute: Int): Float {
        val m = minute.coerceIn(0, 1440)
        if (m >= 1440) return totalHeightDp
        val h = m / 60
        val frac = (m % 60) / 60f
        return hourTopsDp[h] + frac * hourHeightsDp[h]
    }

    /** 某小时的顶边（dp）。 */
    fun hourTopDp(hour: Int): Float = hourTopsDp[hour.coerceIn(0, 24)]

    /** 恒定口径下所有小时都是内容小时（保留判据供渲染引用）。 */
    fun isContentHour(hour: Int): Boolean = hourHeightsDp[hour.coerceIn(0, 23)] >= IDLE_HOUR_HEIGHT_DP

    companion object {
        const val HOUR_HEIGHT_DP = 64
        const val IDLE_HOUR_HEIGHT_DP = 22
        const val GUTTER_DP = 52
        const val MIN_BLOCK_DP = 26
        /** 分割线/事件块右端不贴屏幕边缘（手机端 v13 口径）。 */
        const val GRID_END_INSET_DP = 14

        /** 恒定 64dp 布局（contentHours 参数保留形状，桌面/手机同签名）。 */
        fun build(
            contentHours: Set<Int>,
            contentHourHeightDp: Int = HOUR_HEIGHT_DP,
            idleHourHeightDp: Int = IDLE_HOUR_HEIGHT_DP,
            fillHeightDp: Float = 0f
        ): TimelineLayout {
            val heights = IntArray(24)
            val tops = FloatArray(25)
            var y = 0f
            for (h in 0 until 24) {
                val hgt = if (h in contentHours) contentHourHeightDp else idleHourHeightDp
                heights[h] = hgt
                tops[h] = y
                y += hgt
            }
            tops[24] = y
            return TimelineLayout(heights, tops)
        }
    }
}

/** 时间轴上的一个可定位块（手机端 TimelineBlock 直译；refId 改 String 对齐 JsonStore 主键）。 */
data class TimelineBlock(
    val kind: String,          // schedule / todo
    val refId: String,
    val title: String,
    val startMin: Int,
    val endMin: Int,
    val color: Color,
    val done: Boolean = false,
    val subtitle: String = "",
    val note: String = "",
    /** 百分比完成（-1=未启用，0..99=启用未完成）。仅 todo 块带值，渲染块底边进度条 */
    val percentDone: Int = -1,
)

data class LaidBlock(val block: TimelineBlock, val lane: Int, val lanes: Int)

/** 重叠分列：按开始排序，逐簇贪心泳道（簇=彼此重叠的连续事件段），簇内共用列数。 */
internal fun layoutBlocks(blocks: List<TimelineBlock>): List<LaidBlock> {
    if (blocks.isEmpty()) return emptyList()
    val sorted = blocks.sortedBy { it.startMin }
    val fixed = mutableListOf<LaidBlock>()
    var curLaneEnds = mutableListOf<Int>()
    var curClusterLanes = 0
    var prevEnd = -1
    val tmp = mutableListOf<Triple<TimelineBlock, Int, Int>>()
    for (b in sorted) {
        if (b.startMin >= prevEnd) {
            // 新簇：收束上一簇
            tmp.forEach { fixed.add(LaidBlock(it.first, it.second, curClusterLanes)) }
            tmp.clear()
            curLaneEnds = mutableListOf()
            curClusterLanes = 0
        }
        var lane = 0
        while (lane < curLaneEnds.size && curLaneEnds[lane] > b.startMin) lane++
        if (lane >= curLaneEnds.size) curLaneEnds.add(b.endMin) else curLaneEnds[lane] = b.endMin
        curClusterLanes = maxOf(curClusterLanes, lane + 1)
        tmp.add(Triple(b, lane, curClusterLanes))
        prevEnd = maxOf(prevEnd, b.endMin)
    }
    tmp.forEach { fixed.add(LaidBlock(it.first, it.second, curClusterLanes)) }
    return fixed
}

/** 一组事件占用了哪些小时（起点所在小时到终点所在小时，含两端）。 */
internal fun contentHoursOf(blocks: List<TimelineBlock>): Set<Int> {
    val out = HashSet<Int>()
    for (b in blocks) {
        val startH = (b.startMin / 60).coerceIn(0, 23)
        val endH = ((b.endMin - 1).coerceAtLeast(b.startMin) / 60).coerceIn(0, 23)
        for (h in startH..endH) out.add(h)
    }
    return out
}
