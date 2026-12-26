package io.github.m0use001.planability

import io.github.m0use001.planability.ai.ChatEngine
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 摘要提示词守卫（2026-12-10 新增）。
 *
 * 背景：真机◆「辅助学习微积分」实录 —— 滚动摘要 memoryPrompt 满载滚动（6000 字 cap），
 * 旧批次的「未完成：4.2 余页、4.3 收尾」驻留数轮；对应的「已完成」记忆反被记忆自审软删。
 * 模型只看摘要就把过期进度当现状，反过来问用户「要不要回去补 4.2」。
 *
 * 根治手段是在摘要提示词里钉两条硬规则，这里守住它们不许在改提示词时丢掉：
 *  ① 滚动摘要：已有摘要只是历史，进度/未完成类旧账与新增对话里用户最新说法冲突时**以最新为准**；
 *  ② 滚动 + 区间 + 超长救援三处：未完成事项只列到（新增）对话结束时仍未成立的。
 * 每条断言都试过植入故障能红（删掉对应句子 → 红；还原 → 绿）。
 */
class SummaryPromptGuardTest {

    @Test
    fun `滚动摘要提示词必须带新旧冲突以最新为准规则`() {
        val p = ChatEngine.ROLLING_SUMMARY_SYS_PROMPT
        assertTrue(
            "滚动摘要提示词丢了「以最新说法为准」规则——过期进度会压过新记忆（◆ 教训）",
            p.contains("以最新说法为准")
        )
        assertTrue(
            "滚动摘要提示词丢了「已有摘要只是历史记录」前置——模型会把旧摘要当现状复述",
            p.contains("已有摘要只是历史记录")
        )
    }

    @Test
    fun `滚动摘要提示词必须限定未完成事项只列到段末`() {
        assertTrue(
            "滚动摘要提示词丢了「未完成事项只列到新增对话结束时仍未完成的」",
            ChatEngine.ROLLING_SUMMARY_SYS_PROMPT.contains("未完成事项只列到")
        )
    }

    @Test
    fun `区间摘要提示词必须限定未完成事项只列到段末`() {
        val p = ChatEngine.RANGE_SUMMARY_SYS_PROMPT
        assertTrue(
            "区间摘要提示词丢了「未完成事项只列到」限定",
            p.contains("未完成事项只列到")
        )
        // 门牌格式（#123）是 A2 审计的根基，改提示词时不许丢
        assertTrue(
            "区间摘要提示词丢了来源门牌（#123）格式要求",
            p.contains("（#123）")
        )
    }

    @Test
    fun `区间摘要不设字数上限、滚动摘要保留上限；两者都保留门牌格式`() {
        // 2026-12-22 用户两次拍板：区间压缩（手动压指定段落）不许设字数上限——
        // 200 字硬限或按条数预算都会丢大段讲解里的公式/结论。滚动摘要是整历史浓缩，保持原样。
        // 只看字符串字面量，别扫到解释历史的注释（注释里提到字数/条数是允许的）
        fun literals(constName: String): String {
            val file = java.nio.file.Path.of("app/src/main/java/io/github/m0use001/planability/ai/ChatEngine.kt").let { p ->
                runCatching { java.nio.file.Files.readString(p) }.getOrNull()
                    ?: java.nio.file.Files.readString(java.nio.file.Path.of("src/main/java/io/github/m0use001/planability/ai/ChatEngine.kt"))
            }
            return file.substringAfter("val $constName =")
                .substringBefore("\n\n").lines().filter { it.trimStart().startsWith("\"") }.joinToString("\n")
        }
        val range = literals("RANGE_SUMMARY_SYS_PROMPT")
        assertTrue("区间摘要提示词不得再有 200 字硬限（大段讲解压缩会丢信息）",
            "不超过 200 字" !in range)
        assertTrue("区间摘要必须明确禁止按条数预算", "不要用固定字数或按消息条数限制自己" in range)
        assertTrue("区间摘要必须要求信息不丢", "信息不丢" in range)
        listOf(ChatEngine.ROLLING_SUMMARY_SYS_PROMPT, ChatEngine.RANGE_SUMMARY_SYS_PROMPT).forEach { p ->
            assertTrue("摘要提示词丢了来源门牌（#123）格式要求", p.contains("（#123）"))
        }
    }

    /**
     * 2026-12-20（◆ 实证）：12-17 一轮助手误答「文件工具没挂上」被摘要记成事实，
     * 之后每轮模型读到这句自己编的借口 → 不再调工具、直接说「我手上只有联网搜索，
     * 读不了本地文件」（自证预言）。摘要提示词必须禁止把这类辩解写进摘要，
     * 摘要 chip 也必须前置「旧摘要里的能力说法不代表当前」的澄清。
     */
    @Test
    fun `摘要提示词必须禁止把助手的工具借口当事实写进摘要`() {
        listOf(ChatEngine.ROLLING_SUMMARY_SYS_PROMPT, ChatEngine.RANGE_SUMMARY_SYS_PROMPT).forEach { p ->
            assertTrue(
                "摘要提示词丢了「不许把助手的能力/工具辩解当事实」规则——自证预言会复发",
                p.contains("不要把助手对自身能力/工具的辩解当事实写进摘要")
            )
        }
        val caveat = io.github.m0use001.planability.ai.SUMMARY_CAVEAT
        assertTrue(
            "摘要澄清必须说清「以本次收到的 tools 列表为准」",
            caveat.contains("以你本次收到的 tools 列表为准")
        )
        assertTrue("摘要澄清必须点名旧说法「工具未挂上」", caveat.contains("工具未挂上"))
    }

    /**
     * 2026-12-21（◆ 体测成绩失忆实证）：摘要锚点覆盖原文后，成绩表格与图片标记
     * 都不在本轮上下文，模型被问到却**编**「图片没有留存 / 上传没成功」（消息与附件文件
     * 实际都在）。摘要澄清必须交代压缩边界并禁止臆测数据丢失——否则同类失忆必然复发借口。
     */
    @Test
    fun `摘要澄清必须交代压缩边界并禁止臆测图片丢失`() {
        val caveat = io.github.m0use001.planability.ai.SUMMARY_CAVEAT
        assertTrue(
            "摘要澄清必须交代「更早原文已压缩、细节可能不在上下文」的边界",
            caveat.contains("被摘要覆盖的更早原文") && caveat.contains("不在本轮上下文")
        )
        assertTrue(
            "摘要澄清必须禁止「图片丢失/上传失败」式臆测——体测图事故的直接教训",
            caveat.contains("不要声称图片丢失、没有留存或上传失败")
        )
    }
}
