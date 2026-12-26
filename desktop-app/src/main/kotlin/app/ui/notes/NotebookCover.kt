package app.ui.notes

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// ==================== 封面款式的选择器白名单 / 归一化 ====================
// 从手机端 NotesScreen.kt 抽出（P1 封面族）。

/**
 * 选择器里**能被用户挑的款式**白名单（按显示顺序）。
 * 0..14 是 15 款矢量图案款；90 文字款与 16 图标款各有**独立的编辑界面**（用户要求）。
 */
val COVER_PICKER_STYLES = listOf(
    COVER_SOLID,
    0,   // 包豪斯几何抽象
    1,   // 瑞士网格海报
    2,   // 孟菲斯设计
    3,   // 构成主义 / 至上主义
    4,   // 欧普艺术 Op Art
    5,   // 低多边形 Low Poly
    6,   // 蓝图 / 工程图
    7,   // 等高线地形图
    8,   // 剪纸层叠 Paper Cut
    9,   // Art Deco 装饰艺术
    10,  // 星座图 / 星图
    11,  // 莫兰迪色块
    12,  // 故障艺术 Glitch
    13,  // 中式几何装饰艺术
    14,  // 冷抽象（蒙德里安）
    // 以下三个特殊款带自己的名字，且各有**独立的编辑界面**（用户要求）：
    COVER_TEXT,  // 文字封面（自定义文字 + 排列方式）
    COVER_ICON,  // 图标封面（Material 图标）
    // ◆版封面：素材包注册了才可选（桌面当前未注册）
) + if (CoverArtPack.available) listOf(COVER_MC) else emptyList()

/**
 * 归一化历史/异常编号：只认「选择器里的款式」和「90 文字款」，配色序号也收敛到合法范围。
 *
 * 为什么用白名单而不是写死某个区间：真机上就存在 coverStyle=13/18 这种仓库历史里查无此号的
 * 遗留值。白名单写法让以后再加新风格时，陌生编号自动收敛到素色，不用每次补区间。
 *
 * 编号里低位是款式、高位是配色（见 [encodeCoverStyle]），
 * 所以这里要先拆出款式再校验，最后把校验过的配色序号编回去。
 */
fun normalizeCoverStyle(raw: Int): Int {
    val base = coverBaseStyle(raw)
    val pal = CoverPalettes.clampPalette(base, coverPaletteIndex(raw))
    if (base == COVER_TEXT) return encodeCoverStyle(COVER_TEXT, pal)
    if (base !in COVER_PICKER_STYLES) return COVER_SOLID
    return encodeCoverStyle(base, pal)
}

/**
 * 封面圆角：**全款式统一**，网格 / 编辑器预览 / 列表卡片共用（手机端 v19.47 拍板：
 * 分叉才是问题本身——「蒙德里安该多圆」的每次调整都在赌一个数）。
 * 真要再调，改这一个数，**全款式一起动**。
 */
val COVER_RADIUS = 14.dp

/**
 * 笔记本封面（任意款式）。绘制全包进 clipPath(圆角)（四角曲率一致）；
 * 设计空间 1000×1120，X()/Y()/R() 归一化换算。
 * 从手机端 NotesScreen.kt 直译（P1）。
 *
 * @param style 编码过的封面编号（款式 + 配色，见 [encodeCoverStyle]）
 * @param text  文字款的平铺文字（空 = 不画字）
 * @param layout 文字款排列（0 网格 / 1 错行 / 2 斜向 / 3 居中大字）；图标款排列见 McLayouts
 * @param icon  图标下标（只对图标款有意义）
 * @param icons 多图标排列里每个位置各自的图标（CSV，空 = 没指定，陪衬位自动挑）
 * @param title 封面底部压印的笔记本名（当前绘制未启用，参数保留与手机端签名一致）
 */
