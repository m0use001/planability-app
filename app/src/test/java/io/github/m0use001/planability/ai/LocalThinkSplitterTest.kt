package io.github.m0use001.planability.ai

import io.github.m0use001.planability.ai.local.LocalThinkSplitter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 端侧思考剥离守卫（2026-12-26 用户：「端侧模型…半截 CoT 就断了」）。
 *
 * 真机 LFM3-1.7B 实录：开思考时 GenieX SDK 把思考、`</think>`、回答全混在正文流里；
 * 简单题 `…Thus final: 2.</think>2`，稍复杂的问题只输出一段思考就结束、没有回答，
 * 以前照样 `status=done` 落库。契约：思考进 reasoning、回答才是 content、
 * 只有思考没回答必须以 finish_reason=no_answer 报成用户可见的失败。
 * （出口接线的源码不变量见 LocalOpenAiServerThinkGuardTest）
 */
class LocalThinkSplitterTest {

    // 真机实录（探针 D）：思考 + 闭合标记 + 回答
    private val realSimple = "The user asks: \"1+1等于几？\" 1+1 = 2.\n\nThus final: 2.</think>2"
    // 真机实录（探针 E / ◆ 同形）：只有第三人称自述的思考，没有闭合标记
    private val realThinkOnly = "用户询问是否能看到“今天的所有待办”。作为AI，我无法直接访问或读取用户的个人数据。"

    @Test
    fun `开思考时有闭合标记_思考与回答分开`() {
        val p = LocalThinkSplitter.split(realSimple, thinkingEnabled = true)
        assertEquals("The user asks: \"1+1等于几？\" 1+1 = 2.\n\nThus final: 2.", p.reasoning)
        assertEquals("2", p.content)
    }

    @Test
    fun `开思考时没有闭合标记_全文是思考_回答为空`() {
        val p = LocalThinkSplitter.split(realThinkOnly, thinkingEnabled = true)
        assertEquals(realThinkOnly, p.reasoning)
        assertEquals("", p.content)
    }

    @Test
    fun `没开思考_原文就是回答`() {
        val p = LocalThinkSplitter.split("抱歉，我无法直接查看您今天的待办。", thinkingEnabled = false)
        assertEquals("", p.reasoning)
        assertEquals("抱歉，我无法直接查看您今天的待办。", p.content)
    }

    @Test
    fun `没开思考但模板异常带出标记_也剥掉`() {
        val p = LocalThinkSplitter.split("<think>x</think>回答", thinkingEnabled = false)
        assertEquals("x", p.reasoning)
        assertEquals("回答", p.content)
    }

    @Test
    fun `流式_标记被切成两段也不会漏进正文`() {
        val s = LocalThinkSplitter.Stream(thinkingEnabled = true)
        val r = StringBuilder(); val c = StringBuilder()
        // 真实 token 粒度："<", "/thi", "nk>" 会跨 chunk
        for (tok in listOf("思考A", "思考B<", "/thi", "nk>", "回答", "内容")) {
            val f = s.feed(tok)
            r.append(f.reasoning); c.append(f.content)
        }
        val tail = s.finish()
        r.append(tail.reasoning); c.append(tail.content)
        assertEquals("思考A思考B", r.toString())
        assertEquals("回答内容", c.toString())
    }

    @Test
    fun `流式_只有思考_结束时剩余全归思考且无正文`() {
        val s = LocalThinkSplitter.Stream(thinkingEnabled = true)
        val r = StringBuilder(); val c = StringBuilder()
        for (tok in realThinkOnly.chunked(7)) {
            val f = s.feed(tok)
            r.append(f.reasoning); c.append(f.content)
        }
        val tail = s.finish()
        r.append(tail.reasoning); c.append(tail.content)
        assertEquals(realThinkOnly, r.toString())
        assertEquals("", c.toString())
    }

    @Test
    fun `流式_未开思考_逐 token 原样透传`() {
        val s = LocalThinkSplitter.Stream(thinkingEnabled = false)
        val out = StringBuilder()
        for (tok in listOf("抱歉", "，我", "无法")) out.append(s.feed(tok).content)
        out.append(s.finish().content)
        assertEquals("抱歉，我无法", out.toString())
    }

    @Test
    fun `流式_尾部恰好是标记前缀时先扣住`() {
        val s = LocalThinkSplitter.Stream(thinkingEnabled = true)
        val a = s.feed("abc</th")
        assertEquals("abc", a.reasoning)
        assertEquals("", a.content)
        val b = s.feed("ink>答")
        assertEquals("", b.reasoning)
        assertEquals("答", b.content)
    }

    @Test
    fun `只有思考没回答必须映射成用户可见失败`() {
        val msg = finishReasonError(LocalThinkSplitter.NO_ANSWER)
        assertTrue("no_answer 不许是 null（否则又静默 done）", msg != null)
        assertTrue(msg!!.contains("没有给出回答"))
        assertNull("正常的 stop 不许报错", finishReasonError("stop"))
    }
}
