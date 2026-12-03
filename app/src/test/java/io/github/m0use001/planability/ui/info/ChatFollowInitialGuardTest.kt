package io.github.m0use001.planability.ui.info

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 流式跟随的初值守卫（2026-11-27 贴底发送死锁回归门）。
 *
 * 现场：用户把列表拉到底再发消息，AI 输出后视口只跟一下就冻住，整个流式不跟，
 * 结束时 snapToBottom 猛跳到底。
 *
 * 根因：钳底 effect（`LaunchedEffect(state.streaming)`）里 `cleanFollow` 是局部变量，
 * 每轮流式启动都被归零。贴底发送时视口在 streaming 置位**之前**就被新入列的用户消息
 * 顶离了底，流式第一帧起 `lastVisibleIsLast=false`（末项=视口外的「生成中」活行），
 * 而 cleanFollow=false 且它翻 true 的唯一途径是先贴平——贴平依赖先钳——鸡生蛋死锁。
 *
 * 修复：`var cleanFollow = autoFollow`（跟随中且无用户滚动 = 干净跟随的先验）。
 * 本门钉住初值不许再被写回 `false`：谁改成 `var cleanFollow = false` 即红。
 */
class ChatFollowInitialGuardTest {

    private fun chatScreenSource(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null && !File(dir, "app/src/main/java/io/github/m0use001/planability").isDirectory) {
            dir = dir.parentFile
        }
        val f = File(requireNotNull(dir) { "找不到仓库根" },
            "app/src/main/java/io/github/m0use001/planability/ui/info/ChatScreen.kt")
        assertTrue("ChatScreen.kt 不在了", f.isFile)
        return f.readText(Charsets.UTF_8).replace("\r\n", "\n")
    }

    @Test
    fun `cleanFollow 初值必须是跟随先验 不许归零`() {
        val src = chatScreenSource()
        assertTrue(
            "钳底 effect 必须以 autoFollow 为 cleanFollow 初值（贴底发送的先验；归零=流式死锁）",
            src.contains("var cleanFollow = autoFollow")
        )
        assertTrue(
            "不许再写回 var cleanFollow = false（2026-11-27 死锁根因）",
            !src.contains("var cleanFollow = false")
        )
    }

    @Test
    fun `钳底判定必须仍走 BottomClamp 且 cleanFollow 进判定`() {
        val src = chatScreenSource()
        assertTrue(
            "snapshotFlow 判定必须把 cleanFollow 传给 BottomClamp.Input",
            src.contains("cleanFollow = cleanFollow,")
        )
        assertTrue(
            "钳底动作必须仍走 BottomClamp.decide",
            src.contains("BottomClamp.decide(input)")
        )
    }
}
