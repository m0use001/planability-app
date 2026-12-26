package io.github.m0use001.planability.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-12-09 PC 端实报：「有几个小模型根本不支持工具调用」。
 *
 * 口径：端侧模型默认**不发** tools（宁可不发，也不让模型拿到用不了的工具表）；
 * 只有目录明确标注支持（Spark-X2.6）或运行时探针真拿到 tool_calls 的模型才发。
 * 三层防线：
 *  ① 能力目录 [io.github.m0use001.planability.ai.local.LocalEngine.Spec.toolCallingSupported]（默认 false）；
 *  ② 运行时探针（LocalEngine.probeToolCalling → local-toolcap.txt）；
 *  ③ 兜底：端侧 4xx 且错误点名 tools/function → 去 tools 重发一次（AiStream）。
 */
class LocalToolCallingGuardTest {

    private fun read(rel: String): String {
        val roots = listOf(
            "app/src/main/java/io/github/m0use001/planability/",
            "src/main/java/io/github/m0use001/planability/",
        )
        roots.forEach { r ->
            val f = java.io.File(r + rel)
            if (f.isFile) return f.readText()
        }
        return java.io.File("app/src/main/java/io/github/m0use001/planability/" + rel).readText()
    }

    @Test
    fun `端侧模型工具能力默认全关`() {
        val spec = io.github.m0use001.planability.ai.local.LocalEngine.CATALOG
        // 2026-12-09 PC 端实报：Spark 系列同样不支持工具调用——目录标注一律收回，
        // 只允许运行时探针（真见到工具调用痕迹）来开。
        val supported = spec.filter { it.toolCallingSupported }.map { it.pullName }
        assertTrue("目录里不该有默认支持的端侧模型：$supported", supported.isEmpty())
        listOf("Qwen3-0.6B", "Qwen3-1.7B", "Qwen3.5-0.8B", "Qwen3.5-2B",
               "LFM3-1.7B", "Spark-X2.6-1.7B", "Spark-X2.6-4B", "MiniCPM5-2B")
            .forEach { tag ->
                val s = spec.firstOrNull { it.pullName.contains(tag) }
                assertTrue("目录里找不到 $tag", s != null)
                assertFalse("$tag 默认不许开启工具调用", s!!.toolCallingSupported)
            }
    }

    @Test
    fun `工具定义必须透传到 GenieX 聊天模板`() {
        val engine = read("ai/local/LocalEngine.kt")
        assertTrue(
            "applyChatTemplate 的 tools 参不得再恒传 null（根因：端侧模型收不到工具表）",
            Regex("applyChatTemplate\\(messages\\.toTypedArray\\(\\), toolsJson").containsMatchIn(engine)
        )
        assertTrue(
            "chat 必须带 toolsJson 参数",
            engine.contains("toolsJson: String? = null")
        )
        val server = read("ai/local/LocalOpenAiServer.kt")
        assertTrue(
            "端侧服务必须解析请求里的 tools 数组",
            server.contains("json.optJSONArray(\"tools\")")
        )
        assertTrue(
            "端侧服务必须把 tools 透传给 chat（两处：流式 + 非流式）",
            // 2026-12-16：chat 签名多了 sampler 参（c05966f6 端侧 grammar 闭环），
            // 正则放宽到「thinking, toolsJson」后面跟逗号或右括号，守卫原意不变。
            Regex("thinking, toolsJson[,)]").findAll(server).count() >= 2
        )
    }

    @Test
    fun `端侧不支持工具的模型请求不带 tools`() {
        val src = read("ai/AiStream.kt")
        assertTrue(
            "必须先判本地端点（127.0.0.1:18181）",
            src.contains("c.baseUrl.contains(\"127.0.0.1:18181\")")
        )
        assertTrue(
            "必须查端侧模型工具能力闸",
            src.contains("LocalEngine.toolCallingSupported(")
        )
        assertTrue(
            "tools 入 body 必须受能力闸约束",
            Regex("if \\(tools != null && tools\\.length\\(\\) > 0 && !localToolCap && !dropTools\\)")
                .containsMatchIn(src)
        )
    }

    @Test
    fun `端侧报 tools 相关 4xx 时去工具重发一次`() {
        val src = read("ai/AiStream.kt")
        assertTrue(
            "必须有去工具重发分支（探针漏判时的自愈）",
            src.contains("端侧模型拒绝 tools")
        )
        assertTrue(
            "重发必须只做一次（noToolsRetryUsed 闸）",
            src.contains("noToolsRetryUsed")
        )
    }

    @Test
    fun `探针只写支持结论且结果落文件跨进程共享`() {
        val src = read("ai/local/LocalEngine.kt")
        assertTrue("探针文件常量缺失", src.contains("local-toolcap.txt"))
        assertTrue(
            "探针必须真看到工具调用痕迹才算支持（端侧只回文本，没有 tool_calls 字段）",
            src.contains("TOOLCALL_MARKS.any")
        )
        assertTrue(
            "不支持的结论不许写死进文件（避免一次误探针永久钉死）",
            Regex("if \\(!supported\\) return").containsMatchIn(src)
        )
    }
}
