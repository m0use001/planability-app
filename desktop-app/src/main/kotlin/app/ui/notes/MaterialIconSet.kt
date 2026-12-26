package app.ui.notes

import androidx.compose.material.icons.Icons
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.graphics.vector.VectorGroup
import androidx.compose.ui.graphics.vector.VectorNode
import java.io.File
import java.util.jar.JarFile

/**
 * Material 图标集合：全部 filled 图标，**扫 classpath jar 枚举**。
 * 从手机端 `ui/notes/MaterialIconSet.kt` 桌面化（P1）：绘制改走 Compose Path
 * （手机版用 android.graphics.Path + nativeCanvas，桌面没有那条通道）。
 *
 * ## 为什么扫描而不是手写清单
 * `material-icons-extended` 有三千多个图标，写一份清单既冗长又会随依赖升级而过时。
 *
 * ## 桌面怎么扫（对应手机版的 dex 扫描）
 * JVM 没有「列出所有类」的入口，但有 jar：图标是 `filled.XxxKt` 的顶层扩展属性，
 * 编译成 `androidx/compose/material/icons/filled/XxxKt.class`。沿 material-icons*
 * jar 的条目扫类名（只读字符串，不加载类，首次几十毫秒），[vectorOf] 用到哪个
 * 图标才 `Class.forName` + 调那个静态 getter，结果缓存。与手机端同构。
 *
 * ## 为什么不用 Compose 的 `draw(ImageVector)`
 * 与手机端同因：`ImageVector` 没有公开的 paths 访问器（PathComponent 是 internal），
 * 自己遍历 group、反射拿 pathData、解析成 Compose Path 再 drawPath——
 * 桌面顺带省掉了 nativeCanvas/Paint 的桥接。
 *
 * ## 下标区间（与 ◆ 图标共用 `coverIcon` 一个 Int）
 * ```
 * [0, COUNT)                     ◆ 单面平铺（素材包未注册=空池）
 * [COUNT, 2*COUNT)               ◆ 等距立方体
 * [2*COUNT, 2*COUNT + COUNT)     Material 图标
 * ```
 */
object MaterialIconSet {

    /** 图标所在的包（顶层扩展属性按文件归在这里，每个图标一个 `XxxKt` 类）。 */
    private const val PKG = "androidx.compose.material.icons.filled."
    private const val DIR = "androidx/compose/material/icons/filled/"

    /**
     * 全部 filled 图标名（去掉 `Kt` 后缀），按字母序——顺序稳定。
     * 只是**类名字符串**：`Class.forName` 一次都没有发生。
     * 真正的 ImageVector 延迟到 [vectorOf]。
     */
    val NAMES: List<String> by lazy(LazyThreadSafetyMode.NONE) { scanNames() }

    /**
     * 扫 material-icons* jar 拿图标类名。
     *
     * 走 `java.class.path`：文件名含 "material-icons" 的 jar 都收（core + extended 都要——
     * core 只有三十来个核心图标，三千多个在 extended）。Gradle test 与
     * collectRuntimeLibs 平铺后的运行时两条路径下这都成立。
     * 找不到 jar（未知打包形态）就退回空表——封面图标款退化成「没有图标可选」，
     * 比画崩溃好；测试门盯着 COUNT>0。
     */
    private fun scanNames(): List<String> {
        val out = HashSet<String>(4096)
        val fromCp = (System.getProperty("java.class.path") ?: "")
            .split(File.pathSeparator)
            .map { File(it) }
            .filter { it.isFile && it.name.lowercase().contains("material-icons") && it.name.endsWith(".jar") }
        val jars: List<File> = if (fromCp.isNotEmpty()) fromCp else {
            // 兜底：classpath 形态异常时按 Icons 类自己的 codeSource 找 core jar（至少核心图标可用）
            val loc = runCatching { Icons::class.java.protectionDomain.codeSource.location }.getOrNull()
            val f = loc?.let { runCatching { File(it.toURI()) }.getOrNull() }
            if (f != null && f.isFile) listOf(f) else emptyList()
        }
        for (jar in jars) {
            runCatching {
                val jf = JarFile(jar)
                try {
                    val entries = jf.entries()
                    while (entries.hasMoreElements()) {
                        val e = entries.nextElement()
                        if (!e.name.startsWith(DIR) || !e.name.endsWith("Kt.class")) continue
                        val name = e.name
                            .removePrefix(DIR).removeSuffix("Kt.class")
                        // 子包（Foo$Bar 或 Foo/Bar）与空名都不算图标
                        if (name.isEmpty() || name.contains('/') || name.contains('$')) continue
                        out += name
                    }
                } finally {
                    jf.close()
                }
            }
        }
        return out.sorted()
    }

