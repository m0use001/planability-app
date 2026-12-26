package io.github.m0use001.planability.ai

import io.github.m0use001.planability.data.ChatMessage
import org.json.JSONObject

/**
 * 上下文/摘要用到的**纯函数**（不碰 Graph / Room / Android），给单测用。
 *
 * ## 为什么要单独一个文件
 * 这个仓库的单测依赖只有 junit（没有 Robolectric / MockK），凡是 `ContextEngine.assemble`
 * 那种要 Graph 的路径在 JVM 里跑不起来，只能"钉源码"——那种断言一改实现就瞎。
 * 所以把「哪些消息算会话内容」「切点怎么算」「摘要怎么合并」抽成纯函数，
 * 测试可以给出**确定性断言**（输入 → 输出），而不是 grep 源码。
 *
 * 来源：`◆/ref-runtime-study.md` §7.4 的第一档。
 */

/** 每轮摘要保留最近多少条（tool 消息也计入） */
const val KEEP_RECENT = 8

/**
 * 会话内容的**唯一**过滤口径。
 *
 * 改之前全仓有 4 份不同的过滤（摘要输入 F1、读侧载荷 F2、上下文显示 F3、记忆检索 F4），
 * 其中 F1 只收 `user/assistant`、F2 还收 `tool`，于是 `lastSummarizeIndex`（按 F1 算）
 * 被 F2 当成下标用 → 下标漂移：**该摘要的没摘要掉**（F1 ⊆ F2，只会少不会多）。
 *
 * 现在两处都走这里。规则：
 * - `id > clearBefore`（用户手动"从这里重新开始"之后的不算）
 * - 角色只收 user / assistant / tool
 * - 正文与 toolCalls 同时为空的消息不要（流式占位、被清空的空壳）
 */
fun effectiveTranscript(msgs: List<ChatMessage>, clearBefore: Long): List<ChatMessage> =
    msgs.filter {
        it.id > clearBefore &&
            it.role in listOf("user", "assistant", "tool") &&
            (it.content.isNotBlank() || it.toolCallsJson.isNotBlank())
    }

/**
 * 摘要切点：前 [n] 条里，最近 [keepRecent] 条不摘要。
 * 返回 0 表示"没有可摘要的"。
 */
fun summarizeCut(n: Int, keepRecent: Int = KEEP_RECENT): Int =
    (n - keepRecent).coerceAtLeast(0)

/**
 * 把切点吸附到"工具轮边界"上：切点若落在一条 `tool` 消息上，说明它的 assistant 调用
 * 在切点之前 —— 这样切出来的历史会以"没有对应调用的工具结果"开头，模型会 400 或开始编造。
 *
 * 处理：把切点**往后**推到第一条非 tool 消息（被跳过的 tool 结果算进已摘要部分）。
 * 只往前推、不往后退：往后退会让索引倒退（重复摘要）。
 */
fun snapCutToToolSafe(msgs: List<ChatMessage>, cut: Int): Int {
    var c = cut.coerceIn(0, msgs.size)
    while (c < msgs.size && msgs[c].role == "tool") c++
    return c
}

/**
 * 请求消息序列净化（2026-12-08 真机 400：◆「辅助学习微积分」报
 * 「an assistant message must follow a user message」）。
 *
 * 两个来源：
 * ① [ContextEngine.capHistory] 从**尾部**按组保留，保留段的第一组可能是 assistant
 *    （它的 user 前缀被裁掉了）→ 请求首条不是 user，云端直接 400；
 * ② 历史里存在**空 assistant 消息**（content 空且无 tool_calls——工具轮被中断时留下的
 *    占位行），它夹在 tool 结果之后同样违反「assistant 必须跟在 user 后」。
 *
 * 规则（顺序执行）：
 * · 丢「空 assistant」（无 content 且无 tool_calls）；
 * · 丢「孤立 tool」（它前面没有带 tool_calls 的 assistant——同组的后续 tool 结果合法）；
 * · 首条不是 user 时，前移到第一条 user（连同其后的工具组）。
 *
 * 纯函数，可单测；发送请求前必过这一道。
 */
