package io.github.m0use001.planability.desktop.core.browser

import io.github.m0use001.planability.desktop.core.tools.WebTools
import java.io.File
import org.json.JSONObject

/**
 * browser×6 的执行底座（无头 CDP 驱系统 Edge，2026-12-15 用户拍板「就这样做」）。
 *
 * 选型依据（对照表在重写计划 §14/§15）：
 * - JCEF 内嵌 Chromium → +150~250MB，直接爆 P0「app-image ≤170MB」预算，弃；
 * - WebView2 COM / JavaFX WebKit → JVM 侧胶水脏 / 引擎太老 SPA 大量坏，弃；
 * - **CDP 驱动系统 Edge（--headless=new + --remote-debugging-port=0）** → 包体增量≈0、
 *   真 Chromium 引擎、协议即 Playwright 底下那层；本机实跑探针通过（DevToolsActivePort 握手、
 *   page target 在列，Edg/159）。登录态边界如实记：独立 profile 不带日常浏览器 Cookie。
 *
 * 本文件是**纯函数层**：握手解析、命令构形、JS 注入片段、URL 闸门——全部单测可红。
 * 有状态的部分（进程 + WebSocket）在 [BrowserEngine]。
 */
object Cdp {

	/** DevToolsActivePort 文件：第一行端口、第二行 browser ws 路径。坏形状返回 null（调用方超时重来）。 */
	fun parseDevToolsActivePort(text: String): Pair<Int, String>? {
		val lines = text.split('\n').map { it.trim() }
		if (lines.size < 2) return null
		val port = lines[0].toIntOrNull() ?: return null
		if (port !in 1..65535) return null
		if (!lines[1].startsWith("/devtools/browser/")) return null
		return port to lines[1]
	}

	/** 启动参数。port=0 让 Edge 自选端口（写进 user-data-dir/DevToolsActivePort，无端口竞争）。 */
	fun launchArgs(exe: String, profileDir: File, startUrl: String? = null): List<String> = buildList {
		add(exe)
		add("--headless=new")
		add("--disable-gpu")
		add("--no-first-run")
		add("--no-default-browser-check")
		add("--disable-extensions")
		add("--remote-debugging-port=0")
		add("--user-data-dir=" + profileDir.absolutePath)
		if (startUrl != null) add(startUrl)
	}

	/** browser ws url + page id → 页面级 ws url（直连页面省 sessionId 转发；target 换了就重连）。 */
	fun pageWsUrl(browserWsUrl: String, pageId: String): String {
		val m = Regex("/devtools/browser/[^/]+$").find(browserWsUrl)
		return if (m != null) browserWsUrl.replaceRange(m.range, "/devtools/page/$pageId")
		else browserWsUrl.trimEnd('/') + "/devtools/page/$pageId"
	}

	/** /json/list 文本 → 第一个带 ws 的 type=page target id；没有返回 null（顶层是数组，用 JSONArray）。 */
	fun pickPageTarget(listJson: String): String? {
		val arr = runCatching { org.json.JSONArray(listJson) }.getOrNull() ?: return null
		for (i in 0 until arr.length()) {
			val o = arr.optJSONObject(i) ?: continue
			if (o.optString("type") == "page" && o.optString("webSocketDebuggerUrl").isNotEmpty()) {
				return o.getString("id")
			}
		}
		return null
	}

	/** CDP JSON-RPC 命令构形：id 必带（响应相关性），params/sessionId 缺省不写字段（幻影字段会扰服务端）。 */
	fun cdpRequest(id: Long, method: String, params: JSONObject? = null, sessionId: String? = null): String {
		val o = JSONObject().put("id", id).put("method", method)
		if (params != null) o.put("params", params)
		if (sessionId != null) o.put("sessionId", sessionId)
		return o.toString()
	}

