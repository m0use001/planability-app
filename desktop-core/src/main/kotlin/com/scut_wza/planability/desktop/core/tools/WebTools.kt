package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.shared.TextWindows
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * 手机端 v79 语义对齐批（第六批）：`web_fetch` `web_search`。
 *
 * ## web_fetch 的三条硬约束（手机端原注释里的教训，逐条继承）
 * 1. **地址不可信**：模型给的 URL 一律先过 [SafeUrl]——禁本机/私网/保留地址，
 *    否则被诱导的模型能读用户内网并把内容回传。
 * 2. **失败要结构化**：不能只回一句「抓取失败」——模型会重复重试同一个地址。
 *    手机端分了四态：`[FETCH_INVALID_URL]` / `[FETCH_BLOCKED]` / `[FETCH_FAILED]` /
 *    `[FETCH_EMPTY]`，每态都带**替代路径**。
 * 3. **正文要分页**：网页正文动辄几万字，`take(6000)` 无续读。桌面端直接复用
 *    shared 的 `TextWindows.page`（手机与桌面**同一份** Kotlin 实现，契约不会漂）。
 *
 * ## web_search 的质量门
 * 手机端 2026-11-05 用户拍板「别拿垃圾结果硬答」：兜底链走完仍与查询零相关/退化时，
 * 结果前挂**显式警告横幅**，要求模型告知用户「搜索结果不可靠」，不许当确定性结论用。
 */
