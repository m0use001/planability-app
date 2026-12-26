package app.ui

import io.github.m0use001.planability.desktop.core.model.JsonRepair
import org.json.JSONObject

/**
 * 聊天正文分段解析 —— 从手机端 `ui/info/ChatComponents.kt`（ChatSegment/ChatComp）直译（P2.5）。
 *
 * 模型在正文里用围栏吐组件卡：` ```qa {"questions":[…]}` ``` `。解析器把正文切成
 * [ChatSegment.Md] / [ChatSegment.Card]；保留手机端踩坑形成的全部止损语义：
 * - ` ```qa {...}``` ` 内联闭合写法；
 * - **未闭合围栏止损**（模型常漏收尾 ```，一旦当前 body 已能解析成合法 JSON，
 *   后续正文回归 Markdown，不再被吞进等宽代码框——2026-10-12 真机事故）；
 * - DSML 标记归一（模型吐 `<｜DSML｜ qa>` 时翻译成围栏，同走一条解析路径）；
 * - 留痕标记行（`[qa-result]` 等）只用于状态还原，不渲染。
 * - 原文型卡（html/svg）围栏正文即整份文档，不做 JSON 修复。
 *
 * 纯字符串/JSON 逻辑，无 Compose 依赖 → 单测直接覆盖故障形状。
 */
sealed class ChatSegment {
    /** 常规 markdown 文本段。 */
    data class Md(val text: String) : ChatSegment()

    /** 内嵌组件卡（type ∈ [ChatComp.TYPES]）。 */
    data class Card(val type: String, val json: JSONObject) : ChatSegment()

    /** 原文组件卡（html/svg）：围栏正文是整份文档，不是 JSON。 */
    data class RawCard(val type: String, val body: String) : ChatSegment()
}

object ChatComp {
    val TYPES = setOf("plan", "qa", "schedule", "checklist", "file", "image", "html", "svg")
    val RAW_TYPES = setOf("html", "svg")

    const val CUSTOM_LABEL = "自己填"
    const val CUSTOM_INDEX = -2
    val MARKERS = listOf("[qa-result]", "[qa-custom]", "[sched-sent]", "[check-done]")

    /** 提取消息尾部留痕标记行（卡片状态还原用）。 */
    fun metaOf(content: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        content.lines().forEach { line ->
            val t = line.trim()
            MARKERS.forEach { m ->
                if (t.startsWith(m)) out[m.trim('[', ']')] = t.removePrefix(m).trim()
            }
        }
        return out
    }

    /** 模型输出专用容错 JSON（严格解析优先，失败才修）。 */
    fun looseJsonObject(text: String): JSONObject? {
        val t = text.trim()
        val a = t.indexOf('{')
        val b = t.lastIndexOf('}')
        if (a > 0 || b in 1 until t.length - 1) {
            if (a >= 0 && b > a) JsonRepair.parseObject(t.substring(a, b + 1))?.let { return it }
        }
        return JsonRepair.parseObject(t)
    }

    /**
     * 围栏名不可信时的形状归类（2026-12-11 视觉验收轮实锤：lfm2.5-vl-3b 带着完整协议提示
     * 仍把围栏名写成 ```json——JSON 结构全对、就是名字不对）。只对 `json`/无名围栏调用；
     * 形状判据取各卡必有一且互不混淆的顶层字段，匹配不到回 null（保持原文回落）。
     */
    fun classifyByShape(j: JSONObject): String? {
        if (j.has("questions")) return "qa"
        if (j.has("steps")) return "plan"
        if (j.has("items")) {
            // schedule 的 items[] 是对象且带 start；checklist 的 items[] 是字符串数组
            val first = j.optJSONArray("items")?.optJSONObject(0)
            return if (first != null && (first.has("start") || first.has("location"))) "schedule" else "checklist"
        }
        return null
    }

    /** DSML 标记归一（纯字符串，先翻译再解析）。 */
    fun normalizeComponentMarkup(content: String): String {
        if (!content.contains("DSML", ignoreCase = true)) return content
        var s = content
        val open = Regex("<[｜|]\\s*DSML\\s*[｜|]\\s*([A-Za-z]+)\\s*>", RegexOption.IGNORE_CASE)
        s = open.replace(s) { m ->
            val name = m.groupValues[1].lowercase()
            if (name in TYPES) "```$name" else ""
        }
        val close = Regex("</[｜|]\\s*DSML\\s*[｜|]\\s*[A-Za-z_]*\\s*>", RegexOption.IGNORE_CASE)
        s = close.replace(s) { "```" }
        s = s.lines()
            .filterNot { line ->
                val t = line.trim()
                t.startsWith("<｜DSML｜") || t.startsWith("<|DSML|") ||
                    t.startsWith("</｜DSML｜") || t.startsWith("</|DSML|")
            }
            .joinToString("\n")
        return s
    }

