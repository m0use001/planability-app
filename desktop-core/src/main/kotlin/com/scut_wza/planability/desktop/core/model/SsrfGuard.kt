package io.github.m0use001.planability.desktop.core.model

import java.net.URI
import java.util.Locale

/**
 * SSRF 守卫（Kotlin 版，逐条移植 `desktop/src/main/ai/provider.ts` 的
 * `isPrivateHost` / `assertPublicHttps`）。
 *
 * ## 为什么按「形状」判 IPv6 而不是解析
 * Electron 版注释里记的四个绕过，都是 `new URL` 把 IPv6 字面量原样交回导致的：
 *   `http://[::1]/x`                    → hostname `[::1]`            ✅ 拦
 *   `http://[::ffff:127.0.0.1]/x`      → hostname `[::ffff:7f00:1]`   ❌ 当年放行
 *   `http://[::ffff:169.254.169.254]/x`→ hostname `[::ffff:a9fe:a9fe]` ❌ 当年放行（元数据服务）
 *   `http://foo.localhost/x`            → hostname `foo.localhost`     ❌ 当年放行（RFC 6761）
 *
 * 写一个完整解析器，代码量远超这个决策的价值、且更容易静默错；所以：
 * **含 `ffff` 的一律 fail closed**（IPv4-mapped/compatible），
 * 另拦 unique-local(fc00::/7)、link-local(fe80::/10)、`::1`、`::`。
 */
object SsrfGuard {

	/** 本机或内网 host 一律视为私有（不可作为公共外呼目标）。 */
	fun isPrivateHost(rawHost: String?): Boolean {
		var host = (rawHost ?: "").trim().lowercase(Locale.ROOT)
		if (host.startsWith("[")) host = host.substring(1)
		if (host.endsWith("]")) host = host.dropLast(1)
		if (host.isEmpty()) return true // 没有 host 不是公共 host

		if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return true

		if (host.contains(":")) {
			// IPv6 字面量
			if (host.contains("ffff")) return true           // IPv4-mapped / compatible
			if (host.startsWith("fc") || host.startsWith("fd")) return true // fc00::/7 unique-local
			if (Regex("^fe[89ab]").containsMatchIn(host)) return true        // fe80::/10 link-local
			return host == "::1" || host == "0:0:0:0:0:0:0:1" || host == "::"
		}

		// `0.` 覆盖 0.0.0.0（Windows 上表示「所有网卡」）
		return Regex("^(127\\.|10\\.|192\\.168\\.|169\\.254\\.|172\\.(1[6-9]|2\\d|3[01])\\.|0\\.)").containsMatchIn(host)
	}

	/**
	 * 请求点的 SSRF 闸：仅 https + 拒绝回环/私网 host。
	 * 抛 [IllegalArgumentException]（与 Electron 版抛 Error 同语义，调用方按失败处理）。
	 */
	fun requirePublicHttps(url: String): URI {
		val uri = try {
			URI(url)
		} catch (e: Exception) {
			throw IllegalArgumentException("Planability AI：URL 不合法（$url）：${e.message}")
		}
		if (!uri.scheme.equals("https", ignoreCase = true)) {
			throw IllegalArgumentException("Planability AI：只允许 https 端点（收到 ${uri.scheme}）")
		}
		if (isPrivateHost(uri.host)) {
			throw IllegalArgumentException("Planability AI：不允许私有/回环地址（${uri.host}）")
		}
		return uri
	}

	/**
	 * 用户配置的模型槽端点校验（第十五批 · Routability 本地网关支持）：
	 * 与 [requirePublicHttps] 相比只放宽一条——**http 明文允许回环/私网网关**
	 * （如本机 `http://127.0.0.1:8090/v1`，Routability 只绑回环）；公网仍必须 https。
	 *
	 * 为什么不破坏 SSRF 纪律：请求 URL 来自用户 config.json/env（不是模型输出），
	 * 且 ProviderClient 禁用重定向（followRedirects=false）——302 不能把请求弹去别处。
	 * web_fetch / 浏览器等模型可控 URL 的面仍走 [requirePublicHttps] 不变。
	 */
	fun requireProviderEndpoint(url: String): URI {
		val uri = try {
			URI(url)
		} catch (e: Exception) {
			throw IllegalArgumentException("Planability AI：URL 不合法（$url）：${e.message}")
		}
		val scheme = (uri.scheme ?: "").lowercase(Locale.ROOT)
		if (scheme != "https" && scheme != "http") {
			throw IllegalArgumentException("Planability AI：只允许 http/https 端点（收到 ${uri.scheme}）")
		}
		if (scheme == "http" && !isPrivateHost(uri.host)) {
			throw IllegalArgumentException("Planability AI：明文 http 只允许本机/内网网关（${uri.host}）；公网模型端点必须 https")
		}
		return uri
	}

	/**
	 * 本地推理通道的 host 白名单语义（与 `requirePublicHttps` 相反方向）：
	 * 只接受 http + 回环/私网 host——显式本地端点（llama-server 等）允许 127.0.0.1，
	 * 但**不许是公网地址**，防误配把本地通道变成绕过 [requirePublicHttps] 的明文外呼面
	 * （pc-b 日志 2026-12-09 c5a3572b LocalInference 的防误配加固，12-10 02:45 assign 的内核侧别名）。
	 * 校验失败抛 [IllegalArgumentException]，理由可读。
	 */
	fun requireLocalHttp(url: String): URI {
		val uri = try {
			URI(url)
		} catch (e: Exception) {
			throw IllegalArgumentException("本地推理通道：URL 不合法（$url）：${e.message}")
		}
		if (!uri.scheme.equals("http", ignoreCase = true)) {
			throw IllegalArgumentException("本地推理通道只接受 http://（收到 ${uri.scheme}）；公网远端模型请走远端槽（https）")
		}
		val host = (uri.host ?: "").trim().lowercase(Locale.ROOT).trimEnd('.')
		// 十进制/十六进制 IP（2130706433、0x7f000001）不在 isPrivateHost 的形状判据里——
		// 本地通道一律 fail closed 拒掉：用户手配的正常写法是点分十进制，别的写法都当误配。
		if (host.isEmpty() || host.all { it.isDigit() } || host.startsWith("0x")) {
			throw IllegalArgumentException("本地推理通道：host 写法可疑（$host）；请用点分 IP 或主机名（如 127.0.0.1）")
		}
		if (!isPrivateHost(host)) {
			throw IllegalArgumentException("本地推理通道只接受本机/私网地址（收到 $host）；公网地址是远端通道的事，别绕过 SsrfGuard")
		}
		return uri
	}
}
