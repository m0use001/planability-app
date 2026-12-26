package io.github.m0use001.planability.desktop.core.uia

import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/**
 * desktop 动作型的宿主（2026-12-15 #5 拍板：pwsh UIA 主层 + SendInput/PrintWindow 兜底）。
 *
 * 形态：常驻 `powershell -File uia-sidecar.ps1` 子进程，JSON-lines 协议（一行一请求/响应）。
 * 零包体（UIAutomationClient 是 .NET Framework 系统自带，探针实测可见真窗口树）、
 * 语义定位（控件名/类型/pattern），坐标点击与 unicode 输入只是兜底。
 *
 * 生命周期纪律：懒起（第一次调用才 spawn）；进程死/EOF → 下次调用自动重启（快照 index 会失效，
 * 侧车回 NO_INDEX 话术引导重拍）；[close] 杀侧车（它 Start-Process 出来的目标应用不受影响，
 * 关窗走 desktop_close 的 WindowPattern.Close）。脚本源在 resources/uia-sidecar.ps1，
 * 释放到 dataDir/uia/ 并加 BOM（PS 5.1 对无 BOM UTF-8 的解析坑）。
 */
class UiaSidecar(
	private val dataDir: File,
	private val commandTimeoutMs: Long = 25_000,
) {
	companion object {
		const val RESOURCE = "uia-sidecar.ps1"

		/** 请求构形（单行；org.json 保证字符串值里的换行/引号全转义）。 */
		fun frameRequest(id: Long, cmd: String, args: JSONObject?): String =
			JSONObject()
				.put("id", id).put("cmd", cmd)
				.apply { if (args != null) put("args", args) }
				.toString()
				.replace("\n", "")

		/** 响应行解析：id/ok/data/err；坏行 null（调用方跳过继续读）。 */
		fun parseResponse(line: String): Triple<Long, JSONObject, String?>? = runCatching {
			val o = JSONObject(line)
			Triple(o.getLong("id"), o, if (o.has("err")) o.getString("err") else null)
		}.getOrNull()

		fun scriptText(): String =
			UiaSidecar::class.java.classLoader.getResourceAsStream(RESOURCE)
				?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
				?: error("uia-sidecar.ps1 不在 classpath（resources 未进包？）")

		/** list 渲染：给模型的窗口表（hwnd=可靠寻址身份，同 pid 多窗口也能区分）。 */
		fun renderWindows(arr: JSONArray): String = buildString {
			for (i in 0 until arr.length()) {
				val o = arr.getJSONObject(i)
				val name = o.optString("name").ifBlank { "(无名)" }
				appendLine("- ${name.take(80)} | class=${o.optString("class")} pid=${o.optInt("pid")} hwnd=${o.optLong("hwnd")} rect=${o.optJSONArray("rect")}")
			}
		}.trimEnd()

		/** snapshot 渲染：i/name/type/pat 行，truncated 如实报。 */
		fun renderSnapshot(data: JSONObject): String {
			if (data.optString("error") == "NO_WINDOW") return "NO_WINDOW：目标窗口不存在（先 desktop_windows 确认 pid/标题）"
			val nodes = data.optJSONArray("nodes") ?: JSONArray()
			val sb = StringBuilder()
			sb.appendLine("窗口「${data.optString("window")}」共 ${nodes.length()} 个元素（click/setvalue 用 i= 编号）")
			for (i in 0 until nodes.length()) {
				val n = nodes.getJSONObject(i)
				val pat = n.optJSONObject("pat")
				val pats = if (pat == null || pat.isEmpty) "-" else pat.keys().asSequence().joinToString("+")
				sb.appendLine("- i=${n.optInt("i")} ${n.optString("type")} 「${n.optString("name").take(60).replace('\n', ' ')}」 pat=$pats rect=${n.optJSONArray("rect")}")
			}
			if (data.optBoolean("truncated")) sb.appendLine("…（达到上限被截断：加大 max 或缩小目标重拍）")
			return sb.toString().trimEnd()
		}
	}

	private val pending = ConcurrentHashMap<Long, CompletableFuture<JSONObject>>()
	@Volatile private var proc: Process? = null
	@Volatile private var dead = true
	private var idGen = 0L

	private fun scriptFile(): File = File(dataDir, RESOURCE)

	private fun ensure() {
		val p = proc
		if (!dead && p != null && p.isAlive) return
		killQuiet()
		val f = scriptFile()
		f.parentFile?.mkdirs()
		// PS 5.1 对无 BOM UTF-8 脚本的解析有坑——统一写 BOM + CRLF
		f.writeText("﻿" + scriptText().replace("\n", "\r\n"), Charsets.UTF_8)
		val ps = System.getenv("SystemRoot")?.plus("\\System32\\WindowsPowerShell\\v1.0\\powershell.exe")
			?: "powershell.exe"
		proc = ProcessBuilder(ps, "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", f.absolutePath)
			.redirectError(ProcessBuilder.Redirect.DISCARD)
			.start()
		dead = false
		Thread { readerLoop(proc!!) }.apply { isDaemon = true; name = "uia-sidecar-reader" }.start()
		// 预热握手：脚本里 Add-Type（UIA + GDI）首包要几秒
		runCatching { callRaw("ping", null, 30_000) }
			.onFailure { dead = true; error("UIA 侧车启动失败：${it.message}") }
	}

	private fun readerLoop(p: Process) {
		runCatching {
			p.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
				val t = parseResponse(line) ?: return@forEachLine
				pending.remove(t.first)?.complete(t.second)
			}
		}
		dead = true
		pending.values.forEach { runCatching { it.completeExceptionally(RuntimeException("侧车已退出")) } }
		pending.clear()
	}

	private fun callRaw(cmd: String, args: JSONObject?, timeoutMs: Long): JSONObject {
		val id = synchronized(this) { ++idGen }
		val fut = CompletableFuture<JSONObject>()
		pending[id] = fut
		try {
			val w = proc?.outputStream ?: error("侧车未启动")
			w.write((frameRequest(id, cmd, args) + "\n").toByteArray(Charsets.UTF_8))
			w.flush()
			val resp = fut.get(timeoutMs, TimeUnit.MILLISECONDS)
			if (!resp.optBoolean("ok", false)) {
				val err = resp.optString("err").ifBlank { "侧车失败但没给原因" }
				error(err)
			}
			return resp
		} finally {
			pending.remove(id)
		}
	}

	/** 执行一条命令，返回 data 字段（对象/数组/标量原样）。超时与侧车错误以异常抛给工具层。 */
	@Synchronized
	fun call(cmd: String, args: JSONObject?): Any? {
		ensure()
		return callRaw(cmd, args, commandTimeoutMs).opt("data")
	}

	/** 截图输出目录（工具层与 e2e 共用）。 */
	fun shotsDir(): String = File(dataDir, "shots").absolutePath

	@Synchronized
	fun close() = killQuiet()

	private fun killQuiet() {
		val p = proc
		proc = null
		dead = true
		pending.values.forEach { runCatching { it.completeExceptionally(RuntimeException("侧车关闭")) } }
		pending.clear()
		if (p != null && p.isAlive) {
			runCatching { callRaw("exit", null, 3_000) }
			if (!p.waitFor(3, TimeUnit.SECONDS)) runCatching { p.destroyForcibly() }
		}
	}
}
