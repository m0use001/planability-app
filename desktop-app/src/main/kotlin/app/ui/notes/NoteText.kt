package app.ui.notes

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation

/**
 * 笔记页纯文本层（手机 `NotePreview` + `MarkdownMarkers` 直译，第七批 2026-12-20 phone-c）。
 *
 * 为什么单独一个文件：编辑器的三件事都是**纯函数**——标题洗白（板头动态标题）、
 * 首行派生标题（保存语义）、标记弱化着色（编辑区 visualTransformation）。
 * 纯函数才好钉边界：单测 [NoteTextTest] 逐条钉住（手机侧同款纯函数有单测传统）。
 */
object NoteText {

    private val HEADING = Regex("""^#{1,6}\s*""")
    private val TASK = Regex("""^[-*+]\s+\[[ xX]]\s*""")
    private val BULLET = Regex("""^[-*+]\s+""")
    private val ORDERED = Regex("""^\d+[.)]\s+""")
    private val QUOTE = Regex("""^>\s*""")
    private val WIKI = Regex("""!?\[\[([^\[\]|#\n]{1,120})(?:#[^\[\]|\n]{0,60})?(?:\|([^\[\]\n]{0,60}))?]]""")
    private val MD_LINK = Regex("""\[([^\]]+)]\(([^)\s]+)\)""")
    private val IMAGE = Regex("""!\[[^\]]*]\([^)]*\)""")
    private val EMPHASIS = Regex("""(\*\*|__|~~|`)""")

    /**
     * 单行洗白：去结构前缀 + 行内标记，链接留文字、图片整段去掉。
     * （手机 NotePreview.stripLine 同口径；表格行分支的 `$…$` 避竖线在此简化为
     * 普通 split——笔记表格带绝对值竖线属罕见边角，挂账。）
     */
    fun stripLine(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return ""
        s = IMAGE.replace(s, "")
        s = WIKI.replace(s) { m -> m.groupValues[2].ifBlank { m.groupValues[1] } }
        s = MD_LINK.replace(s) { m -> m.groupValues[1] }
        s = HEADING.replace(s, "")
        s = TASK.replace(s, "")
        s = BULLET.replace(s, "· ")
        s = ORDERED.replace(s, "")
        s = QUOTE.replace(s, "")
        if (s.startsWith("|")) s = s.removePrefix("|").removeSuffix("|").split('|').joinToString(" · ") { it.trim() }
        s = EMPHASIS.replace(s, "")
        return s.trim()
    }

    /**
     * 任意文本 → 一行可读摘要（手机 NotePreview.flatten 同口径）：
     * 跳过与标题重复的首行、逐行 stripLine、空白压一行、超长截断加省略号。
     * 列表行直接 `body.take(60)` 会把 `#`、`[[ ]]` 原样漏到脸上（手机真机截图抓过）。
     */
    fun flatten(text: String, title: String = "", maxChars: Int = 80): String {
        val lines = text.lines()
        var start = 0
        while (start < lines.size && lines[start].isBlank()) start++
        if (start < lines.size && title.isNotBlank()) {
            val first = stripLine(lines[start]).trim()
            if (first.equals(title.trim(), ignoreCase = true)) start++
        }
        val sb = StringBuilder()
        for (i in start until lines.size) {
            if (sb.length > maxChars * 2) break
            val s = stripLine(lines[i])
            if (s.isNotBlank()) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(s)
            }
        }
        val flat = sb.toString().replace(Regex("""\s+"""), " ").trim()
        return when {
            flat.isEmpty() -> "（还没有正文）"
            flat.length > maxChars -> flat.take(maxChars) + "…"
            else -> flat
        }
    }

    /**
     * 字数（手机 NotePreview.wordCount 同口径）：CJK 一字算一字，拉丁按词。
     * `body.length` 在中英混排下量不出「这篇多大」的真实体感。
     */
    fun wordCount(content: String): Int {
        if (content.isBlank()) return 0
        var cjk = 0
        var latinWords = 0
        var inWord = false
        for (ch in content) {
            val isLatin = ch.isLetterOrDigit() && ch.code < 0x2E80
            if (ch.code in 0x3400..0x9FFF || ch.code in 0xF900..0xFAFF) { cjk++; inWord = false }
            else if (isLatin) { if (!inWord) { latinWords++; inWord = true } }
            else inWord = false
        }
        return cjk + latinWords
    }

    /**
     * 与编辑器同口径的派生标题：首个非空行去掉 `#` 与空格、截 30 字。
     * （手机 NotesScreen.firstLineTitle 原样——保存时 title 由正文首行派生，
     * 编辑器**没有独立标题字段**。）
     */
    fun firstLineTitle(content: String): String =
        content.lineSequence().firstOrNull { it.isNotBlank() }
            ?.removePrefix("#")?.removePrefix(" ")?.take(30) ?: ""

    /**
     * 标题行 → (级别, 正文)。只吃掉 `#` 与随后的空白；空标题（`###`）不进标题分支。
     * （手机 NotePreview.splitHeading 原样——真机踩过按匹配长度截断把首字切掉的 bug。）
     */
    fun splitHeading(line: String): Pair<Int, String>? {
        val t = line.trimStart()
        val hashes = t.takeWhile { it == '#' }.length
        if (hashes !in 1..6) return null
        val body = t.drop(hashes).trim()
        if (body.isEmpty()) return null
        return hashes to body
    }
}

