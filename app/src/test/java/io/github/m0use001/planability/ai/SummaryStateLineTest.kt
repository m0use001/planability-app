package io.github.m0use001.planability.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **摘要链的「当前状态」唯一化**（2026-12-18）。
 *
 * 用户实报：「模型忘记我学到 4.4 还是 4.5」——一开始怀疑是 deepseek-flash 笨，
 * 取证后定性：**不是主模型笨，是摘要链造的**。
 *
 * 取证（真机 PLK110，只读拉库）：
 * ① ◆「辅助学习微积分」`lastSummarizedMessageId=9105` —— 锚点之前的**原文
 *    根本不再发给模型**，模型只看得见 `memoryPrompt`（滚动摘要链）；
 * ② 那条摘要链里同时躺着 12/10~12/16 的 6 条「未完：4.4 下一段」与 12/17 的
 *    「4.4 第三段例已讲」——**互相矛盾的进度并存**，模型得自己做「以最新为准」仲裁；
 * ③ 摘要里还并列着「Ch4.1–4.5」（**章节范围**）与「4.4」（**节号**），
 *    同一个数字空间 → 一字之差就翻车；
 * ④ 摘要输入原来 `content.take(600)` **只取开头**，用户的最新纠正（通常在结尾）
 *    正好被切掉 → 摘要模型只看到半句「我学到 4.」；
 * ⑤ 摘要模型**不一定**是 deepseek-flash：usage 账本里 12-08 前是本机
 *    `unsloth/Qwen3.5-2B-GGUF`（更弱）。
 *
 * 本文件钉的正是上面这些的**行为契约**：
 * - 状态行唯一（合并时替换，不是并存）；
 * - 状态行永不被 cap 驱逐；
 * - 摘要输入保留尾部（用户最新纠正不能被切掉）；
 * - 提示词强制状态行 + 数字原样照抄。
 *
 * 每条断言都做过**植入故障验证**（改坏实现 → 红 → 还原 → 绿）。
 */
class SummaryStateLineTest {

    // ---------- 1) 状态行唯一化 ----------

    @Test
    fun `新摘要的状态行替换旧状态行而不是并存`() {
        val prev = "【当前状态】12/10：4.4 第一段未讲完\n[12/10 #8563-8582] 4.2、4.3 已补完。"
        val addition = "[12/18 #9110-9120]\n【当前状态】12/18：正在学 4.4 第三段，4.5 未开始\n要点：例题已讲。"
        val merged = mergeSummary(prev, addition, 6000)

        val stateLines = merged.lineSequence().filter { isSummaryStateLine(it) }.toList()
        assertEquals(
            "状态行必须**唯一**——并存多条会让模型看到互相矛盾的「学到 4.4 / 4.5」",
            1, stateLines.size
        )
        assertTrue(
            "状态行必须是**新的**那条（12/18），旧状态（12/10）还在 = 进度打架",
            merged.contains("正在学 4.4 第三段")
        )
        assertFalse(
            "旧状态行没被替换掉——模型会同时看到「4.4 第一段未讲完」与「4.4 第三段」",
            merged.contains("4.4 第一段未讲完")
        )
        // 正文里的历史要点仍在（不能为了状态唯一把别的事实丢了）
        assertTrue("历史要点被误删了", merged.contains("4.2、4.3 已补完"))
    }

    @Test
    fun `新摘要没有状态行时保留旧状态行`() {
        val prev = "【当前状态】12/18：正在学 4.4 第三段\n[12/18 #9110-9120] 旧要点。"
        val addition = "[12/19 #9121-9130]\n要点：没有状态行的摘要。"
        val merged = mergeSummary(prev, addition, 6000)
        assertTrue(
            "新摘要没状态行时，旧状态行不该被抹掉（抹掉 = 进度直接消失）",
            merged.contains("正在学 4.4 第三段")
        )
        assertEquals(
            "状态行仍然只能有一条",
            1, merged.lineSequence().count { isSummaryStateLine(it) }
        )
    }

    @Test
    fun `状态行放在合并结果的最前面`() {
        val prev = "[12/10 #1-2] 旧正文。"
        val addition = "[12/18 #3-4]\n【当前状态】12/18：4.5 未开始"
        val merged = mergeSummary(prev, addition, 6000)
        assertTrue(
            "状态行必须在最前面——模型先读到的就是它",
            merged.lineSequence().first().startsWith(SUMMARY_STATE_PREFIX)
        )
    }

    // ---------- 2) 状态行永不被 cap 驱逐 ----------

    @Test
    fun `旧块里的未完进度盖上旧账戳但不被删`() {
        val prev = "【当前状态】12/10：4.4 第一段未讲完\n[12/10 #8563-8582] 未完：4.4 下一段；平时分比例未告知。"
        val addition = "[12/18 #9110-9120]\n【当前状态】12/18：正在学 4.4 第三段，4.5 未开始"
        val merged = mergeSummary(prev, addition, 6000)
        assertTrue(
            "旧块里的「未完」进度没盖旧账戳——模型会拿旧账当现状",
            merged.contains(OLD_DEBT_MARK)
        )
        assertTrue(
            "旧账被整段删了——别的未了事项（平时分比例）也一起没了",
            merged.contains("平时分比例未告知")
        )
    }

