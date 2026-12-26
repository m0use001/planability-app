package io.github.m0use001.planability.ai

import io.github.m0use001.planability.ui.info.ChatSourceGuard
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 端侧「说一半断」+「把草稿当今天待办」两条根修的源码不变量（2026-12-26，用户报障）。
 *
 * 一、断流三根因必须都堵住：
 *   ① App 端侧请求显式带 max_tokens（旧 OpenAI 分支从不带 → server 缺省 512 静默掐断）；
 *   ② server 缺省从 512 抬到 4096（引擎本就封顶 4096）；
 *   ③ 打满上限必须如实报 finish_reason=length，不许再谎称 stop（三条出口都要传 truncated）。
 * 二、助理中枢草稿注入不得以「[待办·…」形态出现（旧行首让模型把未入库草稿当今日待办），
 *   必须改标成「草稿」；pending_query 工具输出同理。
 *
 * 路径读取走 ChatSourceGuard（仓库根单跳 + 禁 .. 段），避免路径穿越判定。
 */
class LocalTruncationAndDraftGuardTest {

    private val root = ChatSourceGuard.repoRoot()
    private fun read(rel: String) = ChatSourceGuard.readUnderRoot(root, rel)
        .replace("\r\n", "\n")

    private val aiStream = read("app/src/main/java/io/github/m0use001/planability/ai/AiStream.kt")
    private val server = read("app/src/main/java/io/github/m0use001/planability/ai/local/LocalOpenAiServer.kt")
    private val engine = read("app/src/main/java/io/github/m0use001/planability/ai/local/LocalEngine.kt")
    private val contextEngine = read("app/src/main/java/io/github/m0use001/planability/ai/ContextEngine.kt")
    private val chatEngine = read("app/src/main/java/io/github/m0use001/planability/ai/ChatEngine.kt")
    private val toolExec = read("app/src/main/java/io/github/m0use001/planability/ai/ptl/ToolExecImpls.kt")

    @Test
    fun `端侧请求显式带max_tokens`() {
        assertTrue("本地目标必须显式发 max_tokens",
            aiStream.contains("if (localTarget) b.put(\"max_tokens\", 4096)"))
    }

    @Test
    fun `服务缺省不再是512`() {
        assertFalse("缺省不能再是 512（旧静默掐断根因）", server.contains("optInt(\"max_tokens\", 512)"))
        assertTrue("缺省须与引擎封顶一致", server.contains("optInt(\"max_tokens\", 4096)"))
    }

    @Test
    fun `finishOf收truncated且映射length`() {
        assertTrue("finishOf 必须收 truncated 参数", server.contains("truncated: Boolean = false"))
        assertTrue("finishOf 必须映射 length", server.contains("truncated -> \"length\""))
    }

    @Test
    fun `逐token流式出口也如实报length`() {
        val streamBranch = server.substringAfter("val splitter = LocalThinkSplitter.Stream(thinkingOn)")
            .substringBefore("} catch (t: Throwable)")
        assertTrue("流式出口也要如实报 length", streamBranch.contains("gen.truncated -> \"length\""))
        assertTrue("流式出口必须从 gen.text 取原文", streamBranch.contains("val raw = gen.text"))
    }

    @Test
    fun `引擎用token计量判截断`() {
        assertTrue("Gen 必须带 truncated", engine.contains("val truncated: Boolean get() = cap in 1..tokens"))
        assertTrue("每次 Token 事件计数", engine.contains("tokenCount++;"))
    }

    @Test
    fun `端侧窗口真源不再是1M兜底`() {
        assertTrue("引擎必须暴露 windowFor", engine.contains("fun windowFor(context: Context, modelName: String): Int?"))
        assertTrue("ContextEngine 预算优先 windowFor", contextEngine.contains(".windowFor(Graph.appContext"))
        assertTrue("ChatEngine 压缩阈值优先 windowFor", chatEngine.contains(".windowFor("))
    }

    @Test
    fun `草稿注入不得冒充今日待办`() {
        val pend = contextEngine.substringAfter("// v53 助理中枢").substringBefore("// 睡眠")
        assertFalse("行首不得再是 [待办·", pend.contains("[待办·"))
        assertFalse("行首不得再是 [日程·", pend.contains("[日程·"))
        assertTrue("行首要读作草稿", pend.contains("草稿["))
        assertTrue("须显式声明不是已存在条目", pend.contains("不是"))
        assertTrue("pending_query 输出同样以草稿打头", toolExec.contains("草稿[\" + srcCn + \"]"))
    }
}
