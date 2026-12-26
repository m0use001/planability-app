package io.github.m0use001.planability.desktop.core.mcp

import io.github.m0use001.planability.desktop.core.model.SsrfGuard
import java.net.URI

/**
 * MCP 服务地址校验（Kotlin 版，移植 `desktop/src/main/ai/mcp.ts` 的 `assertMcpUrl`）。
 *
 * ## 为什么**不**复用 [SsrfGuard]
 * 两者威胁模型不同（Electron 版注释里已论证，这里保持同一判断）：
 * - `web_fetch` 的 URL 来自**模型** → 必须 https-only + 禁回环，否则被诱导的模型能读用户内网
 *   并把内容回传；
 * - MCP 地址来自**用户**在设置里填的，服务器列表是 store 旁边的普通文件、**不进 dump**
 *   （导入文件无法植入），而**绝大多数 MCP 部署就是本机服务**——照搬守卫会拒掉
 *   `http://127.0.0.1:3000/mcp`，纯属破坏。
 *
 * 所以只保留零代价的两条：
 * 1. **scheme 白名单**（`new URL` 会乐呵呵接受 `file:` / `javascript:`）；
 * 2. **远程主机必须 https**（否则工具参数与结果明文过网）；回环/内网保留 http（流量不出本机）。
 * 回环/内网本身仍由用户决定。
 */
object McpUrlGuard {

	fun requireValid(raw: String): URI {
		val text = raw.trim()
		if (text.isEmpty()) throw IllegalArgumentException("MCP 地址为空")
		val uri = try {
			URI(text)
		} catch (e: Exception) {
			// 明确说「地址本身不合法」，而不是让调用方误以为服务器挂了
			throw IllegalArgumentException("MCP 地址不是合法 URL：" + text.take(80))
		}
		val scheme = uri.scheme?.lowercase()
		if (scheme != "https" && scheme != "http") {
			throw IllegalArgumentException("MCP 只支持 http / https 地址（收到 ${uri.scheme}）")
		}
		if (scheme == "http" && !SsrfGuard.isPrivateHost(uri.host)) {
			throw IllegalArgumentException(
				"MCP 远程地址必须用 https（${uri.host} 是公网主机，http 会明文传输工具调用与结果）"
			)
		}
		return uri
	}
}
