package io.github.m0use001.planability.desktop.core.uia

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue
import org.json.JSONArray
import org.json.JSONObject

/**
 * 真 UIA 侧车 e2e（env 门控 PLANABILITY_UIA_E2E=1，先例 KB/BROWSER）：
 * launch 记事本 → 按 **NativeWindowHandle** 差分定位我的窗口（同 pid 同标题也不混——
 * Win11 记事本单实例会把新窗口挂进已有进程，pid/标题差分都被上一轮泄漏坑过，句柄才是稳身份）
 * → snapshot 找编辑区 → setvalue 中文探针 → 回读 → 截图 → closehwnd 关**我这条** → 复查消失。
 *
 * 清理铁律：绝不 taskkill 窗口宿主 pid（可能挂着用户自己的文档窗口）。
 */
class UiaE2eGateTest {

	private fun UiaSidecar.hwnds(): Set<Long> {
		val arr = call("list", null) as? JSONArray ?: JSONArray()
		return (0 until arr.length())
			.map { arr.getJSONObject(it) }
			.filter { it.optLong("hwnd") != 0L }
			.map { it.getLong("hwnd") }.toSet()
	}

	@Test
	fun `real uia sidecar loop on notepad`() {
		if (System.getenv("PLANABILITY_UIA_E2E") != "1") {
			println("UIA_E2E_SKIP 设 PLANABILITY_UIA_E2E=1 跑真侧车（会弹记事本，秒级自关）")
			return
		}
		val dir = Files.createTempDirectory("uia-e2e").toFile()
		val sidecar = UiaSidecar(File(dir, "uia"), commandTimeoutMs = 30_000)
		var myHwnd = 0L
		var stubPid = 0
		try {
			val base = sidecar.hwnds()

			val launched = sidecar.call("launch", JSONObject().put("target", "notepad.exe")) as JSONObject
			stubPid = launched.getInt("pid")
			assertTrue(stubPid > 0)

			// 差分等我的窗口（25s；Store 转发面：宿主 pid 是别人，句柄是新的）
			var win: JSONObject? = null
			val deadline = System.currentTimeMillis() + 25_000
			while (System.currentTimeMillis() < deadline) {
				val arr = sidecar.call("list", null) as JSONArray
				for (i in 0 until arr.length()) {
					val w = arr.getJSONObject(i)
					if (w.optLong("hwnd") != 0L && w.getLong("hwnd") !in base &&
						w.optString("class").contains("Notepad", true)
					) { win = w; break }
				}
				if (win != null) break
				Thread.sleep(400)
			}
			val target = win ?: error("记事本新窗口没在 25s 内出现（按句柄差分）")
			myHwnd = target.getLong("hwnd")
			val pid = target.getInt("pid")

			val snap = sidecar.call("snapshot", JSONObject().put("hwnd", myHwnd).put("max", 200)) as JSONObject
			val nodes = snap.optJSONArray("nodes") ?: JSONArray()
			assertTrue(nodes.length() > 0, "snapshot 空树：$snap")
			var editIdx = -1
			for (i in 0 until nodes.length()) {
				val n = nodes.getJSONObject(i)
				if (n.optString("type") in listOf("Edit", "Document", "Text")) { editIdx = n.getInt("i"); break }
			}
			assertTrue(editIdx >= 0, "没找到编辑区元素：${UiaSidecar.renderSnapshot(snap).take(400)}")

			val probe = "门测" + System.nanoTime() % 1000
			val sv = sidecar.call("setvalue", JSONObject().put("index", editIdx).put("text", probe)) as JSONObject
			assertTrue(sv.optString("done").isNotEmpty(), "setvalue 无回执：$sv")
			var found = false
			val d2 = System.currentTimeMillis() + 6_000
			while (System.currentTimeMillis() < d2 && !found) {
				val s2 = sidecar.call("snapshot", JSONObject().put("hwnd", myHwnd).put("max", 300)) as JSONObject
				val arr2 = s2.optJSONArray("nodes") ?: JSONArray()
				for (i in 0 until arr2.length()) {
					if (arr2.getJSONObject(i).optString("name").contains(probe)) { found = true; break }
				}
				if (!found) {
					val l2 = sidecar.call("list", null) as JSONArray
					for (i in 0 until l2.length()) {
						val w = l2.getJSONObject(i)
						if (w.optLong("hwnd") == myHwnd && w.optString("name").contains(probe)) { found = true; break }
					}
				}
				if (!found) Thread.sleep(500)
			}
			assertTrue(found, "输入探针「$probe」未能从 UIA 树/标题回读——写入没真生效就是没生效")

			val shot = sidecar.call("shot", JSONObject().put("dir", sidecar.shotsDir()).put("hwnd", myHwnd)) as JSONObject
			val f = File(shot.optString("path"))
			assertTrue(f.exists() && f.length() > 1000, "截图文件异常：${shot.optString("path")}")

			val cl = sidecar.call("closehwnd", JSONObject().put("hwnd", myHwnd)) as JSONObject
			assertTrue(cl.optString("done") == "close", "closehwnd 失败：$cl")
			// 脏文档会弹应用自己的保存询问框（desktop_close 话术承诺的行为）——第一轮直接等消失，
			// 没消失就找询问框点「不再保存」，走完这条真实流程
			fun goneNow(): Boolean = myHwnd !in sidecar.hwnds()
			var gone = false
			val d3 = System.currentTimeMillis() + 6_000
			while (System.currentTimeMillis() < d3 && !gone) {
				gone = goneNow()
				if (!gone) Thread.sleep(400)
			}
			if (!gone) {
				// Win11 记事本的保存询问是**主窗口内嵌面板**（按钮在窗口子树，不是独立 #32770 对话框，
				// 2026-12-15 实测）——对同一 hwnd 重拍快照找「不保存」
				val ds = sidecar.call("snapshot", JSONObject().put("hwnd", myHwnd).put("max", 200)) as JSONObject
				val dn = ds.optJSONArray("nodes") ?: JSONArray()
				var btnIdx = -1
				for (i in 0 until dn.length()) {
					val n = dn.getJSONObject(i)
					val nm = n.optString("name")
					if (n.optString("type") == "Button" &&
						(nm.contains("不保存") || nm.contains("不再保存") || nm.contains("Don't", true))
					) { btnIdx = n.getInt("i"); break }
				}
				assertTrue(btnIdx >= 0, "close 没关掉窗口，也没在窗内找到不保存按钮：${UiaSidecar.renderSnapshot(ds).take(400)}")
				sidecar.call("click", JSONObject().put("index", btnIdx))
				val d5 = System.currentTimeMillis() + 10_000
				while (System.currentTimeMillis() < d5 && !gone) {
					gone = goneNow()
					if (!gone) Thread.sleep(400)
				}
			}
			assertTrue(gone, "处理完保存询问后我的窗口仍在句柄集——关窗契约是假的")
			myHwnd = 0L // 关掉了，finally 不必再动
		} finally {
			if (myHwnd != 0L) {
				// 尽力清理我这条窗口（关窗+点窗内「不保存」）。绝不动宿主 pid——里面可能挂用户文档
				runCatching { sidecar.call("closehwnd", JSONObject().put("hwnd", myHwnd)) }
				runCatching {
					Thread.sleep(900)
					if (myHwnd in sidecar.hwnds()) {
						val ds = sidecar.call("snapshot", JSONObject().put("hwnd", myHwnd).put("max", 200)) as JSONObject
						val dn = ds.optJSONArray("nodes") ?: JSONArray()
						for (j in 0 until dn.length()) {
							val n = dn.getJSONObject(j)
							val nm = n.optString("name")
							if (n.optString("type") == "Button" &&
								(nm.contains("不保存") || nm.contains("不再保存") || nm.contains("Don't", true))
							) {
								sidecar.call("click", JSONObject().put("index", n.getInt("i"))); break
							}
						}
					}
				}
			}
			runCatching { if (stubPid > 0) ProcessBuilder("taskkill", "/PID", stubPid.toString(), "/F").start().waitFor(5, java.util.concurrent.TimeUnit.SECONDS) }
			sidecar.close()
			Thread.sleep(500)
			dir.deleteRecursively()
		}
	}
}