	/**
	 * URL 闸门（与 web_fetch 同口径，防被注入的模型拿无头浏览器当内网跳板）：
	 * - http/https → 复用 [WebTools.SafeUrl] 的形状判定（localhost/10.x/192.168.x/0x/十进制 IP… 拒）；
	 * - data: → 放行（无主机、不发网络；测试与模型贴小页面自用），超长拒（防把整站塞进 URL 绕 extract 审计）；
	 * - 其余（file:/chrome:/javascript:…）→ 拒。
	 * 返回 null=放行；非 null=给用户/模型看的拒因。
	 */
	fun urlBlockReason(raw: String): String? {
		val url = raw.trim()
		if (url.isEmpty()) return "url 为空"
		if (url.startsWith("data:")) {
			if (url.length > 500_000) return "data: URL 超过 500KB（内容太多请改为文件/摘录方式提供）"
			return null
		}
		if (!url.startsWith("http://") && !url.startsWith("https://")) {
			return "浏览器只允许 http/https（以及小体量 data:）地址，收到的是 ${url.substringBefore(':', url)}:"
		}
		if (!WebTools.SafeUrl.isAllowed(url)) {
			return "该地址指向本机或私有网络（localhost/127.x/10.x/192.168.x 等），浏览器工具同样不允许——与 web_fetch 同口径"
		}
		return null
	}

	/**
	 * data: URL 归一（真浏览器实锤教训）：不带 charset 的 data: 内容在 Chromium 里编码未定义
	 * （中文标题回来是 GBK 形状乱码 闂ㄩ〉）。修=声明 `charset=utf-8` + 非 ASCII 字节百分号编码——
	 * 已是 %XX 的 ASCII 序列原样保留（不双编码），无中文/无缺 charset 的 URL 零改动。
	 */
	fun normalizeDataUrl(raw: String): String {
		if (!raw.startsWith("data:")) return raw
		val comma = raw.indexOf(',')
		if (comma < 0) return raw
		val meta = raw.substring(5, comma)
		val body = raw.substring(comma + 1)
		val metaFixed = if (meta.contains("charset=", ignoreCase = true)) meta else "$meta;charset=utf-8"
		val sb = StringBuilder()
		for (ch in body) {
			if (ch.code < 128) sb.append(ch)
			else for (b in ch.toString().toByteArray(Charsets.UTF_8)) sb.append('%').append(String.format("%02X", b))
		}
		return "data:$metaFixed,${sb}"
	}

	// ---------- JS 注入片段（参数全部走 JSONObject.quote，防串引号逃逸） ----------

	/** 可交互元素清单：tag / 定位选择器 / 文字 / href。limit 是 int，不经字符串。 */
	fun jsElements(limit: Int = 60): String = """
		(() => {
		  const sel = (el) => {
		    if (el.id) return '#' + el.id;
		    const path = [];
		    let n = el;
		    while (n && n.nodeType === 1 && path.length < 4) {
		      let part = n.tagName.toLowerCase();
		      const cn = (typeof n.className === 'string' ? n.className : '').trim();
		      if (cn) part += '.' + cn.split(/\s+/).slice(0, 2).join('.');
		      path.unshift(part);
		      n = n.parentElement;
		    }
		    return path.join(' > ');
		  };
		  const out = [];
		  const nodes = document.querySelectorAll('a[href],button,input,textarea,select,[role=button],[onclick],summary');
		  for (const el of nodes) {
		    if (out.length >= $limit) break;
		    const r = el.getBoundingClientRect();
		    const type = (el.getAttribute('type') || '').toLowerCase();
		    if (type === 'hidden') continue;
		    if (r.width < 2 && r.height < 2) continue;
		    out.push({
		      tag: el.tagName.toLowerCase(),
		      selector: sel(el),
		      text: String(el.innerText || el.value || el.getAttribute('aria-label') || el.placeholder || '').trim().slice(0, 40),
		      href: el.getAttribute('href') || '',
		    });
		  }
		  return JSON.stringify(out);
		})()
	""".trimIndent()

