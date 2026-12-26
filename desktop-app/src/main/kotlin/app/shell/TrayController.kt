package app.shell

import java.awt.Color
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.image.BufferedImage

/**
 * 托盘（P0 门 1）：java.awt.SystemTray，对标 Electron `new Tray`（desktop/main/index.ts setupTray）。
 * 菜单语义照 Electron：状态行 + 打开主窗 + 退出；另加「降级入口」承接热键注册失败的键位功能。
 *
 * 图标（第十四批「图标要统一」）：用正式应用图标 `/icon.png`（与窗口图标、打包 exe 图标
 * 同源 desktop/resources/icon.png）；资源缺失时才退主题蓝圆角块兜底（不让托盘直接挂）。
 */
class TrayController(
    private val onShowMain: () -> Unit,
    private val onQuit: () -> Unit,
    /** 热键降级入口：label=功能名，注册失败的键自动落到这里。 */
    private val fallbackEntries: List<Pair<String, () -> Unit>> = emptyList(),
) {
    private var icon: TrayIcon? = null

    fun install(): Boolean {
        if (!SystemTray.isSupported()) return false
        val tray = SystemTray.getSystemTray()

        // 正式应用图标（classpath:/icon.png）；读不到才用蓝块兜底
        val real: java.awt.Image? = runCatching {
            TrayController::class.java.getResource("/icon.png")
                ?.let { java.awt.Toolkit.getDefaultToolkit().getImage(it) }
        }.getOrNull()
        val img: java.awt.Image = real ?: run {
            val block = BufferedImage(ICON_SIZE, ICON_SIZE, BufferedImage.TYPE_INT_ARGB)
            val g = block.createGraphics()
            g.color = ICON_COLOR
            g.fillRoundRect(2, 2, ICON_SIZE - 4, ICON_SIZE - 4, 10, 10)
            g.dispose()
            block
        }

        val popup = PopupMenu()
        val status = MenuItem("Planability · Compose（P0 壳）")
        status.isEnabled = false
        popup.add(status)
        popup.addSeparator()
        popup.add(MenuItem("打开主窗").apply { addActionListener { onShowMain() } })
        fallbackEntries.forEach { (label, action) ->
            popup.add(MenuItem("$label（热键已占用·降级）").apply { addActionListener { action() } })
        }
        popup.addSeparator()
        popup.add(MenuItem("退出").apply { addActionListener { quit(tray) } })

        val ti = TrayIcon(img, "Planability", popup)
        ti.isImageAutoSize = true
        return try {
            tray.add(ti)
            icon = ti
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun quit(tray: SystemTray) {
        icon?.let { tray.remove(it) }
        onQuit()
    }

    fun uninstall() {
        icon?.let { SystemTray.getSystemTray().remove(it) }
        icon = null
    }

    companion object {
        const val ICON_SIZE = 24
        val ICON_COLOR = Color(0x0B, 0x57, 0xD0)
    }
}
