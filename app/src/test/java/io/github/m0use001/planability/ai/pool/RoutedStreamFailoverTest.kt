package io.github.m0use001.planability.ai.pool

import io.github.m0use001.planability.ai.StreamEvent
import io.github.m0use001.planability.data.ModelConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **2026-12-24 「模型接口错误」根治门**（用户实报「各种模型接口错误、模型未返回消息」）。
 *
 * 病根：RoutedStream 原来把上游的 StreamEvent.Failed **原样透传**给下游——
 * ChatEngine 收到任何 Failed 就终止整轮。于是免费上游（NVIDIA/魔搭/AMD）一抖，
 * 整轮对话就报"模型接口错误 503/连接中断"，池的"换号重试"逻辑从未生效过。
 *
 * 钉住的行为（全部用注入的假 send，零网络零 API 费）：
 * 1. 第一个上游首包前失败 → 不发 Failed 给下游，换下一个号成功（发 Progress + 内容）；
 * 2. 全池都失败 → 才报一次 Failed（带最后错误），不再无限轮询到 120s 超时；
 * 3. 已流出内容后失败 → 透传 Failed（半截回复不换号重发，避免重复计费）；
 * 4. 401/400/404（换号救不了的）→ 立即上报，不轮询其余账号；
 * 5. 换号/等待时必须发 Progress（用户看得见"在换号"而不是"卡死"）。
 */
class RoutedStreamFailoverTest {

    private val fallback = ModelConfig(
        provider = "p", baseUrl = "https://x.example", apiKey = "k",
        modelName = "m", enabled = true,
        authStyle = io.github.m0use001.planability.data.AUTH_BEARER, apiFormat = "openai"
    )

    /** 用 Catalog 真实的上游 id（nvidia1/nvidia2，都是 modelMap 为空、dailyLimit=0），
     *  假 key 注入 ROutabilitySeed 的进程内缓存；send 是注入的假流，零网络。 */
    private fun seedEnabled() {
        // 池状态（RPM 降速/冷却/软降级）是进程级跨用例的——上个用例的失败会把下个
        // 用例推进"限流等待"分支（真实 delay 最长 5s/次，轮询到 120s 超时）。必须重置。
        RoutedStream.resetPoolsForTest()
        ROutabilitySeedTestHook.setEnabled(true, mapOf("nvidia1" to "keyA", "nvidia2" to "keyB"))
    }

    @Test
    fun `首包前失败_换下一个号成功_不发Failed`() {
        seedEnabled()
        val events = mutableListOf<StreamEvent>()
        var calls = 0
        val flow = RoutedStream.streamChatPooled(
            "auto", fallback, 0.3, null, "",
            send = { _ ->
                calls++
                if (calls == 1) flowOf(StreamEvent.Failed("模型接口错误 503：bad gateway"))
                else flowOf(StreamEvent.Content("ok"), StreamEvent.Completed)
            }
        )
        // 手动收集（runBlocking）
        kotlinx.coroutines.runBlocking {
            flow.collect { events.add(it) }
        }
        assertEquals("应发两次请求（第一个号失败换第二个）", 2, calls)
        assertFalse("失败不该透传给下游", events.any { it is StreamEvent.Failed })
        assertTrue("第二个号的内容应到达下游", events.any { it is StreamEvent.Content })
        assertTrue(
            "换号时应有 Progress 进度事件",
            events.any { it is StreamEvent.Progress && (it as StreamEvent.Progress).text.contains("换") }
        )
    }

    @Test
    fun `全池都失败_报一次Failed带最后错误`() {
        seedEnabled()
        val events = mutableListOf<StreamEvent>()
        var calls = 0
        val flow = RoutedStream.streamChatPooled(
            "auto", fallback, 0.3, null, "",
            send = { _ ->
                calls++
                flowOf(StreamEvent.Failed("模型接口错误 502：upstream ${calls}"))
            }
        )
        kotlinx.coroutines.runBlocking { flow.collect { events.add(it) } }
        assertEquals("两号各试一次", 2, calls)
        val fails = events.filterIsInstance<StreamEvent.Failed>()
        assertEquals("只报一次最终失败", 1, fails.size)
        assertTrue("错误信息要带上游名", fails[0].message.contains("NVIDIA"))
    }

