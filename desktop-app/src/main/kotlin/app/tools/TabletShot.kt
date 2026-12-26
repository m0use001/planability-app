package app.tools

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import app.MainPage
import app.ai.ShellWiring
import app.ui.AppTheme
import io.github.m0use001.planability.desktop.core.DesktopPaths
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

/**
 * 平板模式整页离屏出图（与手机 1600×1000dp 同尺寸）——给「桌面壳 vs 手机平板形态」并排对账用。
 *
 * 为什么要有它：壳此前从未和手机并排看过（pc-b 12-09 日志「宽屏并排截图记入统一视觉验收轮」
 * 一直没做），页面各自照 Electron/默认 M3 想象，越写越偏（2026-12-19 用户「跟手机端平板形态完全不同」）。
 * 纪律：**改任何页面的视觉，先跑这个出图，与手机同尺寸截图并排看**。
 *
 * 完全无头：不开窗口、不抢焦点，页面渲染进 [ImageComposeScene] 后直接写 PNG。
 * 密度 1.0（= 手机虚拟屏 dpi 160），1600×1000 像素即 1600×1000dp。
 *
 * 数据**只走副本**：必须给 `TABLETSHOT_DATA_ROOT`（appRoot 的副本：config.json + data/）。
 * 不许对着用户正在运行的真数据目录起第二个进程——数据目录是单写者契约（见 InstanceLock）。
 * 出图不问模型：gradle 任务把本地通道指到死端口，到期轮询就算撞上也发不出请求。
 *
 * 环境变量：
 *  - `TABLETSHOT_DATA_ROOT` 数据副本的应用根（缺省直接退出 2）；
 *  - `TABLETSHOT_OUT` 输出目录（缺省 tmp/tablet-shot）；
 *  - `TABLETSHOT_PAGES` 逗号分隔页键（home/plan/focus/notes/info/profile，或 info:automations 等子页）；
 *  - `TABLETSHOT_DARK` true/false（缺省 true）；`TABLETSHOT_SUFFIX` 文件名后缀（如 -light）。
 * 运行：`gradlew :desktop-app:tabletshot -Dorg.gradle.java.home=D:/code/JDK21`
 */
fun main() {
    val dataRoot = System.getenv("TABLETSHOT_DATA_ROOT")
    if (dataRoot.isNullOrBlank()) {
        System.err.println("TABLETSHOT_REFUSED: 必须给 TABLETSHOT_DATA_ROOT（数据副本），不许直读真数据目录")
        exitProcess(2)
    }
    DesktopPaths.dataRootOverride = File(dataRoot, "data")
    val outDir = Path.of(System.getenv("TABLETSHOT_OUT") ?: "tmp/tablet-shot")
    val width = (System.getenv("TABLETSHOT_W") ?: "1600").toInt()
    val height = (System.getenv("TABLETSHOT_H") ?: "1000").toInt()
    val dark = (System.getenv("TABLETSHOT_DARK") ?: "true").toBoolean()
    val suffix = System.getenv("TABLETSHOT_SUFFIX") ?: ""
    val pages = (System.getenv("TABLETSHOT_PAGES") ?: "home,plan,focus,notes,info,profile")
        .split(',').map { it.trim() }.filter { it.isNotEmpty() }

    runBlocking {
        Files.createDirectories(outDir)
        val wiring = ShellWiring.create()
        var failures = 0
        for (raw in pages) {
            val parts = raw.split(':', limit = 2)
            val page = parts[0]
            val sub = parts.getOrNull(1)
            // profile:<枚举名>（如 profile:Appearance）= 直接落到「我的」的某个二级页
            val profileSub = if (page == "profile" && sub != null) {
                runCatching { app.ui.profile.ProfileSub.valueOf(sub) }.getOrNull()
            } else null
            // 文件名里的冒号换成连字符（Windows 文件名不许有冒号）
            val file = outDir.resolve("${raw.replace(':', '-')}$suffix.png")
            try {
                val scene = ImageComposeScene(
                    width = width,
                    height = height,
                    density = Density(1f),
                    content = {
                        AppTheme(dark = dark) {
                            MainPage(
                                wiring = wiring,
                                initialPage = if (profileSub != null) "profile" else (sub ?: page),
                                initialInfoSub = if (profileSub == null) sub else null,
                                initialProfileSub = profileSub,
                            )
                        }
                    },
                )
                // 多渲几帧：LaunchedEffect / 协程读数 / 字体异步加载要时间跑完
                var image = scene.render()
                repeat(12) { delay(150); image = scene.render() }
                Files.write(file, image.encodeToData()!!.bytes)
                scene.close()
                println("TABLETSHOT ok $raw -> $file")
            } catch (t: Throwable) {
                failures++
                System.err.println("TABLETSHOT FAIL $raw ${t::class.simpleName}: ${t.message}")
                t.printStackTrace()
            }
        }
        wiring.close()
        println("TABLETSHOT END " + if (failures > 0) "failures=$failures" else "all ${pages.size} pages ok")
        exitProcess(if (failures > 0) 1 else 0)
    }
}
