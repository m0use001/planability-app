package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.mcp.McpHub
import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONObject
import java.io.File

/**
 * 第三批执行体（逐条对齐 Electron `tools.ts` 的 note/schedule 补全 + extend 域）。
 *
 * 11 个：`note_search` `note_read` `note_append` `schedule_update`
 * `assistant_list` `assistant_create` `assistant_edit` `assistant_delete`
 * `mcp_list` `mcp_connect` `mcp_disconnect` `skill_list`。
 *
 * ## 两条从 Electron 注释里继承下来的硬约束
 * 1. **`schedule_update` 只改传入字段**：一次「改标题」不该把时间清空——那是替换不是修改；
 * 2. **`assistant_edit` 不许改 `key` 与 `builtin`**：key 是配置引用、builtin 决定重启后是否
 *    重新播种；让模型改这两个等于让它悄悄接管或永久改掉一个内置人格。
 */
class ExtendTools(
	private val store: JsonStore,
	private val dataDir: File,
	private val mcp: McpHub? = null,
	/** 技能目录（缺省 `<dataDir>/skills`）；与壳层共用，读取失败按无技能处理。 */
	private val skillsDir: File = File(dataDir, "skills"),
) {

	private val fDate = java.time.format.DateTimeFormatter.ofPattern("M月d日")

	private fun fmtDate(d: String?): String =
		if (d.isNullOrBlank()) "" else runCatching { java.time.LocalDate.parse(d).format(fDate) }.getOrDefault(d)

	fun registerAll(ex: ToolExecutor) {
		// ---------------- note 检索 ----------------
		ex.register("note_search") { args, _ ->
			val q = args.optString("query")
			if (q.isEmpty()) return@register "[FAIL] query 为空"
			val limit = args.optInt("limit", 20).coerceAtLeast(1)
			val needle = q.lowercase()
			store.live("notes")
				.filter { (it.optString("title") + "\n" + it.optString("body")).lowercase().contains(needle) }
				.take(limit)
				.map { n -> "# ${n.optString("title")} [${n.optString("id")}]\n${n.optString("body").take(400)}" }
				.joinToString("\n---\n")
				.ifEmpty { "（无匹配笔记）" }
		}

		ex.register("note_read") { args, _ ->
			val id = args.optString("id")
			val n = store.live("notes").firstOrNull { it.optString("id") == id }
				?: return@register "未找到该笔记（可能已删除）。"
			"${n.optString("title").ifEmpty { "（无标题）" }}\n\n${n.optString("body")}"
		}

		ex.register("note_append") { args, _ ->
			val id = args.optString("id")
			val extra = args.optString("text")
			if (id.isEmpty() || extra.isBlank()) return@register "[FAIL] 缺少 id 或 text；追加内容为空时不做任何事。"
			val n = store.live("notes").firstOrNull { it.optString("id") == id }
				?: return@register "未找到该笔记（可能已删除）。"
			val body = n.optString("body")
			val merged = if (body.isEmpty()) extra else body + "\n\n" + extra
			val mergedObj = JSONObject(n.toString()).put("body", merged)
			val rec = store.upsert("notes", mergedObj)
			"已在「${rec.optString("title").ifEmpty { "（无标题）" }}」末尾追加 ${extra.length} 字，当前共 ${merged.length} 字"
		}

		// ---------------- schedule_update（只改传入字段） ----------------
		ex.register("schedule_update") { args, _ ->
			val id = args.optString("id")
			val cur = store.live("schedules").firstOrNull { it.optString("id") == id }
				?: return@register "未找到该日程（可能已删除）。"
			val rep = Repeat.paramOf(
				args.optString("repeat").takeIf { args.has("repeat") },
				args.optString("repeat_until").takeIf { args.has("repeat_until") },
			)
			rep.error?.let { return@register "[FAIL] $it" }

			val merged = JSONObject(cur.toString())
			val changed = mutableListOf<String>()
			// 只改传入字段（undefined 不参与），与 Electron 的 `if (input[k] !== undefined)` 同语义
			for (k in listOf("title", "date", "startIso", "endIso", "note", "tag", "labels")) {
				if (args.has(k) && !args.isNull(k)) {
					merged.put(k, args.optString(k))
					changed += k
				}
			}
			for (k in listOf("project", "priority")) {
				if (args.has(k) && !args.isNull(k)) {
					merged.put(k, args.optInt(k, 0))
					changed += k
				}
			}
			rep.rule?.let { merged.put("repeat", it); changed += "repeat" }
			if (rep.clear) { merged.remove("repeat"); changed += "repeat" }

			if (changed.isEmpty()) return@register "没有给出任何要改的字段。"
			val rec = store.upsert("schedules", merged)
			val day = rec.optString("date").ifBlank { rec.optString("startIso").take(10) }
			"已更新日程 ${rec.optString("title").ifEmpty { "（未命名）" }}（${fmtDate(day)}），改动字段：${changed.joinToString("、")}"
		}

		// ---------------- assistants ----------------
		ex.register("assistant_list") { _, _ ->
			val list = store.live("assistants")
			if (list.isEmpty()) return@register "（没有助手人格）"
			list.joinToString("\n") { a ->
				"${a.optString("name")}｜id=${a.optString("id")}｜key=${a.optString("key")}" +
					if (a.optInt("builtin", 0) != 0) "｜内置" else ""
			}
		}

		ex.register("assistant_create") { args, _ ->
			val name = args.optString("name").trim()
			val sysPrompt = args.optString("systemPrompt").trim()
			if (name.isEmpty() || sysPrompt.isEmpty()) return@register "[FAIL] 名称和 systemPrompt 都不能为空。"
			val key = args.optString("key").trim().ifEmpty {
				"asst_" + java.lang.Long.toString(System.currentTimeMillis(), 36)
			}
			val obj = JSONObject()
				.put("key", key)
				.put("name", name)
				.put("systemPrompt", sysPrompt)
				.put("color", args.optString("color").ifEmpty { "#5B8CFF" })
			args.optString("slogan").takeIf { it.isNotEmpty() }?.let { obj.put("slogan", it) }
			if (args.has("temperature") && !args.isNull("temperature")) obj.put("temperature", args.optDouble("temperature", 0.7))
			val rec = store.upsert("assistants", obj)
			"已创建助手「${rec.optString("name")}」（key=${rec.optString("key")}）。在设置里选它即对后续对话生效。"
		}

		ex.register("assistant_edit") { args, _ ->
			val id = args.optString("id")
			val cur = store.live("assistants").firstOrNull { it.optString("id") == id }
				?: return@register "未找到该助手（可用 assistant_list 查看）。"
			// key 与 builtin 刻意不允许改（见类注释）
			val merged = JSONObject(cur.toString())
			val changed = mutableListOf<String>()
			for (k in listOf("name", "color", "slogan", "systemPrompt")) {
				if (args.has(k) && !args.isNull(k)) { merged.put(k, args.optString(k)); changed += k }
			}
			if (args.has("temperature") && !args.isNull("temperature")) {
				merged.put("temperature", args.optDouble("temperature", 0.7)); changed += "temperature"
			}
			if (changed.isEmpty()) return@register "没有给出任何要改的字段。"
			val rec = store.upsert("assistants", merged)
			"已更新助手「${rec.optString("name")}」，改动字段：${changed.joinToString("、")}"
		}

		ex.register("assistant_delete") { args, _ ->
			val id = args.optString("id")
			if (store.softDelete("assistants", id)) "已删除助手 $id" else "未找到该助手。"
		}

		// ---------------- mcp 清单（若有 hub 才能改状态） ----------------
		ex.register("mcp_list") { _, _ ->
			val hub = mcp ?: return@register "（MCP 未接入）"
			val list = hub.list()
			if (list.isEmpty()) return@register "（没有配置 MCP 服务器）"
			list.joinToString("\n") { m ->
				"${m.name}｜${if (m.enabled) "已启用" else "已停用"}｜${m.url}"
			}
		}

		ex.register("mcp_connect") { args, _ ->
			val hub = mcp ?: return@register "[FAIL] MCP 未接入"
			val id = args.optString("id")
			val target = hub.list().firstOrNull { it.id == id }
				?: return@register "未找到该 MCP 服务器（可用 mcp_list 查看）。"
			hub.setEnabled(id, true)
			"已启用 MCP 服务器「${target.name}」"
		}

		ex.register("mcp_disconnect") { args, _ ->
			val hub = mcp ?: return@register "[FAIL] MCP 未接入"
			val id = args.optString("id")
			val target = hub.list().firstOrNull { it.id == id }
				?: return@register "未找到该 MCP 服务器（可用 mcp_list 查看）。"
			hub.setEnabled(id, false)
			"已停用 MCP 服务器「${target.name}」"
		}

		// ---------------- skills ----------------
		ex.register("skill_list") { _, _ ->
			if (!skillsDir.isDirectory) return@register "（没有可用技能）"
			val files = skillsDir.listFiles { f -> f.isFile && f.extension == "md" }?.sortedBy { it.name } ?: emptyList()
			if (files.isEmpty()) return@register "（没有可用技能）"
			files.joinToString("\n") { f ->
				val name = f.nameWithoutExtension
				val desc = runCatching {
					f.useLines { seq ->
						seq.take(30).firstOrNull { it.startsWith("description:") }
							?.removePrefix("description:")?.trim()?.trim('"') ?: ""
					}
				}.getOrDefault("")
				"$name｜$name｜user" + if (desc.isNotEmpty()) "｜$desc" else ""
			}
		}
	}
}