fun sanitizeApiSequence(msgs: List<ChatApiMessage>): List<ChatApiMessage> {
    if (msgs.isEmpty()) return msgs
    val out = ArrayList<ChatApiMessage>(msgs.size)
    // 同组工具结果合法：assistant(tool_calls) 之后的**多条** tool 都算这一组的
    var pendingToolGroup = false
    for (m in msgs) {
        if (m.role == "tool") {
            if (pendingToolGroup) out += m else continue // 孤立 tool：丢
            continue
        }
        if (m.role == "assistant" && m.content.isBlank() && m.toolCallsJson.isBlank()) {
            pendingToolGroup = false
            continue // 空 assistant：丢
        }
        out += m
        pendingToolGroup = m.role == "assistant" && m.toolCallsJson.isNotBlank()
    }
    val firstUser = out.indexOfFirst { it.role == "user" }
    return if (firstUser > 0) out.subList(firstUser, out.size).toList() else out
}

/**
 * 单条消息的 token 估算：正文 + 工具调用 JSON，再 +4 作为消息框架开销。
 *
 * 之前只算 `content`，于是**带 toolCalls 的 assistant 消息被估成 0**，
 * 而工具结果（一次 OCR 可以到 1.2 万 token）恰恰是最容易撑爆窗口的东西。
 */
/**
 * 单条消息的 token 估算：正文 + 工具调用 JSON + **思考** + 框架开销。
 *
 * 2026-12-16 修（用户「AI 输出变得极其卡顿，几个 tok/s」）：原来**没算 reasoning**。
 * 而 DeepSeek 系要求思考模式**必须原样回传 reasoning_content**（不带就 400）——
 * 于是「算出来的 12K 预算」实际发出去 38K token（实测：请求日志 msgs=14 chars=18352，
 * 另加 reasoning 约 11.7K 字），每个 token 都要 attend 3 倍长的上下文 → 解码速率
 * 从 ~16 tok/s 塌到 ~4 tok/s。**估算必须包含线上真会发的字段**，否则预算形同虚设。
 */
fun estMessageTokens(m: ChatMessage): Int =
    ContextEngine.estTokens(m.content) + ContextEngine.estTokens(m.toolCallsJson) +
        ContextEngine.estTokens(m.reasoning) + 4

/**
 * 发出去的 [ChatApiMessage] 的同一条估算（content + toolCallsJson + **reasoning** + 4）。
 *
 * 2026-12-16：同 [estMessageTokens]——漏算 reasoning 会让 capHistory 按「假 12K」裁，
 * 真实发出 3 倍上下文 → 解码速率塌到 4 tok/s（见上条注释）。
 */
fun estApiMessageTokens(m: ChatApiMessage): Int =
    ContextEngine.estTokens(m.content) + ContextEngine.estTokens(m.toolCallsJson) +
        ContextEngine.estTokens(m.reasoning) + 4

/**
 * **请求消息序列的装配顺序**（2026-12-16，前缀缓存）。
 *
 * prompt 模板顺序是 **system → tools → messages**（DeepSeek 官方实测，见 tmp/cache-probe.py）：
 * system 里任何易变字符都会把**它之后全部**（tools 块 + 整段历史，每轮 30K+）踢出前缀缓存。
 * 真机会话 288 实测：prompt 38,338 token，缓存只命中 4,480（≈静态 system 前缀）。
 *
 * 所以顺序必须是：
 *   ① 静态 system（规则/画像/组件协议——逐轮不变）
 *   ② 历史（上一轮 user 之前的部分，逐轮**只追加**→前缀稳定）
 *   ③ 易变块（当前时间 + 用户上下文 chips + 世界书表面段——逐轮变）
 *   ④ 本轮 user
 *   ⑤ post_history（卡的收尾禁令）
 *
 * 易变块插在「最后一条 user 之前」而不是末尾：这样它在**历史之后**，
 * 上一轮请求的整段历史仍落在稳定前缀里（命中只差最后一条 user 那一小段）。
 */
