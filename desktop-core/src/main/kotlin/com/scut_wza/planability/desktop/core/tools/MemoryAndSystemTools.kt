package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONObject
import java.io.File

/**
 * 第四批执行体（4 个）：`memory_forget` `usage_report` `plan_category_list` `undo_last_write`。
 *
 * 选它们的依据是**三方差集**（契约 ∩ Electron 有 ∩ 我缺）——不是凭感觉挑：
 * 契约 106 个里，Electron 已实现、我还没做的只剩 27 个，这批取其中「高频且自包含」的四个。
 *
 * 两条设计要点：
 * - **`memory_forget` 接受 id 或 name**：模型通常从 memory_search 拿到的是 name，
 *   逼它先换成 id 纯属制造失败面（Electron 同款理由）；
 * - **`undo_last_write` 的撤销栈由调用方（agent 侧）持有**：本类只负责「拿一次快照回滚」，
 *   不自己维护栈——栈的生命周期必须跟会话走，跟工具类走会在多会话时串味。
 */
class MemoryAndSystemTools(
	private val store: JsonStore,
	private val dataDir: File,
	/** 撤销回调：返回被撤销的操作描述；null = 没有可撤销的操作。由会话侧提供。 */
	private val undoLast: (suspend () -> UndoResult?)? = null,
) {
	data class UndoResult(val tool: String, val collection: String, val restored: Int)

	fun registerAll(ex: ToolExecutor) {
		// ---------------- memory_forget ----------------
		ex.register("memory_forget") { args, ctx ->
			val key = args.optString("id").ifBlank { args.optString("name") }.trim()
			if (key.isEmpty()) return@register "[FAIL] 需要 id 或 name。"
			val target = store.live("memories").firstOrNull {
				it.optString("id") == key || it.optString("name") == key
			} ?: return@register "[FAIL] 未找到记忆 $key。"
			val snap = store.snapshot("memories")
			val ok = store.softDelete("memories", target.optString("id"))
			if (!ok) return@register "[FAIL] 删除记忆失败。"
			ctx.recordCollectionUndo(store, "memory_forget", "memories", snap)
			"已删除记忆 ${target.optString("name")}（编号 ${target.optString("id")}）。历史保留在审计日志中。"
		}

		// ---------------- usage_report（读 tools_audit.jsonl 最近 50 条） ----------------
		ex.register("usage_report") { _, _ ->
			val file = File(dataDir, "tools_audit.jsonl")
			if (!file.exists()) return@register "（暂无审计记录）"
			val lines = try {
				file.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.takeLast(50)
			} catch (_: Exception) {
				return@register "（暂无审计记录）"
			}
			val stats = LinkedHashMap<String, Triple<Int, Int, Long>>() // tool -> (ok, fail, ms)
			for (line in lines) {
				val e = runCatching { JSONObject(line) }.getOrNull() ?: continue
				val tool = e.optString("tool").ifEmpty { continue }
				val cur = stats[tool] ?: Triple(0, 0, 0L)
				stats[tool] = if (e.optBoolean("ok", false)) {
					Triple(cur.first + 1, cur.second, cur.third + e.optLong("ms", 0))
				} else {
					Triple(cur.first, cur.second + 1, cur.third + e.optLong("ms", 0))
				}
			}
			stats.entries.joinToString("\n") { (tool, s) ->
				"$tool: 成功 ${s.first} 失败 ${s.second} 累计 ${s.third}ms"
			}.ifEmpty { "（暂无审计记录）" }
		}

		// ---------------- plan_category_list（PC 只有 tag 分类） ----------------
		ex.register("plan_category_list") { args, _ ->
			val kind = args.optString("kind", "all").lowercase()
			if (kind != "tag" && kind != "all") {
				return@register "[FAIL] kind 要 tag/all（PC 没有 place/folder 分类）。"
			}
			val counts = LinkedHashMap<String, Int>()
			for (rows in listOf(store.live("todos"), store.live("schedules"))) {
				rows.forEach { r ->
					val t = r.optString("tag").trim()
					if (t.isNotEmpty()) counts[t] = (counts[t] ?: 0) + 1
				}
			}
			if (counts.isEmpty()) {
				return@register "还没有任何在用标签（todo_create/todo_edit/schedule_create 传 tag=「名字」即可用起来）"
			}
			"标签：" + counts.entries.sortedByDescending { it.value }.joinToString("、") { "${it.key}×${it.value}" }
		}

		// ---------------- undo_last_write ----------------
		ex.register("undo_last_write") { _, _ ->
			val fn = undoLast ?: return@register "（当前会话没有可撤销的写操作）"
			val r = fn()
				?: return@register "（没有可撤销的写操作）"
			"已撤销：${r.tool} 对「${r.collection}」的修改已回滚，恢复 ${r.restored} 条记录"
		}
	}
}
