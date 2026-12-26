package app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 桌面壳 = 手机平板形态 的**会红的门**（phone-c，2026-12-19）。
 *
 * 背景：壳此前用 Material 基线蓝 + M3 默认字号 + 少一截底部内缩，从没和手机并排看过
 * （用户两次点名「跟手机端平板形态完全不同」）。这里把「和手机同源」钉成断言：
 *  ① 色板逐值 = 真机实测像素（1600×1000dp 虚拟屏截图取样，经典绿·深色）；
 *  ② 相框内缩 = 真机实测几何（上 8 / 下 16 / 左右 12）；
 *  ③ 字体单一真源（不在仓库存第二份 Google Sans Flex）；
 *  ④ 「我的」页构成 = 手机三节入口 + 右板概览，没接的二级页如实说明。
 * 每条都做过植入故障验证（改取整/改内缩/换回基线蓝 → 对应断言当场红）。
 */
class ThemeParityGuardTest {

    private fun hex(c: Color): String = "#%06X".format(c.toArgb() and 0xFFFFFF)

    /** 单测工作目录是模块目录（desktop-app/），双候选找文件；找不到直接红，绝不静默跳过。 */
    private fun path(moduleRel: String, repoRel: String): File {
        val a = File(moduleRel)
        val b = File(repoRel)
        val f = if (a.isFile) a else b
        assertTrue(f.isFile, "文件不在了：$moduleRel（候选：${a.path} / ${b.path}）")
        return f
    }

    private fun src(moduleRel: String): String =
        path(moduleRel, "desktop-app/$moduleRel").readText(Charsets.UTF_8).replace("\r\n", "\n")

    // ─────────────── ① 色板 ───────────────

    @Test
    fun `dark classic green palette equals real device pixels`() {
        // 真机 2026-12-19 实测：壳底/导航栏 #1C1D1C、板底 #252625、节块 #353735、主色 #95D69B
        val s = colorSchemeFromFixedStyle(0, dark = true)
        assertEquals("#1C1D1C", hex(s.background), "壳底（= 导航栏底）与真机不一致")
        assertEquals("#1C1D1C", hex(s.surface), "surface 必须与 background 同值（Rail 与内容区无接缝）")
        assertEquals("#252625", hex(s.surfaceContainerLow), "板底与真机不一致")
        assertEquals("#353735", hex(s.surfaceContainerHigh), "节块与真机不一致")
        assertEquals("#95D69B", hex(s.primary), "主色必须照抄内置方案「经典绿·深色」")
    }

    @Test
    fun `light classic green primary is the built-in sample and readable on white`() {
        val s = colorSchemeFromFixedStyle(0, dark = false)
        assertEquals("#2D6A3B", hex(s.primary))
        assertTrue(wcagContrast(s.primary, s.onPrimary) >= 4.5f, "浅色主按钮前景对比度不足 4.5:1")
        assertEquals(hex(s.background), hex(s.surface))
    }

    @Test
    fun `four fixed styles in the same order as the phone appearance page`() {
        assertEquals(4, FIXED_STYLE_COUNT)
        assertEquals(listOf("经典绿", "黑白", "中性", "亮蓝"), FIXED_STYLE_LABELS)
        assertEquals("#2D6A3B", hex(fixedStyleTriad(0, false)[0]))
        assertEquals("#B2C5FF", hex(fixedStyleTriad(3, true)[0]), "亮蓝·深色主色照抄内置方案")
        // 越界序号夹回合法区间（外观页点不到也不能崩）：99 → 末套，-1 → 首套
        assertEquals(fixedStyleTriad(3, true), fixedStyleTriad(99, true))
        assertEquals(fixedStyleTriad(0, false), fixedStyleTriad(-1, false))
    }

    @Test
    fun `theme source consumes the ported palette and typography`() {
        val s = src("src/main/kotlin/app/ui/AppTheme.kt")
        assertTrue("colorSchemeFromFixedStyle(" in s, "AppTheme 必须走手机同源色板")
        assertTrue("typography = AppTypography" in s, "AppTheme 必须走手机同表字号")
        for (banned in listOf("0xFFA8C7FA", "0xFF0842A0", "0xFF171717")) {
            assertTrue(banned !in s, "Material 基线蓝/中性灰回到了主题：$banned")
        }
        // 字号表与手机同值（板头 headlineSmall 22 / titleLarge 20 / bodyLarge 16）
        val t = AppTypography
        assertEquals(22f, t.headlineSmall.fontSize.value)
        assertEquals(20f, t.titleLarge.fontSize.value)
        assertEquals(16f, t.bodyLarge.fontSize.value)
        assertEquals(14f, t.bodyMedium.fontSize.value)
    }

    // ─────────────── ② 相框几何 ───────────────

    @Test
    fun `board frame insets match the real device`() {
        // 真机实测：上 8 / 下 16 / 左右 12，板间缝 12，右板 380
        assertEquals(12f, app.ui.common.BoardLayout.Gap.value)
        assertEquals(16f, app.ui.common.BoardLayout.FrameBottom.value)
        assertEquals(380f, app.ui.common.BoardLayout.DetailWidth.value)
        val s = src("src/main/kotlin/app/ui/common/SplitBoard.kt")
        // SplitBoards 与 boardFrameViewport 两处必须同源（少一处=内容与框错位）
        assertTrue(Regex("bottom = BoardLayout\\.FrameBottom").findAll(s).count() >= 2, "两处框外距都缺底部 16dp")
        assertTrue(Regex("top = BoardLayout\\.Gap - 4\\.dp").findAll(s).count() >= 2, "两处框外距都缺顶部 8dp")
    }