fun assembleApiMessages(
    system: String,
    history: List<ChatApiMessage>,
    volatileBlocks: List<ChatApiMessage>,
    postHistory: String = "",
): List<ChatApiMessage> {
    val out = ArrayList<ChatApiMessage>(history.size + volatileBlocks.size + 2)
    out += ChatApiMessage("system", system)
    val lastUser = history.indexOfLast { it.role == "user" }
    if (lastUser >= 0) {
        out += history.subList(0, lastUser)
        out += volatileBlocks
        out += history.subList(lastUser, history.size)
    } else {
        out += history
        out += volatileBlocks
    }
    if (postHistory.isNotBlank()) out += ChatApiMessage("system", postHistory)
    return out
}

/**
 * 摘要锚点（消息 id）→ transcript 里的起始下标：第一条 `id > 锚点` 的消息。
 *
 * 这是 `lastSummarizedMessageId`（v39，M6）唯一的换算口径，读侧 `assemble` 与摘要侧
 * `summarizeNow` 都走它。要求列表按 id 升序（`ChatDao.messagesOf` 的 `ORDER BY id` 保证）：
 * - 锚点 0（没摘要过）→ 0；
 * - 锚点在列表里 → 它后面那条的下标；
 * - 锚点 id 比现存所有消息都大（它自己及以后被删过）→ `msgs.size`：
 *   剩下的都是比锚点更早的消息，**本来就都已摘要**（摘要正文在 memoryPrompt 里），
 *   全部裁掉是正确语义，重发才是冗余。
 */
fun summarizeStartIndex(msgs: List<ChatMessage>, anchorId: Long): Int {
    if (anchorId <= 0L) return 0
    val first = msgs.indexOfFirst { it.id > anchorId }
    return if (first < 0) msgs.size else first
}

/**
 * 摘要锚点只前进不后退（两条摘要路径并发时，先算完的那条不会被后来者覆盖回去）。
 * 消息 id 全会话单调递增，max 就是"覆盖到更晚"。
 */
fun nextSummarizeAnchor(currentAnchor: Long, coveredId: Long): Long = maxOf(currentAnchor, coveredId)

/**
 * 把请求历史对半拆开的切点：从 [desired] 往回吸附到**组边界**，
 * 绝不把 tool_calls 声明与它的结果拆开（拆开 = 下次请求 400 或模型编造，与 capHistory 同一条铁律）。
 * 返回值 ∈ [1, msgs.size]；开头就是一整组拆不动时返回 1（至少拆掉一条，主循环还有次数兜底）。
 */
fun splitSafeIndex(msgs: List<ChatApiMessage>, desired: Int): Int {
    var i = desired.coerceIn(1, msgs.size)
    // i 不是组起点：它是 tool 结果，或它的前一条是带 toolCalls 的 assistant（它的结果还没收完）。
    // i == msgs.size 是合法切点（保留段为空，调用方自己拒绝），此时没有 msgs[i] 可看
    while (i > 1 && i < msgs.size && (msgs[i].role == "tool" ||
                (msgs[i - 1].role == "assistant" && msgs[i - 1].toolCallsJson.isNotBlank()))
    ) i--
    return i
}

/**
 * 工具结果的**线上**预算（token）。只裁 wire 副本：DB 与 UI 永远是全文，可回溯
 * （学 Coomi"压缩后完整历史仍可回溯"）。一条工具结果 6000 token ≈ 一次超大读文件/OCR，
 * 超过它的会话里 capHistory 整组整组地丢——先就地裁它，保住工具对与最近对话。
 */
const val TOOL_RESULT_WIRE_TOKENS = 6000

/**
 * 头部占比。错误信息、退出码、结论几乎都在**尾部**（PURE ToolResultTruncation 的上游 bug 记录：
 * 只留头 32KB，把最有价值的尾巴恰恰丢了），所以头拿 60%、尾拿 40%。
 */
const val TOOL_RESULT_HEAD_RATIO = 0.6

/** 省略标记自身约 20 token，从预算里预留，免得标记把结果顶回超预算（PURE 同款手法） */
private const val ELISION_RESERVE_TOKENS = 32

data class ToolWireCopy(val text: String, val truncated: Boolean, val elidedChars: Int, val base64Runs: Int)

