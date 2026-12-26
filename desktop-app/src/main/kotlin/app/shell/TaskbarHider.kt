package app.shell

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import java.awt.Window

/**
 * 任务栏隐藏（P0 门 1）：Electron 的 `skipTaskbar: true` 在 AWT/Compose 没有直给 API。
 *
 * 两条死路（探针实测，别重踩）：
 *  - `Window.setType(Window.Type.UTILITY)`：Compose 的 Window 一旦组合就已 displayable，
 *    调用必抛 IllegalComponentStateException；
 *  - 构造参数里没有对应项。
 *
 * 正解 = 窗口 displayable 后拿 hwnd，运行时改 Win32 扩展样式：
 *   置 WS_EX_TOOLWINDOW(0x80)、清 WS_EX_APPWINDOW(0x40000) → 从任务栏消失。
 * 实测 before=0x8000000 → after=0x8000080。
 */
object TaskbarHider {

    private const val GWL_EXSTYLE = -20
    private const val WS_EX_TOOLWINDOW = 0x00000080
    private const val WS_EX_APPWINDOW = 0x00040000

    /** 对已 displayable 的 AWT 窗口生效。返回 (before, after) 便于验收断言/日志。 */
    fun hide(awt: Window): Pair<Int, Int>? {
        if (!awt.isDisplayable) return null
        val hwnd: WinDef.HWND = WinDef.HWND(Native.getWindowPointer(awt))
        val u = User32.INSTANCE
        val before = u.GetWindowLong(hwnd, GWL_EXSTYLE)
        val after = (before or WS_EX_TOOLWINDOW) and WS_EX_APPWINDOW.inv()
        u.SetWindowLong(hwnd, GWL_EXSTYLE, after)
        return before to u.GetWindowLong(hwnd, GWL_EXSTYLE)
    }

    /** 验收用：当前扩展样式里 TOOLWINDOW 是否置上。 */
    fun isToolWindow(awt: Window): Boolean {
        if (!awt.isDisplayable) return false
        val hwnd = WinDef.HWND(Native.getWindowPointer(awt))
        return (User32.INSTANCE.GetWindowLong(hwnd, GWL_EXSTYLE) and WS_EX_TOOLWINDOW) != 0
    }

    fun hwndOf(awt: Window): Long? =
        if (awt.isDisplayable) Pointer.nativeValue(Native.getWindowPointer(awt)) else null
}
