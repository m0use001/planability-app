package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import io.github.m0use001.planability.shared.OfficeWriter
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId

/**
 * 第十三批（手机对齐）小件三枚：`calendar_export_ics` `memory_invalidate` `plan_category_create`。
 *
 * - **calendar_export_ics**：复用 shared 的 `OfficeWriter.buildIcs`（手机同款），把一条日程导出成
 *   exports/schedule_<id>.ics。桌面 schedules 存的是 ISO 字符串（startIso/endIso），这里解析成 epoch。
 * - **memory_invalidate**：给记忆打失效标记（invalidAt/invalidReason/replacedBy），**不删除**——
 *   与手机 valid_at/invalid_at「失效不删」同语义；memory_search 侧已过滤带 invalidAt 的条目。
 * - **plan_category_create**：建独立分类（categories 集合，kind=tag/place/folder，place 可带 parent
 *   挂到绑定地点下作为显示名）。name≤20 字（手机同款上限）。
 */
class MiscTools(
	private val store: JsonStore,
	private val exportDir: File,
) {

	companion object {
		/** ISO 字符串 → epoch milli；解析失败返回 null。 */
		fun isoToEpoch(iso: String): Long? = try {
			if (iso.isBlank()) null
			else try {
				OffsetDateTime.parse(iso).toInstant().toEpochMilli()
			} catch (e: Exception) {
				LocalDateTime.parse(iso).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
			}
		} catch (e: Exception) {
			null
		}
	}

	fun registerAll(ex: ToolExecutor) {
		// ---------------- calendar_export_ics ----------------
		ex.register("calendar_export_ics") { args, ctx ->
			val id = args.optString("id").trim()
			if (id.isEmpty()) return@register "[FAIL] 缺少日程 id（先用 schedule_query 拿编号）"
			val s = store.live("schedules").firstOrNull { it.optString("id") == id }
				?: return@register "[FAIL] 日程不存在（id=$id）"
			val startIso = s.optString("startIso").trim()
			val allDay = startIso.isEmpty()
			val start = isoToEpoch(startIso)
				if (!allDay && start == null) return@register "[FAIL] 日程没有合法的 startIso，无法导出 ics"
			val endIso = s.optString("endIso").trim()
			val end = isoToEpoch(endIso) ?: (start!! + 3_600_000L)

			exportDir.mkdirs()
			val out = File(exportDir, "schedule_$id.ics")
			out.writeText(
				OfficeWriter.buildIcs(
					title = s.optString("title").ifBlank { "日程" },
					start = start ?: System.currentTimeMillis(),
					end = maxOf(end, (start ?: System.currentTimeMillis()) + 3_600_000L),
					place = s.optString("place"),
					note = s.optString("note"),
				),
				Charsets.UTF_8,
			)
			"已导出 exports/schedule_$id.ics（${s.optString("title")}），可在文件页分享给日历应用"
		}

		// ---------------- memory_invalidate ----------------
		ex.register("memory_invalidate") { args, ctx ->
			val namesRaw = args.optString("names").trim()
			if (namesRaw.isEmpty()) {
				return@register "[FAIL] names 为空：先用 memory_search 找到承载旧说法的记忆条目，把 name 或 id 传进来（逗号分隔）"
			}
			val reason = args.optString("reason").trim().ifBlank { "未写明" }
			val replacedBy = args.optString("replaced_by").trim().ifBlank { null }
			if (replacedBy != null) {
				val ok = store.live("memories").any { it.optString("name") == replacedBy || it.optString("id") == replacedBy }
				if (!ok) return@register "[FAIL] replaced_by「$replacedBy」不存在（先用 memory_add 写好新条目再作废旧条目）"
			}
			val now = System.currentTimeMillis()
			val done = mutableListOf<String>()
			val missing = mutableListOf<String>()
			for (raw in namesRaw.split(',', '，', '、')) {
				val key = raw.trim()
				if (key.isEmpty()) continue
				val m = store.live("memories").firstOrNull {
					it.optString("id") == key || it.optString("name") == key
				}
				if (m == null) { missing += key; continue }
				val snap = store.snapshot("memories")
				val merged = JSONObject(m.toString())
					.put("invalidAt", now)
					.put("invalidReason", reason)
				if (replacedBy != null) merged.put("replacedBy", replacedBy)
				store.upsert("memories", merged)
				ctx.recordCollectionUndo(store, "memory_invalidate", "memories", snap)
				done += m.optString("name")
			}
			if (done.isEmpty()) {
				return@register "[FAIL] 没有找到任何可作废的记忆：${missing.joinToString("、")}（先用 memory_search 核对 name/id）"
			}
			"已作废 ${done.size} 条记忆（标记失效，**未删除**，仍在库里可审计）：${done.joinToString("、")}" +
				"\n原因：$reason" +
				(replacedBy?.let { "\n由「$it」取代" } ?: "") +
				if (missing.isNotEmpty()) "\n未找到：${missing.joinToString("、")}" else ""
		}

		// ---------------- plan_category_create ----------------
		ex.register("plan_category_create") { args, ctx ->
			val name = args.optString("name").trim()
			if (name.isEmpty()) return@register "[FAIL] name 不能为空"
			if (name.length > 20) return@register "[FAIL] 分类名太长（≤20 字）"
			val kind = when (args.optString("kind", "tag").lowercase()) {
				"tag", "标签" -> "tag"
				"place", "地点" -> "place"
				"folder", "文件夹" -> "folder"
				else -> return@register "[FAIL] kind 要 tag/place/folder"
			}
			val parent = args.optString("parent").trim().ifBlank { null }
			if (kind == "place" && parent != null) {
				val bound = store.live("categories").firstOrNull { it.optString("kind") == "place" && it.optString("name") == parent }
					?: return@register "[FAIL] 没有叫「$parent」的绑定地点（先用 plan_category_list 查现有绑定地点；整栋新楼才不带 parent）"
			}
			if (store.live("categories").any { it.optString("name") == name && it.optString("kind") == kind }) {
				return@register "[FAIL] 已有同名 ${kind} 分类「$name」"
			}
			val snap = store.snapshot("categories")
			val obj = JSONObject().put("name", name).put("kind", kind)
			if (parent != null) obj.put("parent", parent)
			val rec = store.upsert("categories", obj)
			ctx.recordCollectionUndo(store, "plan_category_create", "categories", snap)
			"已创建${kind}分类「$name」（编号 ${rec.getString("id")}）" +
				(parent?.let { "，挂在绑定地点「$it」下作为显示名" } ?: "")
		}
	}
}