/**
 * ≥[minChars] 的连续 base64 段是内联二进制（图片/附件），对文本模型只有成本没有信息
 * （Coomi `sanitize_long_encoded_data` 同思想，ref-cost-study §3.4）。返回替换后文本与命中段数。
 */
fun elideInlineBase64(text: String, minChars: Int = 4096): Pair<String, Int> {
    if (text.length < minChars) return text to 0
    var hits = 0
    val replaced = Regex("[A-Za-z0-9+/]{$minChars,}={0,2}").replace(text) { mr ->
        hits++
        "[base64 内联数据省略 ${mr.value.length} 字符]"
    }
    return replaced to hits
}

/**
 * 工具结果的线上副本：先洗 base64，再按 [maxTokens] 预算做"头 + 省略标记 + 尾"。
 * 纯函数、零 IO——DB 里存的还是全文，wire 上只发裁过的。预算太小（头尾会重叠）时只留头：
 * 标记是元数据，丢了它 = 模型看到的数据静默缺失（PURE 同款取舍）。
 */
fun truncateToolResultWire(
    text: String,
    maxTokens: Int = TOOL_RESULT_WIRE_TOKENS,
    headRatio: Double = TOOL_RESULT_HEAD_RATIO,
): ToolWireCopy {
    val (cleaned, base64Runs) = elideInlineBase64(text)
    if (ContextEngine.estTokens(cleaned) <= maxTokens) return ToolWireCopy(cleaned, false, 0, base64Runs)
    val budget = (maxTokens - ELISION_RESERVE_TOKENS).coerceAtLeast(1)
    val headBudget = (budget * headRatio.coerceIn(0.0, 1.0)).toInt().coerceAtMost(budget)
    val tailBudget = budget - headBudget
    val headEnd = advanceByBudget(cleaned, 0, cleaned.length, headBudget)
    val tailStart = advanceByBudget(cleaned, cleaned.length, 0, tailBudget)
    if (tailBudget <= 0 || tailStart <= headEnd) {
        val head = cleaned.substring(0, headEnd).trimEnd()
        val elided = cleaned.length - head.length
        return ToolWireCopy(head + elisionMarker(elided), true, elided, base64Runs)
    }
    val head = cleaned.substring(0, headEnd).trimEnd()
    val tail = cleaned.substring(tailStart).trimStart()
    val elided = cleaned.length - head.length - tail.length
    return ToolWireCopy(head + "\n\n" + elisionMarker(elided) + "\n" + tail, true, elided, base64Runs)
}

private fun elisionMarker(elidedChars: Int): String =
    "…[中段省略约 $elidedChars 字；全文在会话记录里，用户可查看]…"

/**
 * 与 [ContextEngine.estTokens] 同一公式（CJK 1/字、其余 3.5 字符/token）的按预算取边界。
 * 正向（limit ≥ start）：返回**独占**终点下标（跨线字符算进头部）；
 * 反向（limit < start）：返回**含**的起点下标（跨线字符算进尾部）。
 * 预算 [budget] ≤ 0 时直接返回 start（不取任何内容）。
 */
private fun advanceByBudget(text: String, start: Int, limit: Int, budget: Int): Int {
    if (budget <= 0) return start
    var cjk = 0
    var other = 0
    if (limit >= start) {
        var i = start
        while (i < limit) {
            if (text[i].code >= 0x2E80) cjk++ else other++
            if ((cjk + other / 3.5).toInt() >= budget) return i + 1
            i++
        }
        return limit
    }
    var i = start - 1          // 反向：start 是独占端，读取要从 start-1 开始
    while (i >= limit) {
        if (text[i].code >= 0x2E80) cjk++ else other++
        if ((cjk + other / 3.5).toInt() >= budget) return i
        i--
    }
    return limit
}