    /** 把 assistant 正文拆成 文本段 / 组件卡段（未闭合或非法 JSON 的围栏回落为文本）。 */
    fun parse(content: String): List<ChatSegment> {
        val out = mutableListOf<ChatSegment>()
        val buf = StringBuilder()
        val lines = normalizeComponentMarkup(content).lines()
        var i = 0
        fun flush() {
            if (buf.isNotBlank()) out += ChatSegment.Md(buf.toString().trimEnd('\n'))
            buf.clear()
        }
        while (i < lines.size) {
            val trimmed = lines[i].trim()
            if (MARKERS.any { trimmed.startsWith(it) }) { i++; continue } // 留痕行不渲染
            val after = trimmed.removePrefix("```").trim()
            val fenceName = after.substringBefore(' ').trim()
            // ```json 也进解析门：围栏名不可信（模型常把组件卡写成 ```json），进门后按形状归类
            if (trimmed.startsWith("```") && (fenceName in TYPES || fenceName == "json")) {
                // 内联 JSON：```qa {...}```
                var inline = after.substringAfter(' ', "").trim()
                var closedInline = false
                if (inline.endsWith("```")) {
                    inline = inline.removeSuffix("```").trim(); closedInline = true
                }
                if (closedInline) {
                    if (fenceName in RAW_TYPES) {
                        flush()
                        out += ChatSegment.RawCard(fenceName, inline)
                        i++
                        continue
                    }
                    val j = looseJsonObject(inline)
                    if (j != null) {
                        flush()
                        // ```json {...}```：名字是模型写错的，按形状归类（否则永远回落为代码块）
                        val name = if (fenceName == "json") classifyByShape(j) else fenceName
                        if (name != null) {
                            out += ChatSegment.Card(name, j)
                            i++
                            continue
                        }
                        // 形状不匹配（普通代码示例）→ 整行回落为文本，不出卡
                        buf.append(trimmed).append('\n')
                        i++
                        continue
                    }
                }
                // 单行闭合写法且 JSON 解析失败 → 放弃围栏、保留它自己那一行（后续是正文）
                if (closedInline) {
                    flush()
                    buf.append(trimmed).append('\n')
                    i++
                    continue
                }
                // 未闭合单行写法仍需把行内残余算进围栏正文
                val body = StringBuilder(inline)
                if (inline.isNotEmpty()) body.append('\n')
                i++
                var closed = false
                var jsonOk = false
                while (i < lines.size) {
                    val lt = lines[i].trim()
                    if (lt.startsWith("```")) { closed = true; i++; break }
                    if (MARKERS.any { lt.startsWith(it) }) { i++; continue }
                    body.append(lines[i]).append('\n'); i++
                    // 未闭合围栏止损：body 已能解析成合法 JSON 时后续行归正文
                    val cand = body.toString().trimEnd()
                    if (fenceName !in RAW_TYPES && cand.isNotEmpty() && cand.endsWith("}")) {
                        if (looseJsonObject(cand) != null) { jsonOk = true; break }
                    }
                }
                if (fenceName in RAW_TYPES) {
                    if (closed) {
                        flush()
                        out += ChatSegment.RawCard(fenceName, body.toString().trimEnd('\n'))
                    } else {
                        // 模型常漏原文围栏收尾：按结束标签切出真实卡片正文，其余回归 Markdown
                        val bodyStr = body.toString()
                        val endTag = if (fenceName == "svg") "</svg>" else "</html>"
                        val p = bodyStr.indexOf(endTag, 0, ignoreCase = true)
                        if (p >= 0) {
                            val cut = p + endTag.length
                            flush()
                            out += ChatSegment.RawCard(fenceName, bodyStr.substring(0, cut).trimEnd('\n'))
                            val rest = bodyStr.substring(cut).trimStart('\n')
                            if (rest.isNotBlank()) buf.append(rest)
                        } else {
                            buf.append(trimmed).append('\n').append(body)
                        }
                    }
                    continue
                }
                if (closed || jsonOk) {
                    val json = looseJsonObject(body.toString())
                    if (json != null) {
                        // ```json 围栏（多行写法）同款形状归类
                        val name = if (fenceName == "json") classifyByShape(json) else fenceName
                        if (name != null) {
                            if (!closed && i < lines.size && lines[i].trim().startsWith("```")) i++
                            flush()
                            out += ChatSegment.Card(name, json)
                            continue
                        }
                        // 形状不匹配（普通代码示例）→ 围栏原样回落为文本代码块
                        if (!closed && i < lines.size && lines[i].trim().startsWith("```")) i++
                        buf.append(trimmed).append('\n').append(body)
                        buf.append("```\n")
                        continue
                    }
                }
                // 未闭合/非法：围栏原样回落为文本
                buf.append(trimmed).append('\n').append(body)
                if (closed) buf.append("```\n")
                continue
            }
            buf.append(lines[i]).append('\n')
            i++
        }
        flush()
        return out
    }
}