@Composable
fun NotebookCover(
    style: Int,
    modifier: Modifier = Modifier,
    text: String = "",
    layout: Int = 0,
    icon: Int = 0,
    icons: String = "",
    title: String = ""
) {
    val textMeasurer = rememberTextMeasurer()
    // 手机端 v19.8：取消落影，只留装订线
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        // 圆角：≥40dp 的正常尺寸严格用 [COVER_RADIUS]；迷你档（网格小图）按同一比例缩
        // （v56.2：网格封面实测宽 ≈150dp，14dp/150 ≈ 0.093——22dp 宽 → ≈2dp，与大封面同观感）。
        // 注意 radiusPx 必须喂给 clipPath **和**素色/文字款自画的 drawRoundRect：
        // 后者若写死大半径，交集按大圆角算，小图会缩成胶囊。
        val radiusPx = if (size.minDimension >= 40.dp.toPx()) COVER_RADIUS.toPx()
            else size.minDimension * 0.093f
        val baseStyle = coverBaseStyle(style)
        val coverShape = Path().apply {
            addRoundRect(
                androidx.compose.ui.geometry.RoundRect(
                    0f, 0f, w, h,
                    androidx.compose.ui.geometry.CornerRadius(radiusPx, radiusPx)
                )
            )
        }
        clipPath(coverShape) {
            // 配色：同一套画法可有多种配色，取当前下标那套。
            val pal = CoverPalettes.of(baseStyle)
                .getOrElse(CoverPalettes.clampPalette(baseStyle, coverPaletteIndex(style))) {
                    CoverPalettes.of(COVER_SOLID).first()
                }
            when (baseStyle) {
                0 -> drawCoverBauhaus(pal)
                1 -> drawCoverSwiss(pal)
                2 -> drawCoverMemphis(pal)
                3 -> drawCoverConstructivism(pal)
                4 -> drawCoverOpArt(pal)
                5 -> drawCoverLowPoly(pal)
                6 -> drawCoverBlueprint(pal)
                7 -> drawCoverContour(pal)
                8 -> drawCoverPaperCut(pal)
                9 -> drawCoverArtDeco(pal)
                10 -> drawCoverStarChart(pal)
                11 -> drawCoverMorandi(pal)
                12 -> drawCoverGlitch(pal)
                13 -> drawCoverChinese(pal)
                14 -> drawCoverMondrian(pal)
                COVER_MC -> drawCoverIcon(pal, icon, layout, icons)
                    // 素材包未注册时该款式不可选（normalizeCoverStyle 收敛成素色），
                    // 存量数据带 MC 下标进来也只会留下底色渐变
                COVER_ICON -> drawCoverIcon(pal, icon, layout, icons)
                COVER_TEXT -> { // 自定义文字平铺（text + layout 由用户输入）
                    val base = pal["base"]
                    drawRoundRect(
                        brush = Brush.verticalGradient(
                            listOf(
                                androidx.compose.ui.graphics.lerp(base, Color.White, 0.10f),
                                base,
                                androidx.compose.ui.graphics.lerp(base, Color.Black, 0.10f)
                            )
                        ),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(radiusPx, radiusPx)
                    )
                    // 空文字时**不画字**：空就该是干净的底色，打字了才开始平铺。
                    val content = text
                    val ts0 = TextStyle(fontSize = 40.sp, fontWeight = FontWeight.Bold)
                    val m0 = textMeasurer.measure(AnnotatedString(content), ts0)
                    if (content.isNotBlank()) if (layout == 3) {
                        // 居中大字（宽 74%）：去掉底衬与浮雕，只留单层文字
                        val s2 = (w * 0.74f) / m0.size.width.coerceAtLeast(1)
                        val tsBig = TextStyle(fontSize = (40 * s2).sp, fontWeight = FontWeight.Bold)
                        // 无宽度约束预排版 + 用 TextLayoutResult 绘制（drawText 简便重载会按画布宽重新排版导致意外换行）
                        val mbig = textMeasurer.measure(
                            AnnotatedString(content), tsBig,
                            constraints = androidx.compose.ui.unit.Constraints()
                        )
                        drawText(
                            mbig,
                            topLeft = Offset((w - mbig.size.width) / 2f, (h - mbig.size.height) / 2f),
                            color = Color.White.copy(alpha = 0.92f)
                        )
                    } else {
                        // 平铺：0 网格对齐 / 1 错行（砖墙）/ 2 斜向（-18° 旋转）
                        // 字宽 28%、水平步长 1.15、垂直步长 1.45（手机端用户要求提高密度后的参数）
                        val s1 = (w * 0.28f) / m0.size.width.coerceAtLeast(1)
                        val ts = TextStyle(fontSize = (40 * s1).sp, fontWeight = FontWeight.Bold)
                        val m = textMeasurer.measure(
                            AnnotatedString(content), ts,
                            constraints = androidx.compose.ui.unit.Constraints()
                        )
                        val tw = m.size.width.toFloat().coerceAtLeast(1f)
                        val th = m.size.height.toFloat()
                        fun stamp(x: Float, y: Float) {
                            drawText(m, topLeft = Offset(x, y), color = Color.White.copy(alpha = 0.55f))
                        }
                        var y = -th
                        var row = 0
                        while (y < h + th) {
                            val off = if (layout == 1 && row % 2 == 1) tw * 0.55f else 0f
                            var x = -tw + off
                            while (x < w + tw) {
                                if (layout == 2) {
                                    rotate(-18f, pivot = Offset(w / 2f, h / 2f)) { stamp(x, y) }
                                } else {
                                    stamp(x, y)
                                }
                                x += tw * 1.15f
                            }
                            y += th * 1.45f
                            row++
                        }
                    }
                }
                else -> { // 素色（只保留上下渐变）
                    val base = pal["base"]
                    drawRoundRect(
                        brush = Brush.verticalGradient(
                            listOf(
                                androidx.compose.ui.graphics.lerp(base, Color.White, 0.10f),
                                base,
                                androidx.compose.ui.graphics.lerp(base, Color.Black, 0.10f)
                            )
                        ),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(radiusPx, radiusPx)
                    )
                }
            }
            // —— 统一装订线（细折痕：窄影 + 细线，不再压大色块）——
            val creaseX = w * 0.12f
            drawRect(
                brush = Brush.horizontalGradient(
                    listOf(Color.Black.copy(alpha = 0.1f), Color.Transparent)
                ),
                topLeft = Offset(creaseX, 0f),
                size = androidx.compose.ui.geometry.Size(w * 0.028f, h)
            )
            drawLine(
                Color.Black.copy(alpha = 0.2f),
                start = Offset(creaseX, 0f), end = Offset(creaseX, h),
                strokeWidth = 1.5f
            )
            // 其余拟物光影/暗角/颗粒/内缘高光/落影已按手机端用户要求全部取消
        }
    }
}
