package app.shell

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.ptr.IntByReference

/**
 * 系统标题栏切深色（DWM immersive dark mode，2026-12-19 用户点名「顶部突兀」：
 * 白色系统标题条盖在深色内容上=一条突兀白带）。
 * 只影响标题栏配色，不动窗口装饰/可拖拽；任何失败静默（runCatching）——纯外观增强，绝不挡启动。
 */
object DarkTitleBar {
	private interface DwmApi : Library {
		fun DwmSetWindowAttribute(hwnd: Pointer, attr: Int, value: Pointer, size: Int): Int
	}

	private val dwm: DwmApi? = runCatching { Native.load("dwmapi", DwmApi::class.java) }.getOrNull()

	fun apply(window: java.awt.Window) {
		runCatching {
			// 用 AWT 组件的 HWND（FindWindow 按标题在 Compose 窗口上找不到——实测返回 0）
			val pointer = com.sun.jna.Native.getWindowPointer(window) ?: return
			val v = IntByReference(1)
			// 20 = DWMWA_USE_IMMERSIVE_DARK_MODE（Win10 2004+）；19 = 旧版同一属性的前身
			dwm?.DwmSetWindowAttribute(pointer, 20, v.pointer, 4)
			dwm?.DwmSetWindowAttribute(pointer, 19, v.pointer, 4)
		}
	}
}
