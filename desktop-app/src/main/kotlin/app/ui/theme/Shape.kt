package app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp

/**
 * M3 Expressive 形状语义 token（4 档）——手机端 `ui/theme/Shape.kt` 逐行移植。
 * 同一「卡片/列表行/chip/胶囊」语义全 app 一个值，别在页面里散落字面量圆角。
 */
object ShapeTokens {
    /** 卡片 / 表面容器 */
    val card = RoundedCornerShape(12.dp)

    /** 列表行（外角 16dp） */
    val listRow = RoundedCornerShape(16.dp)

    /** chip（8dp，配 32dp 高——M3 chips 规范形态，不是全胶囊） */
    val chip = RoundedCornerShape(8.dp)

    /** 胶囊（50%，随高度全圆） */
    val pill = RoundedCornerShape(percent = 50)
}
