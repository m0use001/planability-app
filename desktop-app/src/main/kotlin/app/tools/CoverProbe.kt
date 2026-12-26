package app.tools

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import app.ui.notes.COVER_ICON
import app.ui.notes.COVER_SOLID
import app.ui.notes.COVER_TEXT
import app.ui.notes.CoverPalettes
import app.ui.notes.coverBaseStyle
import app.ui.notes.coverPaletteIndex
import app.ui.notes.drawCoverArtDeco
import app.ui.notes.drawCoverBauhaus
import app.ui.notes.drawCoverBlueprint
import app.ui.notes.drawCoverChinese
import app.ui.notes.drawCoverConstructivism
import app.ui.notes.drawCoverContour
import app.ui.notes.drawCoverGlitch
import app.ui.notes.drawCoverIcon
import app.ui.notes.drawCoverLowPoly
import app.ui.notes.drawCoverMemphis
import app.ui.notes.drawCoverMondrian
import app.ui.notes.drawCoverMorandi
import app.ui.notes.drawCoverOpArt
import app.ui.notes.drawCoverPaperCut
import app.ui.notes.drawCoverStarChart
import app.ui.notes.drawCoverSwiss
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.system.exitProcess

/**
 * 封面族离屏渲染探针（P1 门）：15 款矢量 + 素色 + 文字 + 图标逐款真渲染到 PNG。
 *
 * 渲染走屏幕外（x=-3200）的无边框 Compose 窗口——ImageBitmap 工厂要求 PlatformGraphics
 * 已注册，而注册发生在 Compose 窗口初始化（无公开的无头注册 API）；第一帧后即 free。
 *
 * 会红的判据（任一不满足进程退出 1）：
 *  1. 每款 draw 函数跑完不抛异常（任何绘制路径断掉=红）；
 *  2. 每张快照非空白：唯一颜色数 ≥ 4（渐变/图案天然远超；纯色单点=红）；
 *  3. 非透明像素占比 ≥ 60%（图案款全部铺底色；透明=红）。
 *
 * 逐款**人眼对账**不在这里——那是统一视觉验收轮的事（截图评审，与手机端同方法）。
 * 运行：`gradlew :desktop-app:coverprobe`；输出 `tmp/coverprobe/<名>.png`。
 */
fun main() = application {
    val state = rememberWindowState(
        position = WindowPosition((-3200).dp, 0.dp),
        width = 340.dp, height = 380.dp,
    )
    Window(
        onCloseRequest = { exitProcess(0) },
        state = state,
        undecorated = true,
    ) {
        LaunchedEffect(Unit) {
            // 等两帧：PlatformGraphics 注册完成（ImageBitmap 工厂才可用）
            withFrameNanos { }
            withFrameNanos { }
            val failures = renderAll()
            println("COVERPROBE END " + if (failures > 0) "failures=$failures" else "all ${STYLES.size} styles ok")
            exitProcess(if (failures > 0) 1 else 0)
        }
    }
}

private val STYLES = listOf(
    "solid" to COVER_SOLID, "bauhaus" to 0, "swiss" to 1, "memphis" to 2,
    "constructivism" to 3, "opart" to 4, "lowpoly" to 5, "blueprint" to 6,
    "contour" to 7, "papercut" to 8, "artdeco" to 9, "starchart" to 10,
    "morandi" to 11, "glitch" to 12, "chinese" to 13, "mondrian" to 14,
    "text" to COVER_TEXT, "icon" to COVER_ICON,
)

private fun renderAll(): Int {
    val outDir = Path.of(System.getProperty("app.cover.out") ?: "tmp/coverprobe")
    Files.createDirectories(outDir)

    val w = 300
    val h = 336
    val density = Density(1f)
    val drawScope = CanvasDrawScope()

    var failures = 0
    for ((name, base) in STYLES) {
        val bitmap = ImageBitmap(w, h)
        val canvas = Canvas(bitmap)
        try {
            drawScope.draw(density, LayoutDirection.Ltr, canvas, Size(w.toFloat(), h.toFloat())) {
                val style = coverBaseStyle(base)
                val pal = CoverPalettes.of(style)
                    .getOrElse(CoverPalettes.clampPalette(style, coverPaletteIndex(base))) {
                        CoverPalettes.of(COVER_SOLID).first()
                    }
                when (style) {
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
                    COVER_ICON -> drawCoverIcon(pal, icon = 0, layout = 0)
                    else -> {
                        // 素色/文字款的底（与 NotebookCover 的 else 分支同一渐变；
                        // 文字平铺依赖 TextMeasurer，探针只验底渐变）
                        val base2 = pal["base"]
                        drawRoundRect(
                            brush = androidx.compose.ui.graphics.Brush.verticalGradient(
                                listOf(
                                    lerp(base2, Color.White, 0.10f),
                                    base2,
                                    lerp(base2, Color.Black, 0.10f)
                                )
                            ),
                            size = size
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            println("COVERPROBE FAIL $name draw threw ${t::class.simpleName}: ${t.message}")
            failures++
            continue
        }

        val awt = bitmap.toAwtImage()
        val file = outDir.resolve("$name.png")
        ImageIO.write(awt, "png", file.toFile())

        // 活体判据：唯一颜色数 + 非透明占比
        val colors = HashSet<Int>()
        var opaque = 0
        var total = 0
        for (y in 0 until h step 2) {
            for (x in 0 until w step 2) {
                val argb = awt.getRGB(x, y)
                colors += argb
                if (argb and 0xFF000000.toInt() != 0) opaque++
                total++
            }
        }
        val opaqueRatio = opaque.toDouble() / total
        val ok = colors.size >= 4 && opaqueRatio >= 0.6
        println("COVERPROBE ${if (ok) "ok" else "FAIL"} $name colors=${colors.size} opaque=${"%.2f".format(opaqueRatio)} -> $file")
        if (!ok) failures++
    }
    return failures
}
