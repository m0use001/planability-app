package io.github.m0use001.planability.ui.info

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Build
import androidx.compose.ui.graphics.vector.ImageVector
import org.json.JSONObject

/**
 * **工具链显示口径**（2026-12-18，逆向 ZCode 渲染层后对齐）。
 *
 * ZCode 的工具调用链（Electron 渲染层，`app.asar` → `out/renderer/assets/styles-*.js` +
 * `IntlProvider-*.js` 的 `chat.toolCall.*` 词表）是这么画的：
 * - 每个工具调用归入一个**族**（family：file-read / search / shell / edit / todo / agent…），
 *   族名进组标题，桶计数进副标题（「N 个文件 / 搜索 N 次 / 列表 N 项 / 获取 N 次」）；
 * - 每行 = **状态动词**（正在读取/已读取、正在搜索/已搜索、正在执行/已执行）
 *   + **具体目标**（路径 / query / 命令），不是工具名；
 * - 状态独立标注（已完成/执行失败/已拒绝/已停止/等待中/执行中），失败行红标；
 * - 运行中的组标题用**最后一条工具的实时动作**（ZCode `xvn` 从后往前找）；
 * - 组默认收起，点开才看逐条详情；行可点开查看目标（文件/网页）。
 *
 * Planability 这边工具的形态不一样（没有 shell / 没有代码编辑），族与桶按自己的工具表映射；
 * 本文件是**纯函数**（不碰 UI 状态），供 `ProcessChainBlock` / `LiveToolRow` 与单测共用。
 */
internal enum class ToolFamily(
    /** 组标题（族名） */
    val label: String,
    /** 组标题图标（沿用 Material Rounded，与 ChainStepRow 同款 14dp） */
    val icon: ImageVector,
) {
    READ("读取", Icons.Rounded.Description),
    SEARCH("搜索", Icons.Rounded.Search),
    LIST("列表", Icons.Rounded.Folder),
    FETCH("获取", Icons.Rounded.Public),
    MODIFY("变更", Icons.Rounded.Edit),
    TODO("待办日程", Icons.Rounded.Build),
    OTHER("调用", Icons.Rounded.Build),
}

/** 工具名 → 族 */
internal fun toolFamily(tool: String): ToolFamily = when (tool) {
    "file_read_document", "file_read_image", "file_read_text", "file_library_read",
    "note_read", "fs_read_text" -> ToolFamily.READ

    "web_search", "note_search", "memory_search", "library_search", "fs_search", "kb_ask" ->
        ToolFamily.SEARCH

    "file_library_list", "file_list", "fs_list", "notebook_list" -> ToolFamily.LIST

    "web_fetch" -> ToolFamily.FETCH

    "file_library_write", "file_library_mkdir", "file_library_rename", "file_library_delete",
    "fs_write_text", "fs_mkdir", "fs_move", "fs_delete",
    "file_edit_document", "file_edit_sheet", "file_export_document", "file_export",
    "note_create", "note_edit", "note_append", "note_delete",
    "memory_add", "memory_forget", "memory_invalidate", "undo_last_write" -> ToolFamily.MODIFY

    "todo_create", "todo_edit", "todo_complete", "todo_delete",
    "schedule_create", "schedule_update", "schedule_delete",
    "pending_add", "pending_update", "pending_commit", "pending_ignore" -> ToolFamily.TODO

    else -> ToolFamily.OTHER
}

/** 族的动作动词：运行中 / 完成（ZCode `chat.toolCall.read.reading / read.read` 同款） */
internal fun toolFamilyVerb(family: ToolFamily, running: Boolean): String = when (family) {
    ToolFamily.READ -> if (running) "正在读取" else "已读取"
    ToolFamily.SEARCH -> if (running) "正在搜索" else "已搜索"
    ToolFamily.LIST -> if (running) "正在列出" else "已列出"
    ToolFamily.FETCH -> if (running) "正在获取" else "已获取"
    ToolFamily.MODIFY -> if (running) "正在修改" else "已修改"
    ToolFamily.TODO -> if (running) "正在更新" else "已更新"
    ToolFamily.OTHER -> if (running) "正在调用" else "已调用"
}

/**
 * 从工具参数里抽**具体目标**（路径 / query / url / 标题）。
 * 抽取不到返回空串（UI 侧回退工具名）。
 */
internal fun toolCallTarget(tool: String, argsJson: String): String {
    val obj = runCatching { io.github.m0use001.planability.ai.JsonRepair.parseObject(argsJson) }
        .getOrNull() ?: return ""
    val keys = when (toolFamily(tool)) {
        ToolFamily.READ, ToolFamily.MODIFY -> listOf("path", "file", "filePath", "file_path", "title", "name", "notebook")
        ToolFamily.SEARCH -> listOf("query", "q", "keyword", "question", "path")
        ToolFamily.LIST -> listOf("path", "dir", "library", "project")
        ToolFamily.FETCH -> listOf("url", "uri", "link")
        ToolFamily.TODO -> listOf("title", "content", "text", "id", "name")
        ToolFamily.OTHER -> listOf("query", "path", "title", "name", "id")
    }
    return pickString(obj, keys)
}