    val COUNT: Int get() = NAMES.size

    /**
     * 反射取一个图标的 ImageVector：类 + 一个「以 Icons.Filled 为唯一参数」的静态方法。
     * 失败的图标也记进缓存（containsKey 判缓存），避免每次绘制都重试。
     */
    private val vectors = HashMap<Int, ImageVector?>()

    fun vectorOf(entry: Int): ImageVector? {
        if (vectors.containsKey(entry)) return vectors[entry]
        val name = NAMES.getOrNull(entry)
        val v = if (name == null) null else runCatching {
            val cls = Class.forName(PKG + name + "Kt")
            val m = cls.declaredMethods.firstOrNull { f ->
                f.returnType == ImageVector::class.java &&
                    f.parameterCount == 1 &&
                    f.parameterTypes[0] == Icons.Filled::class.java
            } ?: return@runCatching null
            m.invoke(null, Icons.Filled) as? ImageVector
        }.getOrNull()
        vectors[entry] = v
        return v
    }

    /**
     * Material 图标在 `coverIcon` 里的起点（跟在 ◆ 的单面 + 等距两段之后）。
     * 素材包未注册（桌面当前）时 MC 池为空，Material 池从 0 起算。
     */
    val offset: Int get() = CoverArtPack.iconCount * 2

    fun isMaterial(index: Int): Boolean = index >= offset

    fun entryOf(index: Int): Int = (index - offset).coerceIn(0, (COUNT - 1).coerceAtLeast(0))

    /**
     * 在 `(cx, cy)` 中心、边长 [cellDesign] 的范围内画一个 Material 图标。
     *
     * [cellDesign] 与 [cx]/[cy] 都是**设计空间**坐标，内部走 X() 换算——
     * 与封面素材包的图标同一套约定（设计空间 1000×1120，横向用 X() 换算）。
     * 高度也用 X() 而不是 Y()，理由见手机端 drawMcFlat（Y() 的分母不同会把形状拉长）。
     *
     * @param tint 图标颜色。这些图标是单色矢量，默认黑色；画在深底上要传亮色。
     */
    fun DrawScope.drawMaterialIcon(
        index: Int,
        cellDesign: Float,
        cx: Float,
        cy: Float,
        tint: Color? = null,
        alpha: Float = 1f
    ) {
        val entry = entryOf(index)
        val vector = vectorOf(entry) ?: return

        val side = X(cellDesign)   // 统一按水平比例换算，保持正方形
        val tlX = X(cx) - side / 2f
        val tlY = Y(cy) - side / 2f
        val scaleF = side / vector.viewportWidth

        val base = tint ?: Color.Black
        val color = base.copy(alpha = base.alpha * alpha.coerceIn(0f, 1f))

        translate(tlX, tlY) {
            scale(scaleF, scaleF, pivot = Offset.Zero) {
                drawGroup(vector.root, color)
            }
        }
    }

    /**
     * 递归画一个 group：先应用它自身的变换，再画它的 path 与子 group。
     * 变换顺序与手机版一致（translate → scale[pivot 0,0] → rotate[pivot 点]）。
     */
    private fun DrawScope.drawGroup(g: VectorGroup, color: Color) {
        val hasXform = g.rotation != 0f || g.scaleX != 1f || g.scaleY != 1f ||
            g.translationX != 0f || g.translationY != 0f
        val drawChildren: DrawScope.() -> Unit = {
            for (node in g) {
                if (node is VectorGroup) {
                    drawGroup(node, color)
                } else {
                    // path 数据在 PathComponent 里，它在源码里是 internal（编译期不可见），
                    // 但运行时是 public 类、`getPathData()` 也是 public 方法。
                    val nodes = runCatching {
                        @Suppress("UNCHECKED_CAST")
                        node.javaClass.getMethod("getPathData").invoke(node) as? List<PathNode>
                    }.getOrNull()
                    if (!nodes.isNullOrEmpty()) {
                        drawPath(pathOf(nodes, fillTypeOf(node)), color)
                    }
                }
            }
        }
        if (!hasXform) {
            drawChildren()
            return
        }
        translate(g.translationX, g.translationY) {
            val scaled: DrawScope.() -> Unit =
                if (g.scaleX != 1f || g.scaleY != 1f) {
                    { scale(g.scaleX, g.scaleY, pivot = Offset.Zero) { drawChildren() } }
                } else drawChildren
            if (g.rotation != 0f) {
                rotate(g.rotation, pivot = Offset(g.pivotX, g.pivotY)) { scaled() }
            } else {
                scaled()
            }
        }
    }