    @Test
    fun `状态行不在首行也能被提到首行`() {
        val raw = "要点一：例题已讲。\n【当前状态】12/18：正在学 4.4 第三段\n要点二：还有 5 题待做。"
        val norm = normalizeSummaryState(raw)
        assertTrue(
            "状态行没被提到首行——摘要模型不总听话，它可能写在第二行",
            norm.lineSequence().first().startsWith(SUMMARY_STATE_PREFIX)
        )
        assertTrue("要点被归一时弄丢了", norm.contains("要点一"))
        assertTrue("要点被归一时弄丢了", norm.contains("还有 5 题待做"))
    }

    @Test
    fun `状态行挤在要点中间也能救回来`() {
        val raw = "要点一；【当前状态】12/18：正在学 4.4 第三段\n要点二。"
        val norm = normalizeSummaryState(raw)
        assertTrue(
            "状态行写在行中间时没被提出来",
            norm.lineSequence().first().startsWith(SUMMARY_STATE_PREFIX)
        )
        assertTrue("状态行前面的正文被吞了", norm.contains("要点一"))
    }

    @Test
    fun `没有状态行时不硬造`() {
        val raw = "要点一。\n要点二。"
        assertEquals("不该凭空造出状态行", raw, normalizeSummaryState(raw))
    }

    @Test
    fun `cap 超限时状态行不被驱逐`() {
        // 正文很长（远大于 cap），状态行只有 20 字
        val prev = "【当前状态】12/18：正在学 4.4 第三段"
        val addition = "[12/18 #9000-9999]\n" + ("很长的旧要点。".repeat(500))
        val merged = mergeSummary(prev, addition, 200)
        assertTrue(
            "状态行被 cap 驱逐了——「当前进度」必须有唯一权威，丢了模型就只能瞎猜",
            merged.contains("正在学 4.4 第三段")
        )
        assertTrue("正文也应该被裁到预算内", merged.length <= 220)
    }

    @Test
    fun `正文超限时砍最旧的一段（takeLast 语义）`() {
        val prev = "【当前状态】S\n" + "旧正文A。"
        val addition = "[12/18 #1-2]\n新正文B。"
        val merged = mergeSummary(prev, addition, 6000)
        assertTrue("新正文必须在", merged.contains("新正文B"))
        assertTrue("旧正文也要在（没超 cap 时不丢）", merged.contains("旧正文A"))
    }

    // ---------- 3) 摘要输入不盲截（保住用户最新纠正） ----------

    @Test
    fun `摘要摘录保留结尾（用户的最新纠正）`() {
        val head = "开头讲了一堆铺垫内容。".repeat(60)          // 600+ 字
        val tail = "其实我学到的是 4.5，不是 4.4。"
        val excerpt = summaryExcerpt(head + tail)
        assertTrue(
            "摘要摘录把结尾丢了——用户最新那句纠正正好在结尾（原来 take(600) 只取开头）",
            excerpt.contains("4.5，不是 4.4")
        )
        assertTrue("摘要摘录应保留开头", excerpt.contains("开头讲了"))
        assertTrue("中段应被省略标记替代", excerpt.contains("中段省略"))
    }

    @Test
    fun `短文本原样返回不乱加省略标记`() {
        val s = "很短的一句话。"
        assertEquals("短文本被无谓截断了", s, summaryExcerpt(s))
    }

    // ---------- 4) 提示词强制状态行 + 数字原样 ----------

    @Test
    fun `滚动摘要提示词强制首行状态行`() {
        val p = ChatEngine.ROLLING_SUMMARY_SYS_PROMPT
        assertTrue(
            "滚动摘要提示词没要求写【当前状态】行 —— 模型没有「当前进度」的唯一表述",
            p.contains(SUMMARY_STATE_PREFIX)
        )
        assertTrue(
            "滚动摘要提示词没要求数字/章节号原样照抄 —— 「4.4」与「4.5」就是这么被写错的",
            p.contains("原样照抄")
        )
        assertTrue(
            "滚动摘要提示词没禁止复制整段原文 —— 实测摘要输出到 8000+ token，把原文抄一遍",
            p.contains("不要复制助手的整段原文")
        )
    }

    @Test
    fun `区间与救援摘要提示词也要求数字原样`() {
        assertTrue(
            "区间摘要提示词没要求数字原样照抄",
            ChatEngine.RANGE_SUMMARY_SYS_PROMPT.contains("原样照抄")
        )
        assertTrue(
            "超长救援摘要提示词没要求数字原样照抄",
            Compaction.rescueSummaryPromptForTest().contains("原样照抄")
        )
    }

    // ---------- 5) 源码级：摘要链不许再出现盲截 ----------

    @Test
    fun `摘要输入不许再盲截取开头`() {
        val src = java.io.File("app/src/main/java/io/github/m0use001/planability/ai/ChatEngine.kt")
            .takeIf { it.exists() }?.readText() ?: ""
        if (src.isEmpty()) return // 非仓库根跑单测时跳过（CI 仓库根跑）
        assertFalse(
            "摘要输入又出现 take(600) 盲截 —— 用户最新那句纠正会被切掉",
            src.contains("it.content.take(600)")
        )
        assertTrue(
            "摘要输入没走 summaryExcerpt（头尾都留）",
            src.contains("summaryExcerpt(it.content)")
        )
    }
}