/**
 * **摘要块的状态行前缀**（2026-12-18）。
 *
 * 用户实报「模型忘记我学到 4.4 还是 4.5」——取证后定性：**不是主模型笨，是摘要链造的**。
 * 摘要链的病根是「追加式」：每批摘要都带自己的「未完：…」行，
 * 真机◆ 的 memoryPrompt 里同时躺着 12/10~12/16 的 6 条「未完：4.4 下一段」
 * 和 12/17 的「4.4 第三段例已讲」——模型得自己做「以最新为准」的仲裁，
 * 一字之差就翻车（而且摘要里还有「Ch4.1–4.5」这种**章节范围**，与「4.4」这个**节号**
 * 混在同一段文字里，数字空间直接撞车）。
 *
 * 修法：每次摘要**必须**带一行 `【当前状态】…`（当前学到哪、日期、最近结论），
 * 合并时用新摘要的状态行**替换**旧的状态行 —— 「当前进度」永远只有一份，
 * 陈旧的「未完」行不再与新状态并存。
 */
const val SUMMARY_STATE_PREFIX = "【当前状态】"

/**
 * 摘要内容前的**能力声明澄清**（2026-12-20，◆ 实证）。
 *
 * 摘要里可能残留旧轮次模型自己编的借口：「文件工具未挂上」「读不了本地文件」。
 * 模型读到就当事实 → 之后每轮直接说「我手上只有联网搜索，读不了文件」，
 * **连工具都不试**（真机：tools 明明每轮都在，tools_audit 0 调用）。
 * 摘要正对模型之前钉一句：旧摘要里的能力说法不代表当前，以本次 tools 列表为准。
 *
 * 2026-12-21 补第二层（◆ 体测成绩失忆实证）：锚点之前的原文被摘要覆盖后，
 * 模型看不到那轮的成绩表格和图片，被问到时**编**「图片没有留存 / 上传没成功」——
 * 实际消息与附件文件都在库里/盘上。钉死：压缩边界要如实交代，不许臆测数据丢失。
 */
const val SUMMARY_CAVEAT =
    "（说明：以下为历史摘要记录。若其中出现「工具未挂上 / 读不了某文件 / 我没有某工具」之类说法，" +
        "那只是当轮模型自己当时的说法、不代表你现在的能力——工具是否可用以你本次收到的 tools 列表为准；" +
        "遇到这类旧说法请直接调用工具验证，不要复述旧说法。" +
        "另外：摘要只记要点，被摘要覆盖的更早原文（具体数据、表格、图片内容）可能不在本轮上下文——" +
        "用户若问摘要段之前的详细内容，如实说明「更早的原文已压缩为摘要、细节不在我这轮上下文里」，" +
        "可请用户指出摘要中的线索或重发相关内容；不要声称图片丢失、没有留存或上传失败。）\n"

/** 旧账戳：摘要链里那些「未完：…」的旧进度（有状态行时盖戳，不删）。 */
const val OLD_DEBT_MARK = "〔旧账〕"


/** 一行是不是状态行。 */
fun isSummaryStateLine(line: String): Boolean = line.trimStart().startsWith(SUMMARY_STATE_PREFIX)

/** 取文本里**最后**一条状态行（没有则 null）。 */
fun lastSummaryStateLine(text: String): String? =
    text.lineSequence().filter { isSummaryStateLine(it) }.lastOrNull()?.trim()

/** 取文本里**第一**条状态行（没有则 null）。 */
fun firstSummaryStateLine(text: String): String? =
    text.lineSequence().filter { isSummaryStateLine(it) }.firstOrNull()?.trim()

/**
 * 合并滚动摘要：旧摘要在前、新摘要在后，超 [cap] 时保留**最新**的部分。
 *
 * 原来是 `merged.take(cap)` —— Kotlin 的 take 取的是**开头**，所以超限时被砍掉的
 * 正是刚写进去的新摘要，而 `lastSummarizeIndex` 照样推进 → 那段内容既不在 history
 * 也不在 summary 里（静默丢）。这里是 `takeLast`。
 *
 * 2026-12-18 再加一条：**状态行唯一且不可被驱逐**。
 * - 旧摘要里的状态行会被新摘要的状态行**替换**（不是并存）——否则模型看到十几条
 *   互相矛盾的「未完：…」照样会答错当前进度；
 * - cap 超限时先砍正文（从最旧开始），状态行永远保留 —— 它是「学到哪了」的唯一权威。
 */