/**
 * Markdown 结构标记的弱化着色区间（手机 MarkdownMarkers 直译）。
 *
 * 编辑区仍是纯文本（不做所见即所得），但 `#`、`-`、`>`、`**`、`` ` `` 这些语法字符
 * 压成弱色，一眼分出「哪些是语法、哪些是我的字」。
 *
 * 关键约束：**只着色、不改字**——[OffsetMapping.Identity]，光标/选区全部照旧。
 * 实现是「先按位置打点、再合并成段」：同一字符常被多条规则命中（`**粗**` 同时被
 * 行内 ** 标到），直接收集会得到重叠区间、重复上色。
 */
object MarkdownMarkers {

    private val HEADING = Regex("""^#{1,6}""")
    private val QUOTE = Regex("""^>""")
    private val BULLET = Regex("""^[-*+]""")
    private val ORDERED = Regex("""^\d+[.)]""")
    private val TASK_AFTER_BULLET = Regex("""^[-*+]\s+\[[ xX]]""")
    private val TASK = Regex("""^\[[ xX]]""")
    private val FENCE = Regex("""^```[\w-]*""")

    /** 返回需要弱化的字符区间（含首含尾）。 */
    fun ranges(text: String): List<IntRange> {
        if (text.isEmpty()) return emptyList()
        val mask = BooleanArray(text.length)
        fun mark(from: Int, to: Int) {
            for (i in from..to) if (i in mask.indices) mask[i] = true
        }

        var lineStart = 0
        for (line in text.split('\n')) {
            val t = line.trimStart()
            val base = lineStart + (line.length - t.length)
            listOf(HEADING, QUOTE, BULLET, ORDERED, FENCE).forEach { re ->
                val m = re.find(t) ?: return@forEach
                mark(base + m.range.first, base + m.range.last)
            }
            // 任务框：`- [ ] x` 与裸 `[ ] x` 两种写法都要认
            val task = TASK_AFTER_BULLET.find(t) ?: TASK.find(t)
            if (task != null) {
                val idx = t.lastIndexOf('[', task.range.last)
                if (idx >= 0) mark(base + idx, base + minOf(idx + 2, t.length - 1))
            }
            lineStart += line.length + 1
        }
        // 行内标记：逐处打点（不成对也无害——只影响颜色）
        listOf("**", "__", "~~", "`", "[[", "]]").forEach { tok ->
            var i = text.indexOf(tok)
            while (i >= 0) {
                mark(i, i + tok.length - 1)
                i = text.indexOf(tok, i + tok.length)
            }
        }
        // 合并连续打点
        val out = ArrayList<IntRange>()
        var start = -1
        for (i in mask.indices) {
            if (mask[i]) { if (start < 0) start = i }
            else if (start >= 0) { out += start..(i - 1); start = -1 }
        }
        if (start >= 0) out += start..(mask.size - 1)
        return out
    }
}

/**
 * 把 [MarkdownMarkers.ranges] 换成弱色（手机 MarkdownMarkerTransform 直译）。
 * @param markerColor 标记色（一般是 `onSurfaceVariant` 的淡化版）
 */
class MarkdownMarkerTransform(private val markerColor: Color) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val ranges = MarkdownMarkers.ranges(text.text)
        if (ranges.isEmpty()) return TransformedText(text, OffsetMapping.Identity)
        val styled = buildAnnotatedString {
            append(text)
            ranges.forEach { r ->
                addStyle(
                    SpanStyle(color = markerColor, fontWeight = FontWeight.Normal),
                    r.first,
                    r.last + 1,
                )
            }
        }
        return TransformedText(styled, OffsetMapping.Identity)
    }
}