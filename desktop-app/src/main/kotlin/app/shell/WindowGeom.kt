package app.shell

import java.io.File
import java.util.Properties

/**
 * 主窗几何持久化（phone-c 2026-12-19 动效/窗口批）：尺寸与位置写
 * `appRoot/compose-window.properties`，启动读回——用户自由拖出来的长宽比重启后保留。
 *
 * 纪律（与胶囊窗 [app.ui.CapsuleWindow] 的 compose-capsule.properties 同款）：
 *  - 读失败 = 没有保存值（静默走默认），绝不挡启动；
 *  - 写失败 = 静默（磁盘满/权限不崩窗口）；
 *  - 值非法（负数/0/超解析范围）当没存过。
 */
data class WindowGeom(val widthPx: Int, val heightPx: Int, val x: Int, val y: Int)

object WindowGeomStore {
    fun load(f: File): WindowGeom? = runCatching {
        val p = Properties()
        f.inputStream().use { p.load(it) }
        val w = p.getProperty("width")?.toIntOrNull() ?: return null
        val h = p.getProperty("height")?.toIntOrNull() ?: return null
        val x = p.getProperty("x")?.toIntOrNull() ?: return null
        val y = p.getProperty("y")?.toIntOrNull() ?: return null
        if (w < MIN_PX || h < MIN_PX) null else WindowGeom(w, h, x, y)
    }.getOrNull()

    fun save(f: File, g: WindowGeom) {
        runCatching {
            f.parentFile?.mkdirs()
            val p = Properties()
            p.setProperty("width", g.widthPx.toString())
            p.setProperty("height", g.heightPx.toString())
            p.setProperty("x", g.x.toString())
            p.setProperty("y", g.y.toString())
            f.outputStream().use { p.store(it, "Planability 主窗几何（自由拖拽后保留）") }
        }
    }

    /** 自由长宽比的下限：再小 Rail(80dp)+板缝就画不下了（640×480 物理像素口径）。 */
    const val MIN_PX = 640
    const val MIN_H_PX = 480
}