private fun pickString(obj: JSONObject, keys: List<String>): String {
    for (k in keys) {
        val v = obj.opt(k)
        if (v != null && v != JSONObject.NULL) {
            val s = v.toString().trim()
            if (s.isNotEmpty() && s != "null") return s
        }
    }
    return ""
}

/** 单条工具调用行：动词态 + 目标（ZCode 的 kindLabel + primaryText） */
internal fun toolCallHeadline(call: ChainCall, running: Boolean): String {
    val fam = toolFamily(call.name)
    val verb = toolFamilyVerb(fam, running)
    val target = toolCallTarget(call.name, call.args)
    return if (target.isBlank()) verb else "$verb · $target"
}

/**
 * **折叠态统计文案**（2026-12-19，照抄 ZCode `chat.summaryGroup.*` 词表）：
 * ZCode 的 summaryGroup 统计 `B_n`：
 *   explore → `已查阅 {n} 项`
 *   run     → `已执行 {n} 命令`（我们的通用工具按量词「项」）
 *   change  → `已修改 {n} 文件`（按去重路径数）；无路径 → `已修改 {n} 次（路径未知）`
 *   separator `，`；全空回退 `思考`（ZCode `summaryGroup.reasoning`）。
 *
 * 映射到我们的工具族：READ/SEARCH/LIST/FETCH → 查阅；MODIFY → 修改；TODO/OTHER → 执行。
 */
internal fun chainStatistics(calls: List<ChainCall>): String {
    var explore = 0
    var run = 0
    var unresolved = 0
    val files = LinkedHashSet<String>()
    for (c in calls) {
        when (toolFamily(c.name)) {
            ToolFamily.READ, ToolFamily.SEARCH, ToolFamily.LIST, ToolFamily.FETCH -> explore++
            ToolFamily.MODIFY -> {
                val p = toolCallTarget(c.name, c.args).trim()
                if (p.isBlank()) unresolved++ else files.add(p)
            }
            ToolFamily.TODO, ToolFamily.OTHER -> run++
        }
    }
    val parts = ArrayList<String>(4)
    if (explore > 0) parts += "已查阅 $explore 项"
    if (run > 0) parts += "已执行 $run 项"
    if (files.isNotEmpty()) parts += "已修改 ${files.size} 文件"
    if (unresolved > 0) parts += "已修改 $unresolved 次（路径未知）"
    return parts.joinToString("，").ifEmpty { "思考" }
}

/** 工具结果状态（ZCode `chat.toolCall.status.*` 词表） */
internal enum class ToolResultStatus(val label: String) {
    RUNNING("执行中"),
    COMPLETED("已完成"),
    FAILED("执行失败"),
    DENIED("已拒绝"),
    STOPPED("已停止"),
}

/** 从回执正文前缀判状态：`[OK]` / `[FAIL]` / `[DENIED]`（缺回执=进行中） */
internal fun toolResultStatus(resultContent: String?, running: Boolean): ToolResultStatus {
    if (resultContent == null) return if (running) ToolResultStatus.RUNNING else ToolResultStatus.STOPPED
    return when {
        resultContent.startsWith("[OK]") -> ToolResultStatus.COMPLETED
        resultContent.startsWith("[DENIED]") -> ToolResultStatus.DENIED
        else -> ToolResultStatus.FAILED
    }
}

// ============================================================================
// 2026-12-25 DSH（DeepSeek Harness 0.16.0 / 内核 0.3.0-rc.2）对标过程流口径
// 真源：DSH Desktop app.asar sourcemaps →
//   ui-chat/src/client/chat/step-process.ts、
//   ui-chat/src/client/conversation-nodes/process-activity.ts、
//   ui-chat/src/client/chat/message-chrome.ts、
//   ui-tool/src/client/tool/models/tool-call-model.ts。
// 设计原则（与旧 ZCode 词表并存，不破坏既有纯函数守卫）：
//   1. 三态措辞：准备 / 正在 / 已（DSH message.stepProcess.prepare.* / * / done.*）；
//   2. 折叠标题按活动类别出现次数取前 3 合成自然语句（"已读取文件并执行命令"），
//      >3 类加「等」，不用「查阅 · N 次（英文工具名顿号串）」；
//   3. 时长用「X秒 / X分Y秒」（DSH duration.compact*）；
//   4. 参数摘要取首个有效键、单行归一化、160 字截断（DSH LIVE_TOOL_DETAIL_MAX_CHARS）；
//   5. 失败回执给可读归因（DSH tool.webFetch.failure.*），不甩原始异常栈；
//   6. 展开的参数/结果只在展开时按需格式化，折叠态零 JSON 序列化。
// ============================================================================

/** DSH ToolRowState：准备 / 运行 / 成功 / 失败 / 停止 */
internal enum class ToolPhase { PREPARE, RUNNING, DONE }