    /**
     * 每条 path 的填充规则：Material 里两种都有（EvenOdd 的必须挖空）。
     * 反射不到就退回 Winding——最坏是该镂空的地方没镂空，比画碎好。
     */
    private fun fillTypeOf(node: VectorNode): PathFillType {
        val name = runCatching { node.javaClass.getMethod("getFillType").invoke(node) }
            .getOrNull()?.toString() ?: return PathFillType.NonZero
        return if (name.contains("EvenOdd")) PathFillType.EvenOdd
        else PathFillType.NonZero
    }

    /**
     * 把一组 `PathNode` 解析成 Compose 的 [Path]。
     *
     * 这里是手写的——Compose 没把 `PathParser` 的 public 解析函数暴露出来，
     * 但 `PathNode` 的七个子类都是 public，按类别分支即可。
     *
     * 反射曲线（S/s/T/t）的基准是**上一个曲线的第二控制点**，不是子路径起点；
     * 前一个命令不是曲线时按 SVG 规范「反射点 = 当前点」。
     */
    private fun pathOf(nodes: List<PathNode>, fillType: PathFillType = PathFillType.NonZero): Path {
        val p = Path()
        p.fillType = fillType
        var cx = 0f
        var cy = 0f
        var startX = 0f
        var startY = 0f
        var lastC2x = 0f
        var lastC2y = 0f

        fun anchor(x: Float, y: Float) {
            startX = x; startY = y
            lastC2x = x; lastC2y = y
        }

        fun nonCurve() {
            lastC2x = cx; lastC2y = cy
        }

        for (n in nodes) {
            when (n) {
                is PathNode.MoveTo -> {
                    cx = n.x; cy = n.y
                    p.moveTo(cx, cy); anchor(cx, cy)
                }
                is PathNode.LineTo -> {
                    cx = n.x; cy = n.y
                    p.lineTo(cx, cy); nonCurve()
                }
                is PathNode.HorizontalTo -> {
                    cx = n.x
                    p.lineTo(cx, cy); nonCurve()
                }
                is PathNode.VerticalTo -> {
                    cy = n.y
                    p.lineTo(cx, cy); nonCurve()
                }
                is PathNode.RelativeMoveTo -> {
                    cx += n.dx; cy += n.dy
                    p.moveTo(cx, cy); anchor(cx, cy)
                }
                is PathNode.RelativeLineTo -> {
                    cx += n.dx; cy += n.dy
                    p.lineTo(cx, cy); nonCurve()
                }
                is PathNode.RelativeHorizontalTo -> {
                    cx += n.dx
                    p.lineTo(cx, cy); nonCurve()
                }
                is PathNode.RelativeVerticalTo -> {
                    cy += n.dy
                    p.lineTo(cx, cy); nonCurve()
                }
                is PathNode.CurveTo -> {
                    p.cubicTo(n.x1, n.y1, n.x2, n.y2, n.x3, n.y3)
                    cx = n.x3; cy = n.y3
                    lastC2x = n.x2; lastC2y = n.y2
                }
                is PathNode.RelativeCurveTo -> {
                    // 终点字段是 dx3/dy3（不是 dx/dy）——RelativeCurveTo 有三对值
                    val sx = cx
                    val sy = cy
                    p.cubicTo(
                        sx + n.dx1, sy + n.dy1,
                        sx + n.dx2, sy + n.dy2,
                        sx + n.dx3, sy + n.dy3
                    )
                    cx += n.dx3; cy += n.dy3
                    lastC2x = sx + n.dx2; lastC2y = sy + n.dy2
                }
                is PathNode.QuadTo -> {
                    p.quadraticTo(n.x1, n.y1, n.x2, n.y2)
                    cx = n.x2; cy = n.y2
                    lastC2x = n.x1; lastC2y = n.y1
                }
                is PathNode.RelativeQuadTo -> {
                    val qx = cx + n.dx1
                    val qy = cy + n.dy1
                    cx += n.dx2; cy += n.dy2
                    p.quadraticTo(qx, qy, cx, cy)
                    lastC2x = qx; lastC2y = qy
                }
                is PathNode.ReflectiveCurveTo -> {
                    // `S x1 y1 x2 y2`：(x1,y1) 是**第二控制点**，(x2,y2) 才是终点。
                    // 旧实现把 n.x1 当成终点、n.x2/y2 整个丢掉——圆形轮廓因此画不闭合。
                    val c1x = 2f * cx - lastC2x
                    val c1y = 2f * cy - lastC2y
                    p.cubicTo(c1x, c1y, n.x1, n.y1, n.x2, n.y2)
                    cx = n.x2; cy = n.y2
                    lastC2x = n.x1; lastC2y = n.y1
                }
                is PathNode.RelativeReflectiveCurveTo -> {
                    val c1x = 2f * cx - lastC2x
                    val c1y = 2f * cy - lastC2y
                    val c2x = cx + n.dx1
                    val c2y = cy + n.dy1
                    val ex = cx + n.dx2
                    val ey = cy + n.dy2
                    p.cubicTo(c1x, c1y, c2x, c2y, ex, ey)
                    cx = ex; cy = ey
                    lastC2x = c2x; lastC2y = c2y
                }
                is PathNode.ReflectiveQuadTo -> {
                    val qx = 2f * cx - lastC2x
                    val qy = 2f * cy - lastC2y
                    p.quadraticTo(qx, qy, n.x, n.y)
                    cx = n.x; cy = n.y
                    lastC2x = qx; lastC2y = qy
                }
                is PathNode.RelativeReflectiveQuadTo -> {
                    val qx = 2f * cx - lastC2x
                    val qy = 2f * cy - lastC2y
                    cx += n.dx; cy += n.dy
                    p.quadraticTo(qx, qy, cx, cy)
                    lastC2x = qx; lastC2y = qy
                }
                is PathNode.ArcTo -> {
                    // arcStartX/Y 是绝对终点（名字有误导，实际是 SVG `A` 的 x,y）。
                    val nx = n.arcStartX
                    val ny = n.arcStartY
                    drawSvgArc(p, cx, cy, nx, ny,
                        n.horizontalEllipseRadius, n.verticalEllipseRadius,
                        n.theta, n.isMoreThanHalf, n.isPositiveArc)
                    cx = nx; cy = ny
                    nonCurve()
                }
                is PathNode.RelativeArcTo -> {
                    // 相对终点 = 当前点 + 偏移。旧版写成 `cx = arcStartDx`（拿偏移当绝对值），
                    // path 直接跳到左上角，封面上那条飞出去的白线就是它。
                    val nx = cx + n.arcStartDx
                    val ny = cy + n.arcStartDy
                    drawSvgArc(p, cx, cy, nx, ny,
                        n.horizontalEllipseRadius, n.verticalEllipseRadius,
                        n.theta, n.isMoreThanHalf, n.isPositiveArc)
                    cx = nx; cy = ny
                    nonCurve()
                }
                is PathNode.Close -> {
                    p.close()
                    cx = startX; cy = startY
                    nonCurve()
                }
            }
        }
        return p
    }