    @Test
    fun `已流出内容后失败_透传Failed不重发`() {
        seedEnabled()
        val events = mutableListOf<StreamEvent>()
        var calls = 0
        val flow = RoutedStream.streamChatPooled(
            "auto", fallback, 0.3, null, "",
            send = { _ ->
                calls++
                flowOf(
                    StreamEvent.Content("半截"),
                    StreamEvent.Failed("finish_reason=length 截断")
                )
            }
        )
        kotlinx.coroutines.runBlocking { flow.collect { events.add(it) } }
        assertEquals("已流出内容不换号重发", 1, calls)
        assertTrue("内容应到达下游", events.any { it is StreamEvent.Content })
        assertTrue(
            "流中失败应透传（半截回复的收尾语义）",
            events.any { it is StreamEvent.Failed }
        )
    }

    @Test
    fun `fatal错误_401_直接上报不轮询第二个号`() {
        seedEnabled()
        val events = mutableListOf<StreamEvent>()
        var calls = 0
        val flow = RoutedStream.streamChatPooled(
            "auto", fallback, 0.3, null, "",
            send = { _ ->
                calls++
                flowOf(StreamEvent.Failed("模型接口错误 401：invalid api key"))
            }
        )
        kotlinx.coroutines.runBlocking { flow.collect { events.add(it) } }
        assertEquals("401 换号救不了，只应打一个号", 1, calls)
        assertTrue(
            "401 应立即上报给下游",
            events.any { it is StreamEvent.Failed && (it as StreamEvent.Failed).message.contains("401") }
        )
    }

    @Test
    fun `isFatalForRetry_分类表`() {
        assertTrue(RoutedStream.isFatalForRetry("模型接口错误 401：unauthorized"))
        assertTrue(RoutedStream.isFatalForRetry("模型接口错误 400：bad request"))
        assertTrue(RoutedStream.isFatalForRetry("模型接口错误 403：forbidden"))
        assertTrue(RoutedStream.isFatalForRetry("模型接口错误 404：not found"))
        assertTrue(RoutedStream.isFatalForRetry("Invalid API key 提供的密钥不正确"))
        assertFalse("429 该换号", RoutedStream.isFatalForRetry("模型接口错误 429：rate limited"))
        assertFalse("5xx 该换号", RoutedStream.isFatalForRetry("模型接口错误 503：unavailable"))
        assertFalse("网络错该换号", RoutedStream.isFatalForRetry("网络错误：连接失败"))
        assertFalse("截断该透传但非 fatal", RoutedStream.isFatalForRetry("finish_reason=length"))
    }

    @Test
    fun `非Routability模型_零开销直发_行为不变`() {
        val events = mutableListOf<StreamEvent>()
        var calls = 0
        val flow = RoutedStream.streamChatPooled(
            "deepseek-flash", fallback, 0.3, null, "",
            send = { _ ->
                calls++
                flowOf(StreamEvent.Failed("模型接口错误 503：x"))
            }
        )
        kotlinx.coroutines.runBlocking { flow.collect { events.add(it) } }
        assertEquals(1, calls)
        assertTrue("非池路径失败必须照常透传", events.any { it is StreamEvent.Failed })
    }
}

/** 测试钩子：直接拨 RoutedStream 读的进程内缓存（绕开 DB/KV）。
 *  ROutabilitySeed 是 data 包的 internal object —— 测试里按全限定名反射拿字段。 */
object ROutabilitySeedTestHook {
    fun setEnabled(enabled: Boolean, upstreams: Map<String, String>) {
        val clazz = Class.forName("io.github.m0use001.planability.data.ROutabilitySeed")
        val f = clazz.getDeclaredField("cachedEnabled")
        f.isAccessible = true
        f.set(null, enabled)
        val u = clazz.getDeclaredField("cachedUpstreams")
        u.isAccessible = true
        u.set(null, upstreams)
    }
}
