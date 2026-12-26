package io.github.m0use001.planability.ai

/**
 * 记忆名/场景的**写入侧规范化**（2026-12-16 加）。
 *
 * ## 为什么要有
 * 抽取提示词明文要求 `name` 是「短唯一名（英文 slug 或 2~6 字中文词）」、
 * **不许把场景句当 name**，但实测模型大面积违规（真机库 2026-12-16 实证）：
 * - `用户 #1146 学习微积分` —— 把**发言编号**当 name；
 * - `我在和用户做方程学习` / `在用户做个人小说写作 - ◆…` —— 把 **scene 句**当 name；
 * - `在 11-13 日用户发言后，助手确认用户 #6920 指出…` —— 把**整段叙事**当 name；
 * - scene 里也塞编号：`用户 #7075 决定以体测为目标…`（#7075 在库里查无此条 = 编造来源）。
 *
 * 写入侧原本只有 `trim().take(40)`（零校验），于是脏名直接进库 → 再由
 * `safeSlug(name)+".md"` 变成**文件名**，污染整个项目记忆目录。
 * 模型不守规矩是常态，**代码必须兜底**：这里把名字拉回「短、稳定、可当文件名」。
 *
 * 原则：**不丢信息**——被剥掉的编号/场景句并非消失：编号去掉即可（溯源是
 * `source_message_ids` 的职责），场景句降级到 scene 字段（那里才是它的位置）。
 */
internal object MemoryNameNormalizer {

    /** 发言编号标记：`[用户 #123]`、`用户 #123-`、`用户 #123 ` 等（也含英文 user #123） */
    private val userMarker = Regex("""[\[【(（]?\s*(?:用户|user)\s*#\s*\d+\s*[\]】)）]?\s*[-—–:：]?\s*""")

    /** 「我在和用户做X」型 scene 句（当 name 用时剥掉前缀，只留宾语） */
    // 2026-12-16 放宽：真机脏名里还有「我在和用户从群聊记录里提取日程与待办」
    // （动词不是 做/学/聊）、「用户在用户 #7304 做腾讯文档任务规划」（多一个「在」）。
    // 宁可多剥一层前缀，也别让整句进文件名。
    private val sceneSentence = Regex(
        """^(?:我在(?:和|与)用户|在用户|用户在|(?:和|与)用户|给用户做)(?:做|学|聊|从)?\s*(.+)$"""
    )

    /** 日期前缀：「在 11-13 日」「于 11月13日」 */
    private val datePrefix = Regex("""^(?:在|于)\s*\d{1,2}\s*[-/月]\s*\d{1,2}\s*日?\s*""")

    /** 裸日期前缀：「11-05 微积分进度跟进」「10-30 群聊要点」 */
    private val bareDatePrefix = Regex("""^\d{1,2}\s*[-/月]\s*\d{1,2}\s*日?\s*""")

    /** 「用户发言后」这类转述开头 */
    private val utteranceTail = Regex("""用户(?:发言|消息)(?:后|中)?[，,]?\s*""")

    /** 文件系统非法字符（导出时 safeSlug 还会再兜一层，这里先清干净） */
    private val illegal = Regex("""[\\/:*?"<>|\r\n\t]+""")

    /** 截断分隔符：副标题破折号 + 句读 + 竖线/括号（真机脏名「小说创作任务｜NULL零号机」「用户画像（三个月后仍成立）」） */
    private val cutTokens = listOf(
        " - ", " — ", "–", "，", "。", "；", "！", "？", ",", ".", ";", "!", "?", "、",
        "｜", "|", "（", ")", "）", "(",
    )

    /** 句子感标点：描述若带这些，就不是「名字」，不能拿来当名字 */
    private val sentencePunct = Regex("""[，。；！？,.;!?…]""")

    /** 名字长度上限：短名字才是「稳定短词」，超过就说明模型在写句子 */
    const val MAX_LEN = 12

    /** 只有指纹/哈希的名字（`#9b996b`）——等于没有名字，按空名处理 */
    private val hashLike = Regex("""^[#a-fA-F0-9]{4,}$""")