    // ─────────────── ③ 字体单一真源 ───────────────

    @Test
    fun `chinese rounded font is merged from phone sources`() {
        // 手机材料只有一份真源（GS Flex + 975 圆体）；桌面用的 planability-sans-*.ttf 是离线合成产物
        assertTrue(path("../app/src/main/res/font/googlesansflex.ttf", "app/src/main/res/font/googlesansflex.ttf").length() > 100_000)
        assertTrue(path("../app/src/main/res/font/yuan975_400.ttf", "app/src/main/res/font/yuan975_400.ttf").length() > 100_000)
        for (w in listOf(400, 700)) {
            assertTrue(path("../desktop-app/fonts/planability-sans-$w.ttf", "desktop-app/fonts/planability-sans-$w.ttf").length() > 1_000_000,
                "合成字体缺档：planability-sans-$w.ttf")
        }
        val build = src("build.gradle.kts")
        assertTrue("desktopFonts" in build && "desktop-app" !in build.substringAfter("abstract class CopyDesktopFontsTask"),
            "gradle 必须把合成字体带进 resources（desktopFonts 任务）")
        // 生成脚本必须还在（重新生成字体的入口）
        assertTrue(path("../tools/fonts/merge_desktop_font.py", "tools/fonts/merge_desktop_font.py").isFile)
        val type = src("src/main/kotlin/app/ui/theme/Type.kt")
        assertTrue("planability-sans-400.ttf" in type && "planability-sans-700.ttf" in type, "Type.kt 必须加载合成字体")
    }

    // ─────────────── ④ 「我的」页构成 ───────────────

    @Test
    fun `profile page mirrors the phone sections rows and overview board`() {
        val s = src("src/main/kotlin/app/ui/profile/ProfilePane.kt")
        fun idx(mark: String): Int {
            val i = s.indexOf(mark)
            assertTrue(i >= 0, "「我的」页缺：$mark")
            return i
        }
        // 三节顺序 + 关于收尾（与手机 ProfileScreens.kt 宽屏左板同序）
        val sections = listOf("BoardSectionTitle(\"基础设置\")", "BoardSectionTitle(\"Agent 能力\")", "BoardSectionTitle(\"数据与统计\")", "BoardSectionTitle(\"关于\")")
        assertEquals(sections, sections.sortedBy { s.indexOf(it) }, "三节顺序与手机不同")
        // 板头下直接是分组标题，不画分隔线（手机无此线）。
        // 缩进无关匹配：AnimatedContent 包裹会改缩进（2026-12-19 动效批），只钉「两行相邻、中间无线」。
        assertTrue(
            Regex("""BoardHeader\(title = "我的"\)\n\s*BoardSectionTitle\("基础设置"\)""").containsMatchIn(s),
            "板头与首节之间不许插分隔线"
        )
        // 20 条入口的图标+文案齐全
        for (label in listOf(
            "外观", "时区", "更多设置", "应用锁", "备份与恢复", "系统权限", "使用指引",
            "模型与智能体", "工具与扩展", "图表默认设置", "手机操控区域", "自动化任务", "导入", "文件库", "记忆库",
            "使用统计", "数据中心", "成就墙", "周小结", "回收站",
        )) {
            assertTrue("Entry(Icons.Rounded." in s && "\"$label\", ProfileSub." in s, "入口缺图标或文案：$label")
        }
        // 右板概览：账号行 + 数据一览 + 近 7 天专注
        for (mark in listOf("BoardHeader(title = \"概览\", subtitle = \"账号与本机数据\")", "PaneTitleRow(\"数据一览\")", "PaneStatRow(", "PaneTitleRow(\"近 7 天专注\")")) {
            assertTrue(mark in s, "右板概览缺：$mark")
        }
        // 没接的二级页如实说明，不装可用
        assertTrue("桌面版尚未接入" in s, "未接入的二级页必须如实说明")
    }

    // ─────────────── ⑧ 图标统一（第十四批：用户截图标题栏是 Compose 默认小鸟）───────────────

    @Test
    fun `app icon unified across window tray and package (batch 14)`() {
        // 主窗 Window 必须显式挂正式图标（不挂 = 标题栏/任务栏是 Compose 默认图标）
        val main = src("src/main/kotlin/app/Main.kt")
        assertTrue(
            Regex("""Window\([\s\S]*?icon = androidx\.compose\.ui\.res\.painterResource\("icon\.png"\)[\s\S]*?title = "Planability"""").containsMatchIn(main),
            "主窗 Window 没挂 icon=painterResource(\"icon.png\")（默认小鸟图标回来了）",
        )
        // 托盘用同一份正式图标（此前画主题蓝圆角块）
        val tray = src("src/main/kotlin/app/shell/TrayController.kt")
        assertTrue("getResource(\"/icon.png\")" in tray, "托盘没读 /icon.png 正式图标")
        // 资源文件真在（classpath 根 = desktop-app/src/main/resources/icon.png），且与 Electron 源图标同源
        val res = path("src/main/resources/icon.png", "desktop-app/src/main/resources/icon.png")
        val srcIcon = path("../desktop/resources/icon.png", "desktop/resources/icon.png")
        assertTrue(res.readBytes().contentEquals(srcIcon.readBytes()), "icon.png 与 desktop/resources/icon.png（打包 exe 图标同源）不是同一份——图标又分家了")
    }
}