fun mergeSummary(prev: String, addition: String, cap: Int): String {
    val prevState = lastSummaryStateLine(prev)
    val addState = firstSummaryStateLine(addition)
    val base = prev.lineSequence().filterNot { isSummaryStateLine(it) }.joinToString("\n").trim()
    val addBody = addition.lineSequence().filterNot { isSummaryStateLine(it) }.joinToString("\n").trim()
    val state = (addState ?: prevState).orEmpty()
    // 旧块里那些「未完：…」是**进度旧账**（真机◆ 一次摘要链里叠了 6 条互相
    // 矛盾的「未完：4.4 下一段」）。有状态行时给它们盖上「旧账」戳 ——
    // 不是删（别的未了事项也在里面），是让模型知道"这些是历史账，当前状态看状态行"。
    val markedBase = if (state.isBlank()) base else base.lineSequence().joinToString("\n") { line ->
        if (line.contains("未完") && !line.trimStart().startsWith(OLD_DEBT_MARK)) {
            OLD_DEBT_MARK + line
        } else line
    }
    val body = listOf(markedBase, addBody).filter { it.isNotBlank() }.joinToString("\n\n")
    // 正文按 cap 截断（取最新），但**状态行永不驱逐**——它就是"当前进度"唯一权威
    val stateBudget = if (state.isBlank()) 0 else state.length + 1
    val bodyCap = (cap - stateBudget).coerceAtLeast(0)
    val keptBody = if (bodyCap <= 0) "" else body.takeLast(bodyCap)
    return if (state.isBlank()) keptBody else (state + "\n" + keptBody).trim()
}

/**
 * 把摘要正文里的【当前状态】行**提到最前面**（2026-12-18）。
 *
 * 摘要模型不总是听话：它可能把状态行写在第二行，甚至写成
 * 「要点1；【当前状态】12/18：…」，让状态行淹没在要点里。
 * 这里做一次**归一**：找到第一处【当前状态】，把它连同后面的内容提成独立首行，
 * 原位置剩下的文字退回正文。找不到就原样返回（不硬造状态行）。
 */
fun normalizeSummaryState(text: String): String {
    if (text.isBlank()) return text
    val lines = text.lines()
    var state: String? = null
    val body = ArrayList<String>(lines.size)
    for (line in lines) {
        val idx = line.indexOf(SUMMARY_STATE_PREFIX)
        if (state == null && idx >= 0) {
            val tail = line.substring(idx + SUMMARY_STATE_PREFIX.length).trim()
            state = (SUMMARY_STATE_PREFIX + tail).trim()
            val head = line.substring(0, idx).trim()
            if (head.isNotEmpty()) body.add(head)
        } else {
            body.add(line)
        }
    }
    val st = state ?: return text
    return (listOf(st) + body.filter { it.isNotBlank() }).joinToString("\n").trim()
}

/**
 * **单次滚动摘要的输入预算**（token，2026-12-18）。
 *
 * 阈值现在按**模型窗口**推导（1M 窗口 → 历史预算 200K → 摘要阈值 150K），
 * 未摘要积压一次性可能有十几万 token（真机◆ 整个会话 ≈ 1.2M tokens）。
 * 一次全喂进去既贵、又可能超过压缩槽模型的上下文（本机 2B 只有 32K），
 * 所以单次只取**最旧的一段**（前缀），锚点前进到这段末尾，剩下的下一轮继续——
 * 大积压会被拆成几轮慢慢消化，而不是一次炸掉。
 */
const val SUMMARY_INPUT_TOKENS = 30_000

/**
 * 从待摘要消息里取**最旧的前缀**，累计 token 不超过 [maxTokens]（至少 1 条）。
 * 纯函数；输入为空返回空。
 */
fun <T> summarySlice(list: List<T>, maxTokens: Int, tokensOf: (T) -> Int): List<T> {
    if (list.isEmpty()) return list
    var acc = 0
    var end = 0
    for (i in list.indices) {
        val t = tokensOf(list[i])
        if (i > 0 && acc + t > maxTokens) break
        acc += t
        end = i + 1
    }
    return list.subList(0, end).toList()
}