    /**
     * 规范化记忆名。返回非空（实在没救时给 "memory"）。
     *
     * @param raw 模型给的 name
     * @param description 模型给的一句话描述（名字没救时拿它顶上）
     */
    fun normalize(raw: String, description: String = ""): String {
        val n0 = clean(raw)
        // 合规的英文 slug（无中文、无编号、≤40 字）→ **原样保留**：
        // 规范化是为了治「模型把句子当名」，别反过来把好名字改坏。
        if (isSlugLike(n0)) return n0.take(40).ifBlank { "memory" }
        var n = n0
        // 只有指纹/哈希的名字（`#9b996b`）= 没有名字 → 按空名处理，去描述里找
        if (hashLike.matches(n)) n = ""
        // scene 句当 name → 只留宾语（「我在和用户做方程学习」→「方程学习」）
        val m = sceneSentence.find(n)
        if (m != null) {
            // 先按分隔符截（副标题「 - ◆…」），**再**去词内空格：
            // 顺序反了会把「个人小说写作 - ◆」变成「个人小说写作-◆」，
            // 而带空格的破折号就不再是分隔符了（真机脏名实证）。
            var tail = trimToPhrase(m.groupValues[1].trim().trim('-', '—', '–', '_', ' '))
            // 去掉词内空格（「心理学习作英文 Essay」→「心理学习作英文Essay」）——
            // 混排名字里的空格会让文件名多出一截、也让去重对不上。
            tail = tail.replace(Regex("""\s+"""), "")
            if (tail.isNotBlank()) n = tail
        }
        n = trimToPhrase(n)
        if (n.length > MAX_LEN) {
            // 太长 = 模型在写句子：**优先截自己的话**（保留原措辞），
            // 不用描述顶——描述往往也是整句，接上去只是换一种难看。
            n = n.take(MAX_LEN).trim()
        }
        if (n.isBlank()) {
            // 名字彻底空了（只剩「用户 #7312」「#9b996b」这类）→ 描述里找一个像名字的
            val fromDesc = nameFromDescription(description)
            if (fromDesc != null) n = fromDesc
        }
        return n.ifBlank { "memory" }
    }

    /**
     * 从描述里找一个**像名字**的短语（描述本身也可能是一句 scene 句 → 同样走一遍规则）。
     * 描述是整句、带句读、还带编号的 → 不合格（当没找到）。
     */
    private fun nameFromDescription(description: String): String? {
        if (description.isBlank()) return null
        val d = normalize(description)   // 递归一次（不带描述参数，不会无限递归）
        if (d.isBlank() || d == "memory") return null
        if (d.length > MAX_LEN) return null
        if (sentencePunct.containsMatchIn(d)) return null
        if (d.contains('#') || d.contains("发言")) return null
        // 只有数字/短横线的候选（「11」）不是名字——多半是从描述里截出来的日期碎片
        if (d.none { it.code > 127 && it.isLetter() } && d.none { it.isLetter() }) return null
        return d
    }

    /** 合规 slug：无中文、无编号标记、无句读，短（≤40） */
    private fun isSlugLike(s: String): Boolean =
        s.isNotBlank() && s.length <= 40 &&
            s.none { it.code > 127 } &&
            s.none { it == '#' } &&
            s.none { it in "，。；！？,.;!?" }

    /** 剥编号标记 + 日期前缀 + 转述开头，清掉非法字符 */
    private fun clean(s: String): String {
        var n = userMarker.replace(s.trim(), "").trim()
        n = datePrefix.replace(n, "").trim()
        n = bareDatePrefix.replace(n, "").trim()
        n = utteranceTail.replace(n, "").trim()
        n = illegal.replace(n, " ").replace(Regex("""\s+"""), " ").trim()
        return n
    }

    /** 截到第一个分隔符（并去尾） */
    private fun trimToPhrase(s: String): String {
        var n = s.trim()
        for (tok in cutTokens) {
            val i = n.indexOf(tok)
            if (i > 0) { n = n.substring(0, i).trim(); break }
        }
        return n.trim('-', '—', '–', '_', ' ')
    }

    /**
     * 清理 scene：剥掉发言编号标记（「用户 #7075 决定…」→「决定…」）。
     * scene 允许是句子，所以**不**做长度截断。
     */
    fun cleanScene(raw: String): String =
        userMarker.replace(raw.trim(), "").replace(Regex("""\s+"""), " ").trim()
}
