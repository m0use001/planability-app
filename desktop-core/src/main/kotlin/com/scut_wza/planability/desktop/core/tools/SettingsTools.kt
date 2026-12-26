package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONObject

/**
 * 第十批（手机对齐）：能力开关键 `plugin_toggle` `capability_toggle`。
 *
 * 手机端语义：这两个工具改的是设置 KV（`plugin.enabled` / `tool.domains`），
 * **写的是全量清单**而不是"停用项"——Electron/手机都踩过「全开时写空串、与 null=全开
 * 语义打架导致插件被过滤」的坑（见手机 ToolExecImpls 的注释）。
 *
 * 桌面端把清单存在 JsonStore 的 kv：
 * - `plugin.enabled` → `enabledPlugins`（逗号分隔，空串 = 全关；键不存在 = 全开）
 * - `tool.domains`   → `enabledDomains`
 *
 * 改完**立即**同步到 [ToolExecutor]（热生效），不需要重启。
 * system 域不可关闭（关掉连 now 都没了）；phone 插件在桌面端不存在，明确报错。
 */
class SettingsTools(private val store: JsonStore, private val executor: ToolExecutor) {

	companion object {
		const val KV_PLUGINS = "plugin.enabled"
		const val KV_DOMAINS = "tool.domains"

		/** 手机上可切换的插件（桌面端目前只有前三个有实现；phone 是移动端专有）。 */
		val KNOWN_PLUGINS = listOf("office", "web", "ics")
	}

	private fun readList(key: String): Set<String>? {
		val raw = store.kvGet(key) ?: return null // 键不存在 = 全开
		return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
	}

	private fun writeList(key: String, v: Set<String>) {
		store.kvPut(key, v.joinToString(","))
	}

	/** 启动时把持久化的开关装进执行器（壳层初始化调一次）。 */
	fun applyTo(executor: ToolExecutor) {
		executor.setEnabledPlugins(readList(KV_PLUGINS))
		executor.setEnabledDomains(readList(KV_DOMAINS))
	}

	fun registerAll(ex: ToolExecutor) {
		// ---------------- plugin_toggle ----------------
		ex.register("plugin_toggle") { args, _ ->
			val plugin = args.optString("plugin").trim().lowercase()
			if (plugin.isEmpty()) return@register "[FAIL] 缺 plugin（可选：${KNOWN_PLUGINS.joinToString("/")}）"
			if (plugin == "phone") {
				return@register "[FAIL] phone 插件是移动端专有能力，桌面端不存在（可选：${KNOWN_PLUGINS.joinToString("/")}）"
			}
			if (plugin !in KNOWN_PLUGINS) {
				return@register "[FAIL] 未知插件：$plugin（可选：${KNOWN_PLUGINS.joinToString("/")}）"
			}
			val enabled = args.optBoolean("enabled", true)
			// 全量清单：键不存在时先按「全开」展开，避免「全开→关一个」变成「只剩这一个」
			val current = readList(KV_PLUGINS) ?: KNOWN_PLUGINS.toSet()
			val next = if (enabled) current + plugin else current - plugin
			writeList(KV_PLUGINS, next)
			executor.setEnabledPlugins(next) // 热生效
			"插件 $plugin 已${if (enabled) "启用" else "停用"}（当前启用：${next.joinToString("/").ifEmpty { "无" }}）"
		}

		// ---------------- capability_toggle ----------------
		ex.register("capability_toggle") { args, _ ->
			val domain = args.optString("domain").trim().lowercase()
			val switchable = ToolCatalog.domains().keys.filter { it != "system" }
			if (domain.isEmpty()) return@register "[FAIL] 缺 domain（可切换：${switchable.joinToString("/")}）"
			if (domain == "system") {
				return@register "[FAIL] system 域常开，不可关闭（关掉连 now/data_history 都没了）"
			}
			if (domain !in switchable) {
				return@register "[FAIL] 未知域：$domain（可切换：${switchable.joinToString("/")}）"
			}
			val enabled = args.optBoolean("enabled", true)
			val current = readList(KV_DOMAINS) ?: switchable.toSet()
			val next = if (enabled) current + domain else current - domain
			writeList(KV_DOMAINS, next)
			executor.setEnabledDomains(next)
			"能力域 $domain 已${if (enabled) "开启" else "关闭"}（当前：${next.joinToString("/").ifEmpty { "无" }}）"
		}
	}
}
