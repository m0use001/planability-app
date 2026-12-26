package io.github.m0use001.planability.desktop.core.browser

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CompletionStage
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * 有状态层：起无头 Edge（独立 profile 在 dataDir/browser/，复用保 Cookie）、
 * 走 CDP（HTTP 握手 + 页面级 WebSocket JSON-RPC）、对 [Cdp] 纯函数层的薄编排。
 *
 * 生命周期：懒起（第一次工具调用才 spawn）；进程死/套接字断 → 下次调用自动重连，
 * 不弹错给模型当终态。[close] 杀整棵进程树（taskkill /T），profile 目录保留。
 *
 * 已知边界（如实，非缺陷）：
 * - 独立 profile 不带用户日常浏览器登录态——需要登录的站点是后续「扩展桥」批次的活；
 * - 页面 target 整个会话就一个（window.open 新 tab 不在控制面内，navigate 复用同页）。
 */
class BrowserEngine(
	private val profileDir: java.io.File,
	private val edgePathOverride: String? = null,
	private val commandTimeoutMs: Long = 30_000,
	private val navTimeoutMs: Long = 20_000,
) {

	data class Snapshot(val title: String, val url: String, val elementsJson: String, val textPreview: String)

	private val http: HttpClient = HttpClient.newBuilder()
		.connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NORMAL).build()

	@Volatile private var proc: Process? = null
	@Volatile private var ws: WebSocket? = null
	@Volatile private var dead = true
	private val pending = ConcurrentHashMap<Long, CompletableFuture<JSONObject>>()
	private var idGen = 0L
	private val textBuf = StringBuilder()

	/** Edge 可执行文件定位：显式覆盖 → PLANABILITY_EDGE_PATH → 标准安装路径。找不到返回 null。 */
	fun findEdge(): String? {
		edgePathOverride?.let { if (java.io.File(it).canExecute() || java.io.File(it).exists()) return it }
		System.getenv("PLANABILITY_EDGE_PATH")?.let { if (java.io.File(it).exists()) return it }
		val wins = listOf(
			System.getenv("PROGRAMFILES(X86)") + "/Microsoft/Edge/Application/msedge.exe",
			System.getenv("PROGRAMFILES") + "/Microsoft/Edge/Application/msedge.exe",
		)
		return wins.firstOrNull { runCatching { java.io.File(it).exists() }.getOrDefault(false) }
	}

	@Synchronized
	private fun ensure() {
		val p = proc
		if (!dead && p != null && p.isAlive && ws != null) return
		shutdownQuiet()
		val exe = findEdge() ?: error("本地未找到 Microsoft Edge（浏览器工具的系统宿主；可用 PLANABILITY_EDGE_PATH 指定 msedge.exe 路径）")
		profileDir.mkdirs()
		val portFile = java.io.File(profileDir, "DevToolsActivePort")
		portFile.delete()
		proc = ProcessBuilder(Cdp.launchArgs(exe, profileDir))
			.redirectOutput(ProcessBuilder.Redirect.DISCARD)
			.redirectError(ProcessBuilder.Redirect.DISCARD)
			.start()
		val pair = waitPort(portFile)
			?: error("Edge 无头进程 25s 内没写出 DevToolsActivePort（可能被组策略拦 --remote-debugging-port）")
		val browserWs = httpGet("http://127.0.0.1:${pair.first}/json/version").optString("webSocketDebuggerUrl")
		if (browserWs.isEmpty()) error("CDP /json/version 缺 webSocketDebuggerUrl")
		var pageId = Cdp.pickPageTarget(httpGetRaw("http://127.0.0.1:${pair.first}/json/list"))
		if (pageId == null) {
			// 无页面 target：browser 级 ws 开一个再找
			val bw = openSocket(browserWs)
			try {
				val r = commandOn(bw, "Target.createTarget", JSONObject().put("url", "about:blank"))
				val newId = r.optString("targetId").ifEmpty { error("Target.createTarget 没回 targetId") }
				pageId = newId
			} finally {
				bw.abort(); pending.values.forEach { it.completeExceptionally(RuntimeException("browser ws 切换")) }
			}
		}
		ws = openSocket(Cdp.pageWsUrl(browserWs, pageId!!))
		dead = false
		runCatching { command("Page.enable") } // 幂等；失败不挡导航
	}

	private fun waitPort(f: java.io.File): Pair<Int, String>? {
		val deadline = System.currentTimeMillis() + 25_000
		while (System.currentTimeMillis() < deadline) {
			if (f.exists()) {
				val parsed = Cdp.parseDevToolsActivePort(runCatching { f.readText() }.getOrDefault(""))
				if (parsed != null) return parsed
			}
			Thread.sleep(200)
		}
		return null
	}

	private fun httpGetRaw(url: String): String = http.send(
		HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(5)).GET().build(),
		HttpResponse.BodyHandlers.ofString(),
	).body()

	private fun httpGet(url: String): JSONObject = runCatching { JSONObject(httpGetRaw(url)) }.getOrDefault(JSONObject())

	private fun openSocket(url: String): WebSocket = http.newWebSocketBuilder()
		.connectTimeout(Duration.ofSeconds(5))
		.buildAsync(URI(url), object : WebSocket.Listener {
			override fun onOpen(webSocket: WebSocket) { webSocket.request(1) }
			override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
				synchronized(textBuf) { textBuf.append(data) }
				if (last) {
					val full = synchronized(textBuf) { val s = textBuf.toString(); textBuf.setLength(0); s }
					val o = runCatching { JSONObject(full) }.getOrNull()
					val id = o?.optLong("id", -1L) ?: -1L
					if (id >= 0L) pending.remove(id)?.complete(o)
				}
				webSocket.request(1)
				return null
			}
			override fun onError(webSocket: WebSocket, error: Throwable) { if (webSocket === ws) { dead = true }; failAll(error) }
			override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
				// 只有「当前页面 ws」断线才置 dead——ensure() 期的临时 browser ws 关闭是正常流程
				if (webSocket === ws) dead = true
				return null
			}
		}).get(10, TimeUnit.SECONDS)

	private fun failAll(e: Throwable) {
		pending.values.forEach { runCatching { it.completeExceptionally(e) } }
		pending.clear()
	}

	private fun commandOn(socket: WebSocket, method: String, params: JSONObject?): JSONObject {
		val id = synchronized(this) { ++idGen }
		val fut = CompletableFuture<JSONObject>()
		pending[id] = fut
		try {
			socket.sendText(Cdp.cdpRequest(id, method, params), true).get(commandTimeoutMs, TimeUnit.MILLISECONDS)
			val resp = fut.get(commandTimeoutMs, TimeUnit.MILLISECONDS)
			resp.optJSONObject("error")?.let { error("CDP ${method} 失败: ${it.optString("message")}") }
			return resp.optJSONObject("result") ?: JSONObject()
		} finally {
			pending.remove(id)
		}
	}

	@Synchronized
	private fun command(method: String, params: JSONObject? = null): JSONObject {
		val s = ws ?: error("浏览器未连接")
		if (dead) error("浏览器连接已断（将在下次调用自动重连）")
		return commandOn(s, method, params)
	}

	/** 求值一个 JS 表达式（returnByValue）；返回字符串化结果，异常/null 返回 null。 */
	private fun evaluate(js: String, timeoutMs: Long = commandTimeoutMs): String? {
		val r = command("Runtime.evaluate", JSONObject()
			.put("expression", js).put("returnByValue", true).put("awaitPromise", true), )
		r.optJSONObject("exceptionDetails")?.let {
			error("页面脚本执行异常: " + it.optJSONObject("exception")?.optString("value").orEmpty().ifEmpty { "语法/运行时错误" })
		}
		val v = r.optJSONObject("result")?.opt("value") ?: return null
		return v.toString()
	}

	private fun waitForReady() {
		val deadline = System.currentTimeMillis() + navTimeoutMs
		while (System.currentTimeMillis() < deadline) {
			if (evaluate(Cdp.JS_READY, 5_000) == "complete") break
			Thread.sleep(200)
		}
		Thread.sleep(250) // SPA 首帧渲染宽限
	}

	@Synchronized
	fun open(url: String): Snapshot {
		ensure()
		val nav = command("Page.navigate", JSONObject().put("url", Cdp.normalizeDataUrl(url)))
		nav.optString("errorText").takeIf { it.isNotEmpty() }?.let { error("导航失败：$it") }
		waitForReady()
		return Snapshot(
			title = evaluate(Cdp.JS_TITLE) ?: "(无标题)",
			url = evaluate(Cdp.JS_URL) ?: url,
			elementsJson = evaluate(Cdp.jsElements()) ?: "[]",
			textPreview = (evaluate(Cdp.jsExtract(null)) ?: "").take(1200),
		)
	}

	@Synchronized
	fun click(selector: String?, text: String?): String {
		ensure()
		return evaluate(Cdp.jsClick(selector, text)) ?: "NO_MATCH"
	}

	@Synchronized
	fun fill(selector: String, text: String): String {
		ensure()
		return evaluate(Cdp.jsFill(selector, text)) ?: "NO_SELECTOR"
	}

	@Synchronized
	fun extract(selector: String?): String? {
		ensure()
		return evaluate(Cdp.jsExtract(selector))
	}

	/** 历史回退一页；到头返回 false（模型读「已在第一页」）。 */
	@Synchronized
	fun back(): Boolean {
		ensure()
		val hist = command("Page.getNavigationHistory")
		val idx = hist.optInt("currentIndex", 0)
		if (idx <= 0) return false
		val entry = hist.optJSONArray("entries")?.optJSONObject(idx - 1) ?: return false
		command("Page.navigateToHistoryEntry", JSONObject().put("entryId", entry.optInt("id")))
		waitForReady()
		return true
	}

	@Synchronized
	fun screenshotPng(): ByteArray {
		ensure()
		val data = command("Page.captureScreenshot", JSONObject().put("format", "png")).optString("data")
		if (data.isEmpty()) error("captureScreenshot 空返回")
		return java.util.Base64.getDecoder().decode(data)
	}

	/** 截图存放目录（浏览器 profile 同区，App 端/用户直接打开 png 文件看）。 */
	fun profileDirForShots(): String = java.io.File(profileDir, "screenshots").absolutePath

	/** 读某个元素的 value/文本（e2e 门核对 fill 真生效；不用于常规工具面）。 */
	@Synchronized
	fun valueOf(selector: String): String? {
		ensure()
		return evaluate(Cdp.jsValueOf(selector))
	}

	/** extract 返回头用的当前标题（断线时 null，不为此起进程）。 */
	@Synchronized
	fun titleNow(): String? = if (dead) null else runCatching { evaluate(Cdp.JS_TITLE) }.getOrNull()

	@Synchronized
	fun close() {
		shutdownQuiet()
	}

	private fun shutdownQuiet() {
		runCatching { ws?.abort() }
		ws = null
		failAllQuiet()
		val p = proc
		proc = null
		dead = true
		if (p != null && p.isAlive) {
			// Edge 是多进程树，杀 root 会留孤儿占 profile 锁
			runCatching {
				ProcessBuilder("taskkill", "/PID", p.pid().toString(), "/T", "/F")
					.redirectOutput(ProcessBuilder.Redirect.DISCARD)
					.redirectError(ProcessBuilder.Redirect.DISCARD).start().waitFor(5, TimeUnit.SECONDS)
			}
			runCatching { p.destroyForcibly() }
		}
	}

	private fun failAllQuiet() {
		pending.values.forEach { runCatching { it.completeExceptionally(RuntimeException("浏览器会话关闭")) } }
		pending.clear()
	}
}