class WebTools(
	/** 搜索后端（注入以便测试）；null = 用默认必应中文源（SearchSources.kt，中文自动兜底 360）。 */
	private val searcher: Searcher? = null,
	private val http: OkHttpClient = defaultClient(),
) {
	companion object {
		fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
			.connectTimeout(15, TimeUnit.SECONDS)
			.readTimeout(30, TimeUnit.SECONDS)
			.followRedirects(true) // 网页跳转正常（与 MCP 客户端不同：那里防的是 SSRF 绕过）
			.build()
	}

	/** 搜索后端接口；返回标题/URL/摘要。 */
	interface Searcher {
		data class Hit(val title: String, val url: String, val snippet: String)
		data class Outcome(val hits: List<Hit>, val source: String)
		suspend fun search(query: String, count: Int): Outcome
	}

	/**
	 * 手机端 `SafeUrl.isAllowed` 的桌面等价（逐条照抄 `app/.../core/SafeUrl.kt`）。
	 *
	 * 手机端拦的形态比 `SsrfGuard` 更细：除常规私网段外，还拦
	 * **十进制 IP**（`2130706433`）、**十六进制 IP**（`0x7f000001`）、
	 * CGNAT 段（`100.64/10`）、以及 `host.endsWith(".local")`。
	 * 这些变形在 URL 里都能解析成回环地址——漏一个就是绕过。
	 */
	object SafeUrl {
		fun isAllowed(raw: String): Boolean {
			val s = raw.trim()
			if (s.isEmpty()) return false
			val uri = runCatching { URI(s) }.getOrNull() ?: return false
			val scheme = uri.scheme?.lowercase() ?: return false
			if (scheme != "http" && scheme != "https") return false
			val host = uri.host?.lowercase()?.trimEnd('.')?.trim('[', ']') ?: return false
			if (host.isEmpty()) return false

			if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return false
			if (host.all { it.isDigit() }) return false   // 2130706433 这类十进制 IP
			if (host.startsWith("0x")) return false

			val m = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""").find(host)
			if (m != null) {
				val a = m.groupValues[1].toInt()
				val b = m.groupValues[2].toInt()
				if (a == 0 || a == 10 || a == 127 || a >= 224) return false
				if (a == 169 && b == 254) return false
				if (a == 172 && b in 16..31) return false
				if (a == 192 && b == 168) return false
				if (a == 100 && b in 64..127) return false
				return true
			}

			if (host.contains(":")) {
				if (host == "::1" || host == "::") return false
				if (host.startsWith("fe80") || host.startsWith("fc") || host.startsWith("fd")) return false
			}
			return true
		}
	}

	fun registerAll(ex: ToolExecutor) {
		ex.register("web_fetch") { args, _ ->
			val url = args.optString("url").trim()
			if (!url.startsWith("http://") && !url.startsWith("https://")) {
				return@register "[FAIL] [FETCH_INVALID_URL] 只支持 http/https 链接；请换用 web_search 找到可访问的地址"
			}
			if (!SafeUrl.isAllowed(url)) {
				return@register "[FAIL] [FETCH_BLOCKED] 该地址指向本机或私有网络（localhost/127.x/10.x/192.168.x/169.254 等），不允许抓取。要读公开资料请给公网 http/https 地址。"
			}
			val text = fetchText(url)
				?: return@register "[FAIL] [FETCH_FAILED] 无法抓取 $url（网络不可达、被风控拦截或站点不支持抓取）。换用策略：① 改用 web_search 找该主题的其它可访问来源；② 换该站点的公开 API；③ 若用户给了原文，可直接让我基于原文工作。不要重复抓取同一地址。"
			if (text.isBlank()) {
				return@register "[FAIL] [FETCH_EMPTY] 静态抓取没取到正文（多半是登录墙/验证码，或站点拒绝应用内浏览器）。换用策略：① 先试其它公开来源；② 确实只有这一页且需要登录时，改用 browser_open 打开它并明确请用户登录。"
			}
			// 分页：手机端同一份 TextWindows（模型据此决定要不要续读）
			val page = TextWindows.page(text, args.optInt("offset", 0), args.optInt("limit", TextWindows.DEFAULT_LIMIT))
			page.render(url)
		}

		ex.register("web_search") { args, _ ->
			val q = args.optString("query").trim()
			if (q.isEmpty()) return@register "[FAIL] 搜索词为空"
			val n = args.optInt("count", 5).coerceIn(1, 8)
			// 缺省源 = 必应中文（免配置直连）；显式注入的 searcher 优先（测试/自定义）
			val s = searcher ?: BingSearcher(http)
			var outcome = try {
				s.search(q, n)
			} catch (e: Exception) {
				null
			}
			// 中文兜底：主源空/挂 → 360（手机 2026-11-05 选型结论；百度被 TLS 指纹风控、ensearch 中文劣化，均实测否决）
			val hasCjk = q.any { it.code in 0x4E00..0x9FFF }
			if (outcome?.hits.isNullOrEmpty() && hasCjk) {
				outcome = try { SoSearcher(http).search(q, n) } catch (_: Exception) { outcome }
			}
			val final = outcome
				?: return@register "[FAIL] 搜索失败：主源与兜底源都不可达（网络受限或被风控，可稍后重试）"
			if (final.hits.isEmpty()) {
				return@register "[FAIL] 搜索无结果（网络受限或被风控，可稍后重试）"
			}
			// 质量门：零相关/退化 → 挂显式警告，要求模型告知用户「不可靠」
			val degraded = !this@WebTools.isGoodEnough(final.hits, q)
			val banner = if (degraded) {
				"[搜索质量警告：结果与查询相关性差——搜索源今天可能不稳（已自动换源重试仍未改善）。" +
					"以下内容仅供参考；涉及事实的结论请明确告知用户「搜索结果不可靠」，不要据此下确定性结论]\n\n"
			} else ""
			banner + final.hits.mapIndexed { i, h ->
				"${i + 1}. ${h.title}\n${h.url}\n${h.snippet}"
			}.joinToString("\n\n")
		}
	}

	/** 抓正文（去标签 + 收敛空白）。返回 null = 抓取失败（网络/状态码）。 */
	private fun fetchText(url: String): String? {
		val request = Request.Builder().url(url).header("User-Agent", "Planability/1.0").build()
		return try {
			http.newCall(request).execute().use { response ->
				if (!response.isSuccessful) return null
				val body = response.body?.string() ?: return null
				stripHtml(body)
			}
		} catch (_: Exception) {
			null
		}
	}

	/**
	 * 极简去标签：桌面端没有渲染引擎，先把静态正文抠出来。
	 *
	 * 只做去标签 + 收敛空白，**不做 HTML 实体解码**——桌面端没有渲染引擎，
	 * 实体残留在正文里不影响阅读，而解码的转义极易写错（写错一次就是正文里一堆乱码，
	 * 且不容易被发现）。要精确正文，等接无头渲染。
	 */
	private fun stripHtml(html: String): String {
		var out = html
			.replace(Regex("<script[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), " ")
			.replace(Regex("<style[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), " ")
			.replace(Regex("<[^>]+>"), " ")
		out = out.replace(Regex("[ \\t\\x0B\\f\\r]+"), " ")
		out = out.replace(Regex("\\n{3,}"), "\n\n")
		return out.trim()
	}

	/**
	 * 搜索质量门（手机端 `WebSearch.isGoodEnough` 的桌面等价）。
	 *
	 * 判据：**至少一条结果与查询有实质词面重合**。手机端的原则是「别拿垃圾结果硬答」——
	 * 兜底链走完仍零相关，就在结果前挂警告，让模型明确告知用户不可靠，
	 * 而不是把曼恩卡车当背单词攻略继续推理。
	 */
	fun isGoodEnough(hits: List<Searcher.Hit>, query: String): Boolean {
		if (hits.isEmpty()) return false
		val terms = query.lowercase()
			.split(Regex("[\\s,，。；;、]+"))
			.filter { it.length >= 2 }
		if (terms.isEmpty()) return true
		return hits.any { h ->
			val hay = (h.title + " " + h.snippet).lowercase()
			terms.any { hay.contains(it) }
		}
	}
}