/**
 * 摘要输入的单条摘录（2026-12-18）。
 *
 * 原来直接 `content.take(600)` —— 只取**开头**。用户的最新纠正/结论通常在**结尾**
 * （「是 4.4 不是 4.5」「其实学到 4.5 了」），一刀切在 600 字处 → 正好被切掉，
 * 摘要模型只看到半句 → 状态写错。改成**头 + 尾**都留，中间省略。
 */
fun summaryExcerpt(text: String, head: Int = 400, tail: Int = 200): String {
    if (text.length <= head + tail) return text
    val h = text.take(head)
    val t = text.takeLast(tail)
    return "$h\n…[中段省略 ${text.length - head - tail} 字]…\n$t"
}

/**
 * v47：**轮分组**——「详细上下文编辑」的选取单位。
 * 1 轮 = 1 条 user 消息 + AI 对它的全部回答（assistant / tool 往返），到下一条 user 前。
 * 纯函数（只依赖入参），单测钉住边界：开头无 user、连续多条 user、空列表。
 */
data class ChatRound(
    /** 本轮第一条（user）消息 id */
    val firstId: Long,
    /** 本轮最后一条消息 id */
    val lastId: Long,
    /** 在入参列表里的下标区间（含两端），取原文/算 token 用 */
    val indexRange: IntRange,
    /** 首条 user 消息的第一行截断（列表预览用） */
    val preview: String
)

fun chatRounds(msgs: List<ChatMessage>): List<ChatRound> {
    if (msgs.isEmpty()) return emptyList()
    val rounds = ArrayList<ChatRound>()
    var start = 0
    for (i in 1..msgs.size) {
        val isBoundary = i == msgs.size || msgs[i].role == "user"
        if (isBoundary) {
            val first = msgs[start]
            rounds += ChatRound(
                firstId = first.id,
                lastId = msgs[i - 1].id,
                indexRange = start..(i - 1),
                preview = first.content.lineSequence().firstOrNull()?.take(60) ?: ""
            )
            start = i
        }
    }
    return rounds
}

/**
 * v47：手动区间压缩覆盖的**消息 id 集合**（区间 [first..last] 全闭）。
 * 组装过滤 / 自动摘要排除 / 会话渲染三处共用同一口径，改这里改一处。
 */
fun compactedIdSet(markers: List<io.github.m0use001.planability.data.CompactMarkerEntity>): Set<Long> = buildSet {
    for (m in markers) {
        if (m.firstCompactedMessageId > 0 && m.lastCompactedMessageId >= m.firstCompactedMessageId) {
            for (id in m.firstCompactedMessageId..m.lastCompactedMessageId) add(id)
        }
    }
}

/**
 * **区间摘要质量门**（2026-12-22，用户实报「压缩了但没给我压缩完文段」）。
 *
 * 真机证据：会话 283 手动压缩 #753-776 后，落库的 summary 是
 * `[12/22 #753-776] [#753] 用户：现在我需要你当Python编程助手…[#754] 助手：…`
 * ——**模型把输入 transcript 逐条抄回来了**，827 字全是对话转录，没有一条是浓缩要点。
 * 根因：压缩槽设置的本机 4B 在端点上实际是 0.6B（alignLocal 改写），0.6B 没能力
 * 遵循摘要指令；而 askSummaryModel 的三级链「第一个非空回复就 break」→ 转录被当成功。
 *
 * **2026-12-23 结构性根治（用户拍板「质量门是打地鼠，换模型又不行」）**。
 *
 * 旧做法是正则猜「这段像不像转录」——拦了 `[#N] 用户：` 它换 `#N\n用户：`，
 * 换个模型再换一种写法，永远追不完。这是**负向猜测**，注定打地鼠。
 *
 * 新做法是**正向契约**：压缩模型必须产出固定 schema 的 JSON
 * （`facts`/`decisions`/`pending`/`preferences` 四个字符串数组）。
 * 逐条转录在**结构上就不是合法 JSON**——无论它用什么格式写都过不了解析，
 * 换模型、换措辞都不会失效。校验的是「是否满足我定义的契约」，不是「像不像某种坏格式」。
 *
 * 第二道是**直接度量复制**（`verbatimCopyRatio`）：不枚举格式，而是算输出里有多大
 * 比例是输入的逐字片段。转录≈高比例，真摘要（转述）≈低比例。这是对「抄」这件事的
 * 直接测量，同样与格式无关。
 *
 * 两道都不判长度（用户两次拍板：不许 200 字硬限、也不许按条数预算——大段讲解
 * 信息密度高，压缩结果可以很长，短了才是丢信息）。
 *
 * @return 格式化后的可读摘要；不是合法 JSON / 字段缺失 / 全空 → null（继续 fallback）。
 */