	/** 点击：选择器优先，文字精确其次、包含兜底；没命中回 NO_MATCH（工具层转可读话术）。 */
	fun jsClick(selector: String?, text: String?): String {
		val s = JSONObject.quote(selector ?: "")
		val t = JSONObject.quote(text ?: "")
		return """
			(() => {
			  const S = $s, T = $t;
			  let el = null;
			  if (S) el = document.querySelector(S);
			  if (!el && T) {
			    const cands = document.querySelectorAll('a,button,[role=button],label,input[type=submit],summary');
			    for (const c of cands) { if (String(c.innerText || c.value || '').trim() === T) { el = c; break; } }
			    if (!el) for (const c of cands) { if (String(c.innerText || c.value || '').trim().includes(T)) { el = c; break; } }
			  }
			  if (!el) return 'NO_MATCH';
			  el.scrollIntoView({ block: 'center' });
			  el.click();
			  return 'OK:' + el.tagName.toLowerCase();
			})()
		""".trimIndent()
	}

	/** 填表：native setter + input/change 派发（React/Vue 受控输入不认直接赋值）。 */
	fun jsFill(selector: String, text: String): String {
		val s = JSONObject.quote(selector)
		val v = JSONObject.quote(text)
		return """
			(() => {
			  const el = document.querySelector($s);
			  if (!el) return 'NO_SELECTOR';
			  const tag = el.tagName.toLowerCase();
			  if (tag === 'input' || tag === 'textarea') {
			    const proto = tag === 'input' ? HTMLInputElement.prototype : HTMLTextAreaElement.prototype;
			    Object.getOwnPropertyDescriptor(proto, 'value').set.call(el, $v);
			  } else if (el.isContentEditable) {
			    el.textContent = $v;
			  } else return 'NOT_EDITABLE';
			  el.dispatchEvent(new Event('input', { bubbles: true }));
			  el.dispatchEvent(new Event('change', { bubbles: true }));
			  return 'OK';
			})()
		""".trimIndent()
	}

	/** 正文提取：缺省整 body，可按 CSS 取局部；截 200K 防单轮把浏览器变下载器。 */
	fun jsExtract(selector: String?): String {
		val s = JSONObject.quote(selector ?: "")
		return """
			(() => {
			  const S = $s;
			  const el = S ? document.querySelector(S) : document.body;
			  if (!el) return 'NO_SELECTOR';
			  return String(el.innerText || '').slice(0, 200000);
			})()
		""".trimIndent()
	}

	/** 读某个元素的 value（e2e 门核对 fill 真生效用）。 */
	fun jsValueOf(selector: String): String {
		val s = JSONObject.quote(selector)
		return """
			(() => {
			  const el = document.querySelector($s);
			  if (!el) return 'NO_SELECTOR';
			  return String(el.value !== undefined ? el.value : (el.innerText || ''));
			})()
		""".trimIndent()
	}

	const val JS_TITLE = "document.title"
	const val JS_URL = "location.href"
	const val JS_READY = "document.readyState"
	const val JS_HISTORY_LEN = "history.length"

	/** 元素清单 JSON → 模型读的文本行（带截断，超量如实报剩余数）。 */
	fun renderElements(listJson: String, maxRows: Int = 25): String {
		val arr = runCatching { org.json.JSONArray(listJson) }.getOrNull() ?: return "（元素清单解析失败）"
		if (arr.length() == 0) return "（本页没发现可交互元素）"
		val sb = StringBuilder()
		var shown = 0
		for (i in 0 until arr.length()) {
			if (shown >= maxRows) break
			val o = arr.getJSONObject(i)
			val text = o.optString("text")
			val href = o.optString("href")
			sb.appendLine("- ${o.optString("tag")} 「${if (text.isEmpty()) "(无文字)" else text}」 sel=${o.optString("selector")}" +
				if (href.isNotEmpty()) " href=${href.take(100)}" else "")
			shown++
		}
		if (arr.length() > shown) sb.appendLine("…（共 ${arr.length()} 个，只列前 $shown，可用 browser_extract 看细节）")
		return sb.toString().trimEnd()
	}
}