/** 三态族动词（DSH stepProcess.prepare.* / stepProcess.* / stepProcess.done.*） */
internal fun toolFamilyVerb(family: ToolFamily, phase: ToolPhase): String = when (family) {
    ToolFamily.READ -> when (phase) {
        ToolPhase.PREPARE -> "准备读取文件"
        ToolPhase.RUNNING -> "正在读取文件"
        ToolPhase.DONE -> "已读取文件"
    }
    ToolFamily.SEARCH -> when (phase) {
        ToolPhase.PREPARE -> "准备搜索"
        ToolPhase.RUNNING -> "正在搜索"
        ToolPhase.DONE -> "已搜索"
    }
    ToolFamily.LIST -> when (phase) {
        ToolPhase.PREPARE -> "准备列出文件"
        ToolPhase.RUNNING -> "正在列出文件"
        ToolPhase.DONE -> "已列出文件"
    }
    ToolFamily.FETCH -> when (phase) {
        ToolPhase.PREPARE -> "准备访问网页"
        ToolPhase.RUNNING -> "正在访问网页"
        ToolPhase.DONE -> "已访问网页"
    }
    ToolFamily.MODIFY -> when (phase) {
        ToolPhase.PREPARE -> "准备修改文件"
        ToolPhase.RUNNING -> "正在修改文件"
        ToolPhase.DONE -> "已修改文件"
    }
    ToolFamily.TODO -> when (phase) {
        ToolPhase.PREPARE -> "准备更新日程待办"
        ToolPhase.RUNNING -> "正在更新日程待办"
        ToolPhase.DONE -> "已更新日程待办"
    }
    ToolFamily.OTHER -> when (phase) {
        ToolPhase.PREPARE -> "准备调用工具"
        ToolPhase.RUNNING -> "正在调用工具"
        ToolPhase.DONE -> "已调用工具"
    }
}

/** DSH `stepProcess.joinTwo` / `sharedPrefix` / `more`：按类别频次取前 3 合成一句 */
internal fun processActivityTitle(calls: List<ChainCall>): String {
    if (calls.isEmpty()) return "已完成分析"
    val ranked = calls.groupingBy { toolFamily(it.name) }.eachCount()
        .entries.sortedWith(compareByDescending<Map.Entry<ToolFamily, Int>> { it.value }
            .thenBy { it.key.ordinal })
    val labels = ranked.take(3).map { toolFamilyVerb(it.key, ToolPhase.DONE) }
    val continuation = { s: String -> s.replaceFirst("已", "") }
    val title = when (labels.size) {
        1 -> labels[0]
        2 -> "${labels[0]}并${continuation(labels[1])}"
        else -> labels[0] + "、" + labels.drop(1).joinToString("、") { continuation(it) }
    }
    return if (ranked.size > 3) "$title 等" else title
}

/** DSH `thinkingTitle`：尚无工具动作 = 「正在分析请求」，有动作 = 「{已做}，正在思考下一步」 */
internal fun thinkingProcessTitle(calls: List<ChainCall>): String =
    if (calls.isEmpty()) "正在分析请求" else "${processActivityTitle(calls)}，正在思考下一步"

/** DSH duration.compactSeconds / compactMinutes */
internal fun formatRunDuration(ms: Long): String {
    val sec = (ms / 1000L).coerceAtLeast(0L)
    return if (sec < 60) "${sec}秒" else "${sec / 60}分${sec % 60}秒"
}

/** DSH LIVE_TOOL_DETAIL_MAX_CHARS：目标/摘要单行归一化 + 截断 */
internal fun compactDetail(raw: String, maxChars: Int = 160): String {
    val s = raw.replace(Regex("\\s+"), " ").trim()
    return if (s.length <= maxChars) s else s.take(maxChars - 1).trimEnd() + "…"
}

/** DSH tool.webFetch.failure.* 归因：失败首行给可读原因，不裸甩栈/HTML */
internal fun toolFailureReason(resultContent: String): String? {
    if (!resultContent.startsWith("[FAIL]")) return null
    val body = resultContent.removePrefix("[FAIL]").trim()
    val low = body.lowercase()
    return when {
        "timeout" in low || "timed out" in low || "超时" in body -> "连接超时，请检查网络或稍后重试"
        "connection refused" in low || "econnrefused" in low || "连接被拒绝" in body ->
            "连接被拒绝，请检查地址或代理"
        "Unable to resolve host" in body || "enotfound" in low || "dns" in low || "无法解析" in body ->
            "无法解析域名，请检查网络或 DNS 设置"
        "certificate" in low || "ssl" in low || "证书" in body -> "安全证书校验失败，请检查系统时间或代理"
        "429" in body || "rate limit" in low || "限流" in body -> "请求过于频繁，稍后自动换号重试"
        "interrupted" in low || "已中断" in body -> "连接中断，请稍后重试"
        "unreachable" in low || "网络不可达" in body -> "网络或主机不可达，请检查网络连接"
        else -> compactDetail(body, 90).ifBlank { "工具执行失败，详情见输出" }
    }
}

/** DSH TurnProcessNodeView：整轮收尾标签（停止/失败覆盖时长） */
internal fun settledTurnLabel(spanMs: Long, stopped: Boolean, failed: Boolean): String = when {
    stopped -> "已停止"
    failed -> "处理失败"
    else -> "已完成，用时 ${formatRunDuration(spanMs)}"
}
