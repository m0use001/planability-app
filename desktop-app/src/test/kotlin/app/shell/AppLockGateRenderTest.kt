package app.shell

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 第二十二批：锁门 UI 无头渲染验收——与 tabletshot 同款 ImageComposeScene，
 * **不开窗口**（真窗口弹到用户桌面会打断用户操作，2026-12-21 实测被点名）。
 * 渲染产物落仓库根 tmp/lock-gate-shot.png 供目检；字节量断言防黑屏/空帧。
 */
class AppLockGateRenderTest {

    @Test
    fun `lock gate renders pin ui headless`() {
        val scene = ImageComposeScene(
            width = 480,
            height = 360,
            density = Density(1f),
            content = {
                app.ui.AppTheme(dark = true) {
                    AppLockGate(pin = "1234", onUnlocked = {})
                }
            },
        )
        var image = scene.render()
        // 多渲几帧：字体异步加载/首帧合成要时间（tabletshot 同口径）
        repeat(8) { Thread.sleep(100); image = scene.render() }
        val bytes = image.encodeToData()!!.bytes
        scene.close()
        assertTrue(bytes.size > 5_000, "锁门渲染帧过小（疑似空帧）：${bytes.size}B")
        java.nio.file.Files.write(
            java.nio.file.Path.of("../tmp/lock-gate-shot.png"),
            bytes,
        )
    }
}
