package io.github.m0use001.planability.ai.local

import org.json.JSONArray
import org.json.JSONObject

/**
 * 端侧模型输出的**工具调用解析**（2026-12-09 全链路）。
 *
 * GenieX SDK 只回纯文本（无结构化 tool_calls），工具调用以各模型 chat 模板的标记
 * 混在正文里。2026-12-09 真机探针实录（四款全过）：
 *  · Spark-X2.6-1.7B：`Ϩ\n{"name":"__probe","arguments":{"x":"1"}}\nϨ`（JSON 形式）
 *  · Qwen3.5-0.8B / LFM3-1.7B：`Ϩ\n<function=名>\n<parameter=键>\n值\n</parameter>\n</function>\nϨ`
 *  · MiniCPM5-2B：`<function name="名"><param name="键">值</param></function>`
 *
 * [parseLocalToolCalls] 把这些标记剥出来 → [LocalToolCall]（转 OpenAI tool_calls 结构，
 * 由 LocalOpenAiServer 回给 AiStream 的 24 轮工具循环）；正文段去掉标记后原样返回。
 */
data class LocalToolCall(val name: String, val argumentsJson: String)

private val JSON_BLOCK = Regex("Ϩ\\s*(\\{[\\s\\S]*?\\})\\s*Ϩ")
private val FN_MARKUP = Regex("<function(?:=|\\s+name=\")([^\">]+)\"?>([\\s\\S]*?)</function>")
private val PARAM_EQ = Regex("<parameter=([^>]+)>\\s*([\\s\\S]*?)\\s*</parameter>")
private val PARAM_NAME = Regex("<param\\s+name=\"([^\"]+)\">\\s*([\\s\\S]*?)\\s*</param>")
private val WRAPPER = Regex("</?tool_call[^>]*/?>")

/** 参数值：数字/布尔/JSON 尽量还原为原生类型，否则按字符串。 */
private fun coerceArgValue(raw: String): Any {
    val v = raw.trim()
    if (v.isEmpty()) return v
    v.toLongOrNull()?.let { return it }
    v.toDoubleOrNull()?.let { return it }
    if (v == "true" || v == "false") return v == "true"
    // 形如 {..}/[..] 的值原样嵌（宽松解析，坏 JSON 按字符串）
    if ((v.startsWith("{") && v.endsWith("}")) || (v.startsWith("[") && v.endsWith("]"))) {
        runCatching { return JSONObject(v) }
        runCatching { return JSONArray(v) }
    }
    return v
}

/**
 * 从模型输出剥离工具调用标记。返回 (干净正文, 调用列表)。
 * 多个调用按出现顺序保留；坏 JSON 的块忽略（留在正文外不炸）。
 */
fun parseLocalToolCalls(text: String): Pair<String, List<LocalToolCall>> {
    if (!text.contains('Ϩ') && !text.contains("<function") && !text.contains("<tool_call")) {
        return text to emptyList()
    }
    val calls = mutableListOf<LocalToolCall>()
    var out = text
    // ① JSON 形式（Spark / llama.cpp 通用）
    JSON_BLOCK.findAll(out).forEach { m ->
        runCatching {
            val o = JSONObject(m.groupValues[1])
            val name = o.optString("name").orEmpty().trim()
            if (name.isNotBlank()) {
                val args = o.optJSONObject("arguments") ?: JSONObject()
                calls += LocalToolCall(name, args.toString())
            }
        }
    }
    out = JSON_BLOCK.replace(out, "")
    // ② markup 形式（Qwen3.5 / LFM3 / MiniCPM5）
    FN_MARKUP.findAll(out).forEach { m ->
        val name = m.groupValues[1].trim()
        val body = m.groupValues[2]
        val args = JSONObject()
        val params = when {
            PARAM_EQ.containsMatchIn(body) -> PARAM_EQ.findAll(body)
            PARAM_NAME.containsMatchIn(body) -> PARAM_NAME.findAll(body)
            else -> emptySequence()
        }
        params.forEach { p -> args.put(p.groupValues[1].trim(), coerceArgValue(p.groupValues[2])) }
        if (name.isNotBlank()) calls += LocalToolCall(name, args.toString())
    }
    out = FN_MARKUP.replace(out, "")
    // ③ 残余包裹标记与悬空定界符
    out = WRAPPER.replace(out, "")
    out = out.replace('Ϩ', ' ').trim()
    return out to calls
}

/**
 * 把**上一轮 assistant 的 tool_calls**（OpenAI 结构）序列化回端侧模板可读的文本形式
 * （JSON 形式，llama.cpp 模板族通用），供多轮工具循环回填——GenieX 的 ChatMessage
 * 只有 role+content，没有 tool_calls 字段。
 */
fun serializeToolCallsForTemplate(toolCallsJson: String): String {
    val arr = runCatching { JSONArray(toolCallsJson) }.getOrNull() ?: return ""
    val sb = StringBuilder()
    for (i in 0 until arr.length()) {
        val tc = arr.optJSONObject(i) ?: continue
        val fn = tc.optJSONObject("function") ?: continue
        val name = fn.optString("name").orEmpty().trim()
        if (name.isBlank()) continue
        val args = fn.optJSONObject("arguments") ?: run {
            runCatching { JSONObject(fn.optString("arguments")) }.getOrNull() ?: JSONObject()
        }
        sb.append("Ϩ").append(JSONObject().put("name", name).put("arguments", args)).append("Ϩ")
    }
    return sb.toString()
}
