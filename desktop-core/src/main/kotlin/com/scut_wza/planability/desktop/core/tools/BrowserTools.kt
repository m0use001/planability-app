package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.browser.BrowserEngine
import io.github.m0use001.planability.desktop.core.browser.Cdp
import io.github.m0use001.planability.shared.TextWindows
import java.io.File
import org.json.JSONObject

/**
 * browser×6 执行体（契约在 shared/ToolDefs v43 段，风险档 CONFIRM 由审批桥管）。
 *
 * 桌面形态 = 用户拍板（2026-12-15）：**无头 CDP 驱系统 Edge**，不内嵌窗口——
 * AI 要的是执行与取回，人要看页面时回截图路径。登录态如实边界：独立 profile 不带
 * 日常浏览器 Cookie，登录站场景走「请用户先访问/等扩展桥批次」，绝不让模型假装有会话。
 *
 * 失败契约：Edge 缺失/握手失败/断线 → [FAIL] + 下一步建议；NO_MATCH/NO_SELECTOR 各归各话术。
 */
class BrowserTools(private val engine: BrowserEngine) {

	fun registerAll(ex: ToolExecutor) {
		ex.register("browser_open") { args, _ ->
			val url = args.optString("url").trim()
			val block = Cdp.urlBlockReason(url)
			if (block != null) return@register "[FAIL] [BROWSER_BLOCKED] $block"
			runCatching { engine.open(url) }.fold(
				onSuccess = { s ->
					val shot = runCatching {
						val dir = File(engine.profileDirForShots()).apply { mkdirs() }
						val f = File(dir, "browser-" + System.currentTimeMillis() + ".png")
						f.writeBytes(engine.screenshotPng())
						f.absolutePath
					}.getOrNull()
					buildString {
						appendLine("已打开：${s.title}")
						appendLine("URL：${s.url}")
						appendLine("可交互元素：")
						appendLine(Cdp.renderElements(s.elementsJson))
						appendLine("正文摘录（前 1200 字）：")
						append(s.textPreview.ifBlank { "(无文字内容)" })
						if (shot != null) appendLine("\n截图：$shot")
						if (url.startsWith("data:")) appendLine("\n（data: 页面：这是本地构造的内容，不来自任何站点）")
					}.trimEnd()
				},
				onFailure = { e ->
					"[FAIL] [BROWSER_UNAVAILABLE] ${e.message}。若本机没有 Edge，可安装 Edge 或用 PLANABILITY_EDGE_PATH 指定路径；不要反复重试同一地址。"
				},
			)
		}

		ex.register("browser_click") { args, _ ->
			val selector = args.optString("selector").trim().ifEmpty { null }
			val text = args.optString("text").trim().ifEmpty { null }
			if (selector == null && text == null) return@register "[FAIL] selector 与 text 至少要给一个（先 browser_open/browser_extract 看页面元素）"
			runCatching { engine.click(selector, text) }.fold(
				onSuccess = { r ->
					when {
						r == "NO_MATCH" -> "[FAIL] [BROWSER_NO_MATCH] 页面里没有匹配的元素。用 browser_extract 重读当前页，选择器/文字取原文再来。"
						r.startsWith("OK:") -> "已点击 ${r.removePrefix("OK:")} 元素（页面可能已跳转，用 browser_extract 读结果）"
						else -> "[FAIL] 点击返回异常：$r"
					}
				},
				onFailure = { "[FAIL] [BROWSER_UNAVAILABLE] ${it.message}" },
			)
		}

		ex.register("browser_fill") { args, _ ->
			val selector = args.optString("selector").trim()
			val text = args.optString("text")
			if (selector.isEmpty()) return@register "[FAIL] 需要输入框的 CSS 选择器（browser_open 返回的元素清单里有 sel=…）"
			runCatching { engine.fill(selector, text) }.fold(
				onSuccess = { r ->
					when (r) {
						"OK" -> "已填写 $selector（受控组件已触发 input/change）"
						"NO_SELECTOR" -> "[FAIL] [BROWSER_NO_MATCH] 选择器 $selector 在当前页不存在。先 browser_extract 核对。"
						"NOT_EDITABLE" -> "[FAIL] 元素 $selector 不是输入框/可编辑区（input/textarea/contenteditable 才行）。"
						else -> "[FAIL] 填写返回异常：$r"
					}
				},
				onFailure = { "[FAIL] [BROWSER_UNAVAILABLE] ${it.message}" },
			)
		}

		ex.register("browser_extract") { args, _ ->
			val selector = args.optString("selector").trim().ifEmpty { null }
			val text = runCatching { engine.extract(selector) }.fold(
				onSuccess = { it },
				onFailure = { return@register "[FAIL] [BROWSER_UNAVAILABLE] ${it.message}" },
			)
			if (text == "NO_SELECTOR") return@register "[FAIL] [BROWSER_NO_MATCH] 选择器 $selector 不存在，先不带 selector 读整页再定位。"
			if (text.isNullOrEmpty()) return@register "[FAIL] [BROWSER_EMPTY] 当前页没有可读文字（纯画布/iframe 内页/未加载完成）。"
			val page = TextWindows.page(text, args.optInt("offset", 0), args.optInt("limit", TextWindows.DEFAULT_LIMIT))
			page.render("浏览器页：" + (runCatching { engine.titleNow() }.getOrNull() ?: "(未知)"))
		}

		ex.register("browser_back") { _, _ ->
			runCatching { engine.back() }.fold(
				onSuccess = { if (it) "已回退一页" else "[FAIL] 已在历史第一页，无法再退（这不算错误，按当前页继续即可）" },
				onFailure = { "[FAIL] [BROWSER_UNAVAILABLE] ${it.message}" },
			)
		}

		ex.register("browser_close") { _, _ ->
			engine.close()
			"浏览器会话已关闭。登录态说明：本浏览器用的是独立资料目录，不含你日常浏览器的登录状态；" +
				"需要登录的站点，请让用户直接在系统浏览器打开该站，或把页面内容以文本提供。"
		}
	}
}
