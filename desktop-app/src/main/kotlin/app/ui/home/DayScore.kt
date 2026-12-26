package app.ui.home

import kotlin.math.roundToInt

/**
 * 今日评分（手机 `ui/home/HomeCards.kt scoreBreakdown` 的桌面等价，纯函数）。
 *
 * 公式与手机逐字一致：**综合评分 = 完成率×100 − 屏幕超时扣分 − 睡眠不足扣分**，
 * 扣分按「每超 30 分钟扣 penalty 分」的整段计（`(over / 30) * per30`），夹在 0..100。
 * 档位默认值也照手机 SettingsRepo：屏幕上限 480 分钟 / 每 30 分钟扣 2 分，
 * 睡眠目标 420 分钟 / 每 30 分钟扣 2 分。
 *
 * 桌面的数据来源差异（**如实建模，不假装**）：
 *  - 屏幕时间：`ScreenTimeTracker` 真采（Win32 前台窗口轮询）→ 有值就参与扣分；
 *  - 睡眠：桌面没有健康数据来源 → `sleepMinutes = null` → **不扣分**，界面显示「未接入」。
 *    绝不把 null 当 0 分钟去扣用户的分。
 */
data class DayScore(
    val total: Int,
    val done: Int,
    val rate: Float,
    val score: Int,
    val screenMinutes: Int?,
    val screenPenalty: Int,
    val sleepMinutes: Int?,
    val sleepPenalty: Int,
)

fun scoreOf(
    total: Int,
    done: Int,
    screenMinutes: Int?,
    screenLimitMin: Int = 480,
    screenPenaltyPer30: Int = 2,
    sleepMinutes: Int? = null,
    sleepGoalMin: Int = 420,
    sleepPenaltyPer30: Int = 2,
): DayScore {
    val rate = if (total > 0) (done.toFloat() / total).coerceAtMost(1f) else 0f
    val over = if (screenMinutes != null && screenMinutes > screenLimitMin) screenMinutes - screenLimitMin else 0
    val screenPenalty = (over / 30) * screenPenaltyPer30
    val short = sleepMinutes?.let { (sleepGoalMin - it).coerceAtLeast(0) } ?: 0
    val sleepPenalty = (short / 30) * sleepPenaltyPer30
    val score = ((rate * 100).roundToInt() - screenPenalty - sleepPenalty).coerceIn(0, 100)
    return DayScore(
        total = total, done = done, rate = rate, score = score,
        screenMinutes = screenMinutes, screenPenalty = screenPenalty,
        sleepMinutes = sleepMinutes, sleepPenalty = sleepPenalty,
    )
}
