package io.github.m0use001.planability.ai.local

/**
 * 端侧思考文本剥离（2026-12-26）。
 *
 * GenieX SDK 没有 reasoning 独立流——开思考时，思考文本、`</think>` 闭合标记和回答
 * 全部混在正文 token 里出来（`LocalEngine.chat` 早已注明，但出口一直没剥）。真机实测
 * LFM3-1.7B：简单题输出 `…Thus final: 2.</think>2`（标记与答案都进了正文）；稍复杂
 * 的问题只输出一段第三人称自述的思考就直接结束，**根本没有回答段**——用户看到的就是
 * 「半截 CoT 当成回答，然后断了」，且 `status=done` 没有任何提示。
 *
 * 规则（模板在开思考时已把 `<think>` 作为生成前缀注入，所以模型输出里只有闭合标记）：
 * - 本次请求开了思考：没有 `</think>` ⇒ 全文都是思考、回答为空（[NO_ANSWER]）。
 * - 没开思考：原文就是回答，原样透传（出现 `</think>` 也顺手剥掉，防模板异常）。
 */
object LocalThinkSplitter {

    const val START_TAG = "<think>"
    const val END_TAG = "</think>"

    /** finish_reason 自定义值：只有思考、没有回答——映射成用户可见的失败，不许静默 done */
    const val NO_ANSWER = "no_answer"

    data class Parts(val reasoning: String, val content: String)

    fun split(text: String, thinkingEnabled: Boolean): Parts {
        var t = text
        val s = t.indexOf(START_TAG)
        if (s >= 0) t = t.removeRange(s, s + START_TAG.length)
        val e = t.indexOf(END_TAG)
        return when {
            e >= 0 -> Parts(t.substring(0, e), t.substring(e + END_TAG.length))
            thinkingEnabled -> Parts(t, "")
            else -> Parts("", t)
        }
    }

    /** 一帧增量：思考段与回答段可能同时出现（命中闭合标记的那一帧） */
    class Frame(val reasoning: String, val content: String) {
        val isEmpty: Boolean get() = reasoning.isEmpty() && content.isEmpty()
    }

    /**
     * 流式状态机：见到 `</think>` 之前的一切都是思考；尾巴若恰好是标记前缀（如 `</th`）
     * 先扣住不发，防标记被 chunk 切断后漏进正文。[finish] 在生成结束时调用，
     * 此时仍未见闭合标记 ⇒ 剩余全部按思考发出（由调用方判定 NO_ANSWER）。
     */
    class Stream(private val thinkingEnabled: Boolean) {
        private val sb = StringBuilder()
        private var inContent = false
        private var emittedAny = false

        fun feed(token: String): Frame {
            sb.append(token)
            val f = drain()
            if (!f.isEmpty) emittedAny = true
            return f
        }

        fun finish(): Frame {
            val rest = sb.toString().let {
                if (!emittedAny && it.startsWith(START_TAG)) it.removePrefix(START_TAG) else it
            }
            sb.clear()
            // 开了思考仍未见到闭合标记 ⇒ 剩余全是思考，回答为空
            return if (thinkingEnabled && !inContent) Frame(rest, "") else Frame("", rest)
        }

        private fun drain(): Frame {
            if (inContent) {
                val c = sb.toString()
                sb.clear()
                return Frame("", c)
            }
            // 开头的 <think>（模板偶发带出）：尚未发出任何内容时才可能出现在这里
            if (!emittedAny) {
                val s = sb.toString()
                if (isPrefixOf(START_TAG, s)) return Frame("", "") // 整段扣住
                if (s.startsWith(START_TAG)) sb.delete(0, START_TAG.length)
            }
            if (!thinkingEnabled) {
                val c = sb.toString()
                sb.clear()
                return Frame("", c)
            }
            val e = sb.indexOf(END_TAG)
            if (e >= 0) {
                val head = sb.substring(0, e)
                val rest = sb.substring(e + END_TAG.length)
                sb.clear()
                inContent = true
                return Frame(head, rest)
            }
            val hold = tailHold(sb.toString())
            val cut = sb.length - hold
            val head = sb.substring(0, cut)
            sb.delete(0, cut)
            return Frame(head, "")
        }

        /** 末尾有多少字符是闭合标记的前缀（需要扣住，防被 chunk 切断） */
        private fun tailHold(s: String): Int {
            for (len in minOf(END_TAG.length - 1, s.length) downTo 1) {
                if (s.endsWith(END_TAG.substring(0, len))) return len
            }
            return 0
        }

        private fun isPrefixOf(tag: String, s: String): Boolean =
            s.isNotEmpty() && s.length < tag.length && tag.startsWith(s)
    }
}