fun parseRangeSummary(raw: String): String? {
    val text = stripFences(raw).trim()
    if (text.isEmpty()) return null
    val start = text.indexOf('{')
    val end = text.lastIndexOf('}')
    if (start < 0 || end <= start) return null
    val obj = runCatching { JSONObject(text.substring(start, end + 1)) }.getOrNull() ?: return null

    val sections = listOf(
        "facts" to "关键事实",
        "decisions" to "已做决定",
        "pending" to "未完成事项",
        "preferences" to "用户偏好",
    )
    val out = StringBuilder()
    var itemCount = 0
    for ((key, label) in sections) {
        val arr = obj.optJSONArray(key) ?: return null   // 四个键必须都在（契约，不是猜测）
        val items = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val v = arr.opt(i)
            if (v !is String) return null                // 值必须是字符串
            val s = v.trim()
            if (s.isEmpty()) return null                 // 不许空串占位
            items += s
        }
        if (items.isEmpty()) continue                    // 该类确实没有 → 跳过这一节
        if (out.isNotEmpty()) out.append('\n')
        out.append("【").append(label).append("】\n")
        items.forEach { out.append("- ").append(it).append('\n') }
        itemCount += items.size
    }
    if (itemCount == 0) return null                      // 四个数组全空 = 没内容
    return out.toString().trim()
}

/** 剥掉 ```json ... ``` / ``` ... ``` 围栏（模型常在 JSON 外再包一层）。 */
private fun stripFences(s: String): String {
    val t = s.trim()
    if (!t.startsWith("```")) return t
    val body = t.removePrefix("```")
    val nl = body.indexOf('\n')
    val afterLang = if (nl >= 0) body.substring(nl + 1) else body
    val close = afterLang.lastIndexOf("```")
    return if (close >= 0) afterLang.substring(0, close) else afterLang
}

/**
 * 输出里**逐字复制**输入的字符占比（0..1）。
 *
 * 只做一件事：量「你抄了多少」，不猜格式。做法是把输入切成 k-gram 集合，
 * 再看输出每个位置是否落在输入的某段逐字片段里。
 * 转录（无论 `[#N] 用户：` 还是 `#N\n用户：`）都接近 1.0；真摘要接近 0。
 *
 * k 取 12：短于 12 字的片段（数字、公式、专有名词）不算抄袭——
 * 提示词要求这些**必须原样照抄**，不能因此误伤。
 */
fun verbatimCopyRatio(output: String, input: String, k: Int = 12): Float {
    val o = normalizeForCopy(output)
    val i = normalizeForCopy(input)
    if (o.length < k || i.length < k) return 0f
    val grams = HashSet<String>(i.length - k + 1)
    for (idx in 0..i.length - k) grams.add(i.substring(idx, idx + k))
    val hit = BooleanArray(o.length)
    for (idx in 0..o.length - k) {
        if (grams.contains(o.substring(idx, idx + k))) {
            for (j in idx until idx + k) hit[j] = true
        }
    }
    var covered = 0
    for (h in hit) if (h) covered++
    return covered.toFloat() / o.length
}

/** 复制度量用的归一：小写 + 折叠所有空白，避免排版差异虚高/虚低。 */
private fun normalizeForCopy(s: String): String =
    s.lowercase().replace(Regex("\\s+"), "")

/** 第二道：逐字复制占比过高 = 转录，不是摘要。阈值 0.5。 */
fun isVerbatimTranscript(output: String, input: String): Boolean =
    verbatimCopyRatio(output, input) >= 0.5f
