package io.github.m0use001.planability.desktop.core.agents

import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONObject

/**
 * 勾连注入（手机端 v8 @勾连引用 直译）——用户把某个条目显式「勾」进本轮对话，
 * 该条目的内容**直接注入 system**，而不是指望模型自己去检索。
 *
 * 手机端语义（`ContextEngine.resolveLinked`）逐条对齐：
 * - kind=memory/skill → `【记忆·name】body` / `【技能·name】body`
 *   （手机端 skill 不是独立表，是 memories 的一种 `type="skill"`，见 MemoryConsolidator）
 * - kind=schedule     → `【日程·title】HH:mm-HH:mm 地点:xx`
 * - kind=todo         → `【待办·title】（高优先）`
 * - kind=note         → `【笔记·title】\n正文`（截断 1500 字并提示用 note_read 读全文）
 *
 * 三条止损（与手机端同款）：
 * 1. **查不到就跳过**——绝不编内容（勾的条目已删除时静默跳过，不塞占位文本）；
 * 2. **id 优先、name 兜底**——id 命中不了再按标题/名称找；
 * 3. **kind 白名单**——未知 kind 直接忽略（不把任意输入当注入指令）。
 */
data class LinkedRef(val kind: String, val id: String = "", val label: String = "")

/** 解析出的一条注入内容（label 供 UI 显示 chips，text 进 system）。 */
data class LinkedItem(val kind: String, val label: String, val text: String)

object LinkedResolver {

	/** 笔记正文注入上限（手机端同款 1500 字）。 */
	const val NOTE_BODY_LIMIT = 1500

	fun resolve(store: JsonStore, refs: List<LinkedRef>): List<LinkedItem> {
		if (refs.isEmpty()) return emptyList()
		val memories = store.live("memories")
		val todos = store.live("todos")
		val schedules = store.live("schedules")
		val notes = store.live("notes")
		val projects = store.live("projects")
		return refs.mapNotNull { r ->
			when (r.kind) {
				"memory", "skill" -> pick(memories, r)?.let { m ->
					// skill 是 memories 的一种 type（手机端同款），标签按实际 type 走
					val tag = if (m.optString("type") == "skill") "技能" else "记忆"
					val name = m.optString("name")
					LinkedItem(r.kind, "$tag·$name", "【$tag·$name】${m.optString("body")}")
				}
				// 项目（手机端信息页「选择项目」的桌面等价）：注入项目名与目录，供模型落位
				"project" -> pick(projects, r)?.let { p ->
					val name = p.optString("name")
					val dir = p.optString("dirPath").trim()
					LinkedItem(
						r.kind, "项目·$name",
						"【项目·$name】" + if (dir.isNotBlank()) "目录: $dir（读写文件优先在此目录内）" else "（未配置目录）"
					)
				}
				// 附件（桌面输入卡回形针选的本地文件）：只注入路径与文件名，正文由模型按需用 file_read_text 读
				"file" -> {
					val path = r.id.trim()
					val name = r.label.ifBlank { path.substringAfterLast('\\').substringAfterLast('/') }
					if (path.isBlank()) null
					else LinkedItem(r.kind, "附件·$name", "【附件·$name】路径: $path（需要内容时用 file_read_text 读取；不在工作区时请提示用户加工作区）")
				}
				"schedule" -> pick(schedules, r)?.let { s ->
					val title = s.optString("title")
					val start = hm(s.optString("startIso"))
					val end = hm(s.optString("endIso"))
					val place = s.optString("place").trim()
					val txt = buildString {
						append("【日程·$title】")
						if (start.isNotBlank() || end.isNotBlank()) append("$start-$end")
						if (place.isNotBlank()) append(" 地点:$place")
					}
					LinkedItem(r.kind, "日程·$title", txt)
				}
				"todo" -> pick(todos, r)?.let { t ->
					val title = t.optString("title")
					// 桌面端 priority 落库 1/2/3（1=高），手机端是 0=高——各自口径
					val hi = t.optInt("priority", 2) == 1
					LinkedItem(r.kind, "待办·$title", "【待办·$title】" + if (hi) "（高优先）" else "")
				}
				"note" -> pick(notes, r)?.let { n ->
					val title = n.optString("title")
					// 正文字段：Electron 库是 `body`；桌面壳此前误读写 `content`——这里 body 优先、content 兜底
					val body = n.optString("body").ifEmpty { n.optString("content") }
					val txt = "【笔记·$title】\n" + body.take(NOTE_BODY_LIMIT) +
						(if (body.length > NOTE_BODY_LIMIT) "…（已截断，全文用 note_read 分段读）" else "")
					LinkedItem(r.kind, "笔记·$title", txt)
				}
				else -> null
			}
		}
	}

	/** id 优先、name/title 兜底；都不命中 = 条目已不在库里 → 跳过。 */
	private fun pick(list: List<JSONObject>, r: LinkedRef): JSONObject? {
		if (r.id.isNotBlank()) {
			list.firstOrNull { it.optString("id") == r.id }?.let { return it }
		}
		if (r.label.isNotBlank()) {
			return list.firstOrNull {
				it.optString("title") == r.label || it.optString("name") == r.label
			}
		}
		return null
	}

	/** ISO 时间取 HH:mm（桌面端存 startIso/endIso，与 PhoneAlignedPlanTools 同口径）。 */
	private fun hm(iso: String): String =
		if (iso.length >= 16) iso.substring(11, 16) else ""
}
