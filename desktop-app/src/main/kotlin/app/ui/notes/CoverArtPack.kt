package app.ui.notes

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope

/**
 * 封面素材包接缝 —— 手机端 `core/CoverArtPack.kt` 的桌面 stub（P1）。
 *
 * ◆ 贴图封面（COVER_MC = 15）属**不含在手机公开版**的素材体系；桌面版
 * 当前同样不携带素材包，语义对齐公开版：[available] 恒 false → COVER_MC 不进
 * 选择器列表（[COVER_PICKER_STYLES]），`of(COVER_MC)` 返回空表。
 *
 * 保留与手机端相同的槽位形状（install / 各函数属性），未来若把素材源集移植到
 * 桌面，调用 install 即可点亮，协议层与绘制层零改动。
 */
object CoverArtPack {

    /** 素材包已注册（真实实现可用）。桌面当前恒 false。 */
    var available: Boolean = false
        private set

    /** 图标池条目数（单面图标个数；等距版下标从 COUNT 起算）。未注册恒 0。 */
    var iconCount: Int = 0
        private set

    var isIso: (Int) -> Boolean = { false }
        private set

    var iconNameOf: (Int) -> String = { "" }
        private set

    /** MC 池内的陪衬图下标挑选；未注册返回 null（调用方原样返回）。 */
    var nearbyMc: ((base: Int, delta: Int) -> Int)? = null
        private set

    var drawMcIcon: ((DrawScope, index: Int, cell: Float, cx: Float, cy: Float,
                      base: Color, shadow: Color,
                      shadowDx: Float, shadowDy: Float, alpha: Float) -> Unit)? = null
        private set

    var picker: (@Composable (
        current: Int,
        lockedSeries: Int,
        onPick: (Int) -> Unit,
        onDismiss: () -> Unit,
    ) -> Unit)? = null
        private set

    /** MC 款的配色方案表；未注册返回空表。 */
    var palettes: List<CoverPal> = emptyList()
        private set

    var coerceIcon: (icon: Int, style: Int) -> Int = { icon, _ -> icon }
        private set

    fun install(
        iconCount: Int,
        isIso: (Int) -> Boolean,
        iconNameOf: (Int) -> String,
        nearbyMc: ((Int, Int) -> Int)?,
        drawMcIcon: (DrawScope, Int, Float, Float, Float, Color, Color, Float, Float, Float) -> Unit,
        picker: @Composable (Int, Int, (Int) -> Unit, () -> Unit) -> Unit,
        palettes: List<CoverPal>,
        coerceIcon: (Int, Int) -> Int,
    ) {
        this.iconCount = iconCount
        this.isIso = isIso
        this.iconNameOf = iconNameOf
        this.nearbyMc = nearbyMc
        this.drawMcIcon = drawMcIcon
        this.picker = picker
        this.palettes = palettes
        this.coerceIcon = coerceIcon
        available = true
    }
}
