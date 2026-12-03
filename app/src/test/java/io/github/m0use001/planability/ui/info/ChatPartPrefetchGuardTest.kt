package io.github.m0use001.planability.ui.info

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 片结构后台预解析的守卫（2026-11-27，用户「进微积分会话公式一股脑渲染、排版剧烈波动」）。
 *
 * 背景：v78 为修进场 ANR 把解析推迟到「滚到才 parse」，代价是滚动手势里主线程现场
 * parse + LazyColumn 突插大块内容 = 波动。本次加后台限速预解析（prefetchParts），
 * 用户滚到时 remember 直接命中缓存。
 *
 * 本门钉住两条红线（改回去即红）：
 * ①预解析**绝不允许跑在主线程**——必须走 Default 上的 limitedParallelism(1) 单线程；
 *   v78 修的正是「全量 parse 灌满主线程 → ANR/闪退」，谁把它挪回主线程谁就是复发。
 * ②预解析必须**限速**（每片 yield/delay）——端侧连续满核 parse 是实测过的发烫事故。
 */
class ChatPartPrefetchGuardTest {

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
    fun `预解析必须走后台单线程 不许回主线程`() {
        val src = chatScreenSource()
        assertTrue(
            "预解析必须用 Dispatchers.Default.limitedParallelism(1)（主线程 parse = v78 ANR 复发）",
            src.contains("Dispatchers.Default.limitedParallelism(1)")
        )
        assertTrue(
            "扫描循环必须在 withContext(partPrefetchDispatcher) 里",
            src.contains("withContext(partPrefetchDispatcher)")
        )
        assertTrue(
            "prefetchParts 必须是 suspend（不许在组合期同步扫）",
            src.contains("private suspend fun prefetchParts")
        )
    }

    @Test
    fun `预解析必须限速`() {
        val src = chatScreenSource()
        assertTrue(
            "扫描循环每片必须 yield + delay 限速（端侧满核 parse = 发烫事故）",
            src.contains("partSegments(p.node.msg, p.index)") &&
                src.contains("kotlinx.coroutines.yield()") &&
                src.contains("kotlinx.coroutines.delay(2)")
        )
    }

    @Test
    fun `片渲染必须走缓存入口 未命中才兜底`() {
        val src = chatScreenSource()
        assertTrue(
            "片 composable 的 remember 必须读 partSegments（预解析缓存入口）",
            src.contains("partSegments(msg, item.index)")
        )
        assertTrue(
            "不许再内联 ChatComp.parse(cachedChunks(msg)...)（绕过预解析缓存=白做）",
            !src.contains("ChatComp.parse(cachedChunks(msg)")
        )
    }
}
