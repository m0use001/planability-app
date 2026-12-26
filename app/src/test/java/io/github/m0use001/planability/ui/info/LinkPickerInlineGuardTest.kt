package io.github.m0use001.planability.ui.info

import java.nio.file.Files
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 输入辅助菜单防打断守卫（2026-12-22 首报 → 12-23 根修）。
 *
 * 用户三次点名的标准：菜单悬浮在输入框上方、输入框在输入法上面；弹出时输入框零位移、
 * 焦点不丢、键盘不收。「能关掉 ≠ 不打断」——内联卡会把输入框挤出视口，
 * 滚动容器里的 Popup 会跑偏到屏幕顶。最终形态=根层浮层 + 输入框实测坐标锚定。
 */
class LinkPickerInlineGuardTest {

    private fun src(rel: String): String =
        listOf(rel, "app/$rel").mapNotNull { p ->
            runCatching { Files.readString(java.nio.file.Path.of(p)) }.getOrNull()
        }.firstOrNull() ?: error("找不到 $rel")

    @Test
    fun linkPickerIsInlineCardNotBottomSheet() {
        val sheets = src("src/main/java/io/github/m0use001/planability/ui/info/ChatInputSheets.kt")
        val body = sheets.substringAfter("fun LinkPickSheet")
            .substringBefore("private fun SectionLabel")
        assertTrue(
            "LinkPickSheet 仍是底部 ModalBottomSheet 调用——输入 @ 会打断输入（2026-12-22 报障）",
            "ModalBottomSheet(" !in body,
        )
        assertTrue("内联浮层卡缺失（应与 SlashMenu 同构）", "surfaceContainer" in body)
    }

    @Test
    fun linkPickerRowsHaveNoDuplicateLabel() {
        val sheets = src("src/main/java/io/github/m0use001/planability/ui/info/ChatInputSheets.kt")
        assertTrue("工具域副标题不许重复 token", "\"@域:\$d\", \"工具域·\$d\"" in sheets)
        assertTrue("插件副标题不许重复 token", "\"@插件:\$p\", \"插件·\$p\"" in sheets)
    }

    @Test
    fun linkPickerRendersBeforeInputBar() {
        val chat = src("src/main/java/io/github/m0use001/planability/ui/info/ChatScreen.kt")
        val ifAt = chat.indexOf("if (showLinkPicker)")
        assertTrue("showLinkPicker 调用点找不到", ifAt >= 0)
        val callAt = chat.indexOf("LinkPickSheet(", ifAt)
        val inputAt = chat.indexOf("InputBar(", ifAt)
        assertTrue("if 块内找不到 LinkPickSheet 调用", callAt in ifAt until inputAt)
        assertTrue(
            "LinkPickSheet 必须渲染在 InputBar 之前（输入框上方），实际 call=$callAt input=$inputAt",
            callAt < inputAt,
        )
        val calls = chat.split("LinkPickSheet(").size - 1
        assertTrue("LinkPickSheet 调用应只剩 InputBar 上方一处，实际 $calls 处", calls == 1)
    }

