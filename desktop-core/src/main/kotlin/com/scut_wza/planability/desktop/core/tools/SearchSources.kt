package io.github.m0use001.planability.desktop.core.tools

import java.net.URLEncoder
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * web_search 的默认搜索源（桌面 JVM 版，手机端结论的同款选型）：
 *
 * - **必应中文（cn.bing.com）为主源**——国内直连、无需配置、结果结构稳定（`li.b_algo`）；
 * - **中文兜底 360（so.com）**——手机端 2026-11-05 实测结论：bing 中文退化/跑偏时换 360；
 *   百度因 okhttp TLS 指纹被风控、ensearch 中文劣化，均已被实测否决，不引入。
 *
 * 抓的是静态 HTML（桌面没有渲染引擎），解析失败/风控时返回空列表，
 * 由 WebTools 的质量门与失败话术兜底——搜索源本身不做重试风暴。
 */
class BingSearcher(private val http: OkHttpClient) : WebTools.Searcher {

	override suspend fun search(query: String, count: Int): WebTools.Searcher.Outcome {
		val url = "https://cn.bing.com/search?q=" + URLEncoder.encode(query, "UTF-8") +
			"&count=$count&setlang=zh-CN"
		val html = get(url) ?: throw RuntimeException("bing 请求失败")
		val hits = LI_B_ALGO.findAll(html).mapNotNull { li ->
			val a = H2_A.find(li.value) ?: return@mapNotNull null
			val u = a.groupValues[1]
			// 过滤必应站内链接（聚合页/缓存页不是真结果）
			if (u.contains("bing.com") || u.contains("microsoft.com") || !u.startsWith("http")) return@mapNotNull null
			val snippet = P_FIRST.find(li.value)?.groupValues?.get(1) ?: ""
			WebTools.Searcher.Hit(
				stripTags(a.groupValues[2]),
				u,
				stripTags(snippet),
			)
		}.take(count).toList()
		return WebTools.Searcher.Outcome(hits, "bing.cn")
	}

	private fun get(url: String): String? = try {
		val resp = http.newCall(Request.Builder().url(url).header("User-Agent", UA).build()).execute()
		resp.use { if (it.isSuccessful) it.body?.string() else null }
	} catch (_: Exception) {
		null
	}

	companion object {
		private const val UA =
			"Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"

		private val LI_B_ALGO = Regex("""<li class="b_algo"[\s\S]*?</li>""")
		private val H2_A = Regex("""<a\s[^>]*href="([^"]+)"[^>]*>([\s\S]*?)</a>""")
		private val P_FIRST = Regex("""<p[^>]*>([\s\S]*?)</p>""")

		private fun stripTags(s: String): String =
			s.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
				.let { Batch14Tools.unesc(it) }
	}
}

/** 360 搜索（中文兜底；结果块 h3 a + 摘要）。 */
class SoSearcher(private val http: OkHttpClient) : WebTools.Searcher {

	override suspend fun search(query: String, count: Int): WebTools.Searcher.Outcome {
		val url = "https://www.so.com/s?q=" + URLEncoder.encode(query, "UTF-8") + "&pn=1"
		val html = try {
			val resp = http.newCall(Request.Builder().url(url).header("User-Agent", UA).build()).execute()
			resp.use { if (it.isSuccessful) it.body?.string() else null }
		} catch (_: Exception) {
			null
		} ?: throw RuntimeException("360 请求失败")
		val hits = Regex("""<h3[^>]*>\s*<a\s[^>]*href="([^"]+)"[^>]*>([\s\S]*?)</a>""").findAll(html)
			.mapNotNull { m ->
				val u = m.groupValues[1]
				if (!u.startsWith("http") || u.contains("so.com")) return@mapNotNull null
				WebTools.Searcher.Hit(stripTags(m.groupValues[2]), u, "")
			}
			.take(count)
			.toList()
		return WebTools.Searcher.Outcome(hits, "360")
	}

	companion object {
		private const val UA =
			"Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"

		private fun stripTags(s: String): String =
			s.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
				.let { Batch14Tools.unesc(it) }
	}
}