    /**
     * 画一条 SVG 弧：把「终点式」参数转成「圆心式」再分段贝塞尔逼近。
     * 逻辑与手机端逐行同源（SVG 规范 F.6.5/F.6.6）；拿不准时宁可少画不能跳走。
     */
    private fun drawSvgArc(
        p: Path,
        x1: Float, y1: Float,          // 当前点
        x2: Float, y2: Float,          // 终点
        rxIn: Float, ryIn: Float,
        thetaDeg: Float,               // x 轴转角（度）
        largeArc: Boolean,
        positive: Boolean
    ) {
        val rx = kotlin.math.abs(rxIn)
        val ry = kotlin.math.abs(ryIn)
        if (rx == 0f || ry == 0f || (x1 == x2 && y1 == y2)) {
            p.lineTo(x2, y2)
            return
        }
        val phi = Math.toRadians(thetaDeg.toDouble())
        val cosP = kotlin.math.cos(phi)
        val sinP = kotlin.math.sin(phi)
        val dx = (x1 - x2) / 2.0
        val dy = (y1 - y2) / 2.0
        val x1p = cosP * dx + sinP * dy
        val y1p = -sinP * dx + cosP * dy

        // 半径不够大时按比例放大（F.6.6）
        var rrX = rx.toDouble()
        var rrY = ry.toDouble()
        val lam = (rrX * rrX * rrY * rrY - rrX * rrX * y1p * y1p - rrY * rrY * x1p * x1p) /
            (rrX * rrX * y1p * y1p + rrY * rrY * x1p * x1p)
        if (lam > 0.0) {
            val s = kotlin.math.sqrt(lam)
            rrX *= s
            rrY *= s
        }

        val sign = if (largeArc == positive) -1.0 else 1.0
        val num = rrX * rrX * rrY * rrY - rrX * rrX * y1p * y1p - rrY * rrY * x1p * x1p
        val den = rrX * rrX * y1p * y1p + rrY * rrY * x1p * x1p
        val co = sign * kotlin.math.sqrt(kotlin.math.max(0.0, num / den))
        val cxp = co * (rrX * y1p / rrY)
        val cyp = -co * (rrY * x1p / rrX)
        val cx = cosP * cxp - sinP * cyp + (x1 + x2) / 2.0
        val cy = sinP * cxp + cosP * cyp + (y1 + y2) / 2.0

        fun angle(ux: Double, uy: Double, vx: Double, vy: Double): Double {
            val d = (ux * vx + uy * vy) /
                (kotlin.math.hypot(ux, uy) * kotlin.math.hypot(vx, vy))
            val a = kotlin.math.acos(d.coerceIn(-1.0, 1.0))
            return if (ux * vy - uy * vx < 0) -a else a
        }
        val theta1 = angle(1.0, 0.0, (x1p - cxp) / rrX, (y1p - cyp) / rrY)
        var sweep = angle((x1p - cxp) / rrX, (y1p - cyp) / rrY,
            (-x1p - cxp) / rrX, (-y1p - cyp) / rrY)
        if (!positive && sweep > 0) sweep -= 2 * Math.PI
        if (positive && sweep < 0) sweep += 2 * Math.PI

        // ---- 世界系里取圆上一点与切向（把 phi 旋转加回去）----
        fun ptAt(a: Double): DoubleArray {
            val ux = rrX * kotlin.math.cos(a)
            val uy = rrY * kotlin.math.sin(a)
            return doubleArrayOf(cosP * ux - sinP * uy + cx, sinP * ux + cosP * uy + cy)
        }

        val startPt = ptAt(theta1)
        // 自检：算出来的起点必须落在当前点上。对不上说明中间哪一步换算错了，
        // 宁可退回直线（形状还能认），也不要画一条碎裂的路径出去。
        if (kotlin.math.hypot(startPt[0] - x1, startPt[1] - y1) >
            kotlin.math.max(rrX, rrY) * 0.5
        ) {
            p.lineTo(x2, y2)
            return
        }

        // 每段最多 90°：cubic 的 k = 4/3·tan(Δ/4)，段越大误差越明显
        val segCount = kotlin.math.max(
            1, kotlin.math.ceil(kotlin.math.abs(sweep) / (Math.PI / 2)).toInt()
        )
        val seg = sweep / segCount
        var a = theta1
        repeat(segCount) {
            val a1 = a + seg
            val s = ptAt(a)
            val e = ptAt(a1)
            // 端点切向（未旋转的椭圆切线），再按 phi 转到世界系
            val t0x = -rrX * kotlin.math.sin(a)
            val t0y = rrY * kotlin.math.cos(a)
            val t1x = -rrX * kotlin.math.sin(a1)
            val t1y = rrY * kotlin.math.cos(a1)
            val w0x = cosP * t0x - sinP * t0y
            val w0y = sinP * t0x + cosP * t0y
            val w1x = cosP * t1x - sinP * t1y
            val w1y = sinP * t1x + cosP * t1y
            val k = 4.0 / 3.0 * kotlin.math.tan((a1 - a) / 4.0)
            p.cubicTo(
                (s[0] + k * w0x).toFloat(), (s[1] + k * w0y).toFloat(),
                (e[0] - k * w1x).toFloat(), (e[1] - k * w1y).toFloat(),
                e[0].toFloat(), e[1].toFloat()
            )
            a = a1
        }
        // 最后一段的理论终点就是 SVG 的终点；浮点误差置零，避免收尾时留一条发丝
        p.lineTo(x2, y2)
    }
}