    @Test
    fun linkPickerIsAnchoredDismissiblePopup() {
        val chat = src("src/main/java/io/github/m0use001/planability/ui/info/ChatScreen.kt")
        assertTrue("缺少锚定 Popup（大菜单内联会挤掉输入框）", "androidx.compose.ui.window.Popup(" in chat)
        assertTrue("锚点必须零高度（不占布局流）", "Modifier.fillMaxWidth().height(0.dp)" in chat)
        assertTrue("Popup 底部对齐输入框顶部向上展开", "Alignment.BottomCenter" in chat)
        assertTrue("点外部必须能收起", "dismissOnClickOutside = true" in chat)
        assertTrue("返回键必须能收起", "dismissOnBackPress = true" in chat)
        assertTrue(
            "返回键收起必须由 BackHandler(enabled = showLinkPicker) 兜底（Popup 不聚焦收不到键）",
            "BackHandler(enabled = showLinkPicker)" in chat,
        )
        assertTrue("Popup 不许抢输入框焦点（否则键盘被打断）", "focusable = false" in chat)
        assertTrue("继续输入非 @ 字符必须自动收起", "else if (showLinkPicker) showLinkPicker = false" in chat)
        val sheets = src("src/main/java/io/github/m0use001/planability/ui/info/ChatInputSheets.kt")
        val body = sheets.substringAfter("fun LinkPickSheet").substringBefore("private fun SectionLabel")
        assertTrue("菜单卡片必须限高（否则键盘弹起时撑满屏幕）", "heightIn(max = maxHeight)" in body)
        assertTrue("默认限高必须 320dp", "maxHeight: androidx.compose.ui.unit.Dp = 320.dp" in body)

        // 2026-12-23 工作台根修（用户明确否决内联）：/ 与 @ 菜单都必须走根层锚定浮层。
        val home = src("src/main/java/io/github/m0use001/planability/ui/info/InfoCenterScreen.kt")
        assertTrue("工作台菜单必须用根层浮层 InputAnchoredMenu", "InputAnchoredMenu(" in home)
        assertTrue("浮层必须按输入框实测坐标偏移", "anchor.y - size.height" in home)
        assertTrue("根层必须记录原点（换算输入框坐标）", "rootOrigin = it.positionInWindow()" in home)
        assertTrue("输入框必须上报自己的屏幕位置", "inputAnchorPx = androidx.compose.ui.unit.IntOffset(" in home)
        assertTrue("浮层必须不抢焦点", "focusable = false" in home.homeMenuHelper())
        assertTrue("浮层必须点外部收起", "dismissOnClickOutside = true" in home.homeMenuHelper())
        assertTrue("浮层必须返回键收起", "dismissOnBackPress = true" in home.homeMenuHelper())
        assertTrue("宽屏/窄屏两个分支都必须挂根层菜单", home.split("homeMenus()").size - 1 == 2)
        assertTrue("继续打字必须能收起 @ 菜单", "else if (showHomeLinkPicker) showHomeLinkPicker = false" in home)
        assertTrue(
            "返回键收起必须由 BackHandler 兜底",
            "BackHandler(enabled = showHomeLinkPicker)" in home,
        )
        val homeCalls = home.split("LinkPickSheet(").size - 1
        assertTrue("工作台 LinkPickSheet 应只剩根层浮层里一处，实际 $homeCalls 处", homeCalls == 1)
        val left = home.substringAfter("val leftContent").substringBefore("val homeMenus")
        assertTrue("输入框上方不许再有内联 SlashMenu（会顶走输入框）", "HomeSlashMenu(" !in left)
        assertTrue("输入框上方不许再有内联 LinkPickSheet（会顶走输入框）", "LinkPickSheet(" !in left)
        assertTrue("/ 菜单也必须走浮层", "HomeSlashMenu(" in home.homeMenusBody())
        // 2026-12-23 补根：黑框/删符号仍遮挡 = 空菜单也挂了 Popup 窗口。
        // 必须在确有菜单时才调用浮层 helper，且 / 与 @ 互斥。
        assertTrue(
            "没有菜单时禁止创建任何 Popup（黑框根因）",
            "if (showSlash || showHomeLinkPicker) {" in home.homeMenusBody(),
        )
        assertTrue(
            "/ 与 @ 同时命中时只显示 @，不许两个菜单叠着挡输入框",
            "if (showSlash && !showHomeLinkPicker) {" in home.homeMenusBody(),
        )
        assertTrue(
            "点外部收起 / 菜单必须清掉以 / 开头的输入，否则菜单马上又出现",
            "if (homeInput.trimStart().startsWith(\"/\")) homeInput = \"\"" in home.homeMenusBody(),
        )
    }

    /** 只取浮层 helper 函数体，避免正文里的同名注释造成假绿。 */
    private fun String.homeMenuHelper(): String =
        substringAfter("private fun InputAnchoredMenu").substringBefore("private fun HomeSlashMenu")

    /** 根层菜单组合体（homeMenus lambda）的函数体。 */
    private fun String.homeMenusBody(): String =
        substringAfter("val homeMenus").substringBefore("if (wideInfo)")
}
