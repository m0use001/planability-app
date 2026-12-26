package app.ui

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 桌面版会话账本 —— 与 Electron `chat_sessions.json` **同一文件同形状**（P2 Chat 最小版）。
 *
 * 契约（Electron 主进程写法直对）：
 * `[{id, title, createdAt, updatedAt, pinned, project?, history: [{role, content, tool_calls?}]}]`
 * - `project` 为**可选**扩展字段（phone-c 2026-12-20）：右板「项目与会话」要按项目分组会话
 *   并给项目行挂计数（手机 WorkbenchDrawer 同构）；Electron 端不读此字段，旧账本无此键 = 未归类。
 * - tool 结果以 `role:"user", content:"[tool results]\n{...}"` 文本条目进 history；
 * - assistant 的工具调用以 `tool_calls: [{id, type:"function", function:{name, arguments}}]` 挂条目上；
 * - 排序真源是 updatedAt（列表里 pinned 优先）。
 *
 * 两端各自写都进同一份账本 —— 列表/历史天然互通，无需同步（P2 各页同思路）。
 */
class ChatSessionsLedger(dataDir: File) {

    data class Meta(
        val id: String,
        val title: String,
        val updatedAt: Long,
        val pinned: Boolean,
        /** 所属项目 id（可选字段，见类头契约注）。 */
        val project: String = "",
    )

    private val file = File(dataDir, "chat_sessions.json")

    /** 全量原始数组（内存态；写盘 = 全量回写，Electron 同为整文件写）。 */
    private val sessions = mutableListOf<JSONObject>()

    init { reload() }

    fun reload() {
        sessions.clear()
        runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) sessions.add(arr.getJSONObject(i))
        }
    }

    fun list(): List<Meta> = sessions
        .map {
            Meta(
                it.optString("id"), it.optString("title"), it.optLong("updatedAt"),
                it.optBoolean("pinned"), it.optString("project"),
            )
        }
        .sortedWith(compareByDescending<Meta> { it.pinned }.thenByDescending { it.updatedAt })

    fun historyOf(id: String): List<JSONObject> {
        val s = sessions.firstOrNull { it.optString("id") == id } ?: return emptyList()
        val arr = s.optJSONArray("history") ?: return emptyList()
        return (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    fun create(title: String, project: String? = null): String {
        val now = System.currentTimeMillis()
        val s = JSONObject()
            .put("id", "s_" + java.lang.Long.toString(now, 36) + "_" + (now % 100_000).toString(36))
            .put("title", title)
            .put("createdAt", now)
            .put("updatedAt", now)
            .put("pinned", false)
        project?.takeIf { it.isNotBlank() }?.let { s.put("project", it) }
        s.put("history", JSONArray())
        sessions.add(s)
        persist()
        return s.getString("id")
    }

    fun rename(id: String, title: String) {
        touch(id) { it.put("title", title) }
    }

    fun setPinned(id: String, pinned: Boolean) {
        touch(id) { it.put("pinned", pinned) }
    }

    /** 删除会话（整条移除；手机 Graph.chat.deleteSession 同语义——工作台树 ⋮ 菜单用）。 */
    fun delete(id: String) {
        val idx = sessions.indexOfFirst { it.optString("id") == id }
        if (idx < 0) return
        sessions.removeAt(idx)
        persist()
    }

    /** 改挂项目（手机移动会话同语义；空串 = 不挂项目，清 key）。 */
    fun setProject(id: String, project: String) {
        touch(id) {
            if (project.isBlank()) it.remove("project") else it.put("project", project)
        }
    }

    /** 追加回合历史（[entries] = {role, content, tool_calls?} 条目），并刷新 updatedAt。 */
    fun appendHistory(id: String, entries: List<JSONObject>) {
        if (entries.isEmpty()) return
        val s = sessions.firstOrNull { it.optString("id") == id } ?: return
        val arr = s.optJSONArray("history") ?: JSONArray().also { s.put("history", it) }
        entries.forEach { arr.put(it) }
        s.put("updatedAt", System.currentTimeMillis())
        persist()
    }

    /** 检查点回滚用：整体替换该会话的 history（transcript → 账本条目的换算在 ChatPane 做）。 */
    fun replaceHistory(id: String, entries: List<JSONObject>) {
        val s = sessions.firstOrNull { it.optString("id") == id } ?: return
        val arr = JSONArray()
        entries.forEach { arr.put(it) }
        s.put("history", arr)
        s.put("updatedAt", System.currentTimeMillis())
        persist()
    }

    private fun touch(id: String, edit: (JSONObject) -> Unit) {
        val s = sessions.firstOrNull { it.optString("id") == id } ?: return
        edit(s)
        s.put("updatedAt", System.currentTimeMillis())
        persist()
    }

    private fun persist() {
        runCatching {
            file.parentFile?.mkdirs()
            val arr = JSONArray()
            sessions.forEach { arr.put(it) }
            file.writeText(arr.toString(), Charsets.UTF_8)
        }
    }
}
