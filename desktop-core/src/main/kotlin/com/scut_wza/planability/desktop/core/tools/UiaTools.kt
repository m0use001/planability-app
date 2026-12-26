package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.uia.UiaSidecar
import io.github.m0use001.planability.shared.Risk
import io.github.m0use001.planability.shared.ToolDef
import io.github.m0use001.planability.shared.ToolParam
import io.github.m0use001.planability.shared.ToolRegistry
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * desktop 动作工具族（8 件，走 [UiaSidecar]）。
 *
 * 契约走 shared 的 `ToolRegistry.registerExtra` 通道——与手机端 ◆/a11y_* 的
 * 「可选设备源集」同型：平台专属控制栈不进公开 BUILTIN 清单（开源版从不含它们），
 * 但注册后 ToolCatalog/覆盖门/schema 组装全部认账，模型看得见、审计对得上。
 *
 * 风险档：只读观察类 AUTO；操作类（点/写/键/启动/关窗/截屏）一律 CONFIRM——
 * 桌面键鼠动作会真的动用户的机器，审批卡是唯一该停下来的地方。
 */
class UiaTools(private val sidecar: UiaSidecar) {

	companion object {
		val DEFS: List<ToolDef> = listOf(
			ToolDef(
				name = "desktop_windows", cnDescription = "列出当前桌面顶层窗口（名称/类/pid/位置）",
				whenToUse = "要操作某个应用前先定位窗口拿 pid；目标窗口不存在时先让用户打开它",
				params = emptyList(), risk = Risk.AUTO,
			),
			ToolDef(
				name = "desktop_snapshot", cnDescription = "抓取一个窗口的 UIA 控件树（编号+名称+类型+可用操作+矩形）",
				whenToUse = "对某窗口点击/填写前必拍一次；click/setvalue 用返回的 i= 编号寻址",
				params = listOf(
					ToolParam("hwnd", "integer", "窗口句柄（desktop_windows 的 hwnd=，同进程多窗口时唯一可靠）"),
					ToolParam("pid", "integer", "目标窗口 pid"),
					ToolParam("title", "string", "按标题模糊匹配"),
					ToolParam("max", "integer", "元素上限（缺省 300，截断会如实报）"),
				), risk = Risk.AUTO,
			),
			ToolDef(
				name = "desktop_click", cnDescription = "点击快照里的元素（Invoke/Toggle/Select/Expand 模式，坐标兜底）",
				whenToUse = "按 desktop_snapshot 的 i= 编号点按钮/菜单项；先拍再点，编号跨快照失效",
				params = listOf(ToolParam("index", "integer", "snapshot 返回的 i= 编号", required = true)),
				risk = Risk.CONFIRM,
			),
			ToolDef(
				name = "desktop_type", cnDescription = "向元素或当前焦点输入文本（UIA Value 优先，unicode 键入兜底，含中文）",
				whenToUse = "填输入框；给 index 会先聚焦该元素",
				params = listOf(
					ToolParam("text", "string", "要输入的文本", required = true),
					ToolParam("index", "integer", "snapshot 的元素编号（省略=打给当前焦点）"),
				), risk = Risk.CONFIRM,
			),
			ToolDef(
				name = "desktop_key", cnDescription = "发送组合键（ctrl+s、alt+tab、enter、f5 这类）",
				whenToUse = "没有可点元素或需要全局快捷键时；文本输入用 desktop_type 不用这个",
				params = listOf(ToolParam("combo", "string", "组合键，如 ctrl+shift+esc", required = true)),
				risk = Risk.CONFIRM,
			),
			ToolDef(
				name = "desktop_screenshot", cnDescription = "截取窗口（PrintWindow 优先，屏幕区域兜底）存 PNG 返回路径",
				whenToUse = "UIA 树看不清布局（自绘界面）、或要把证据留给用户核对时",
				params = listOf(
					ToolParam("hwnd", "integer", "窗口句柄（唯一可靠，推荐）"),
					ToolParam("pid", "integer", "目标窗口 pid"),
					ToolParam("title", "string", "按标题匹配"),
					ToolParam("full", "boolean", "true=整个虚拟屏幕（不含具体窗口时）"),
				), risk = Risk.CONFIRM,
			),
			ToolDef(
				name = "desktop_launch", cnDescription = "启动一个程序（返回 pid；随后可 snapshot 操作它）",
				whenToUse = "用户要求打开某个应用时；能走文件/URL 的场景别用它",
				params = listOf(ToolParam("target", "string", "可执行文件路径或系统命令名（notepad.exe）", required = true)),
				risk = Risk.CONFIRM,
			),
			ToolDef(
				name = "desktop_close", cnDescription = "优雅关闭一个窗口（WindowPattern.Close，不给强杀）",
				whenToUse = "自动化收尾或用户要求关窗时；未保存内容会被应用自己的确认框拦下。" +
					"单实例应用（记事本类）一个 pid 挂多条窗口——优先给 hwnd 精确关，别用 pid 赌",
				params = listOf(
					ToolParam("hwnd", "integer", "窗口句柄（最精确）"),
					ToolParam("pid", "integer", "目标窗口 pid"),
					ToolParam("title", "string", "按标题匹配"),
				), risk = Risk.CONFIRM,
			),
		)
		private val contractAdded = AtomicBoolean(false)

		/** 幂等注入契约（与手机端 DeviceFeaturesInstaller 同型：启动早期一次）。 */
		fun ensureContract() {
			if (contractAdded.compareAndSet(false, true)) {
				ToolRegistry.registerExtra(DEFS, domains = mapOf("desktop" to DEFS.map { it.name }))
			}
		}

		/** automation_actions 的能力目录文案（单一来源，别在引擎里另抄一份）。 */
		val ACTION_CATALOG: String = DEFS.joinToString("；") { "${it.name}（${it.cnDescription.substringBefore('（')}）" }
	}

	fun registerAll(ex: ToolExecutor) {
		ensureContract()
		val shotDir = java.io.File(sidecar.shotsDir())

		ex.register("desktop_windows") { _, _ ->
			runCatching { UiaSidecar.renderWindows(sidecar.call("list", null) as? JSONArray ?: JSONArray()) }
				.fold({ "顶层窗口：\n$it".ifBlank { "(一个都没列到)" } },
					{ "[FAIL] [UIA_UNAVAILABLE] ${it.message}——侧车不可用，别反复重试；告知用户重启应用即可自愈" })
		}

		ex.register("desktop_snapshot") { args, _ ->
			val req = JSONObject()
			if (args.has("hwnd")) req.put("hwnd", args.optLong("hwnd"))
			if (args.has("pid")) req.put("pid", args.optInt("pid"))
			if (args.has("title")) req.put("title", args.optString("title"))
			if (args.has("max")) req.put("max", args.optInt("max", 300).coerceIn(1, 800))
			if (!req.has("pid") && !req.has("title") && !req.has("hwnd")) return@register "[FAIL] 要给 hwnd/pid/title 之一（先 desktop_windows 定位）"
			runCatching { sidecar.call("snapshot", req) as? JSONObject ?: JSONObject() }
				.fold({ UiaSidecar.renderSnapshot(it) },
					{ "[FAIL] [UIA_UNAVAILABLE] ${it.message}" })
		}

		ex.register("desktop_click") { args, _ ->
			if (!args.has("index")) return@register "[FAIL] 缺 index（先 desktop_snapshot）"
			runCatching { sidecar.call("click", JSONObject().put("index", args.optInt("index"))) }
				.fold({ o ->
					val d = o as? JSONObject
					d?.optString("error")?.takeIf { it.isNotEmpty() }?.let {
						return@fold "[FAIL] 点击失败：$it（NO_HITBOX=元素没有可见矩形，换父级或先展开）"
					}
					val done = d?.optString("done") ?: "?"
					if (done == "coordclick") "已按坐标点击（兜底路径，焦点可能被窗口拦截——用 desktop_snapshot/desktop_screenshot 核对结果）"
					else "已点击（$done 模式）——页面/窗口状态可能已变，下一步先重拍快照"
				},
				{ "[FAIL] [UIA_UNAVAILABLE] ${it.message}" })
		}

		ex.register("desktop_type") { args, _ ->
			val text = args.optString("text")
			if (text.isEmpty()) return@register "[FAIL] text 为空"
			val req = JSONObject().put("text", text)
			if (args.has("index")) req.put("index", args.optInt("index"))
			runCatching { sidecar.call(if (args.has("index")) "setvalue" else "type", req) }
				.fold({ "已输入 ${text.length} 个字符（${(it as? JSONObject)?.optString("done") ?: "ok"}）——结果要回读核对，别把发送成功当写入成功" },
					{ "[FAIL] [UIA_UNAVAILABLE] ${it.message}" })
		}

		ex.register("desktop_key") { args, _ ->
			val combo = args.optString("combo").trim()
			if (combo.isEmpty()) return@register "[FAIL] combo 为空（形如 ctrl+s）"
			runCatching { sidecar.call("key", JSONObject().put("combo", combo)) }
				.fold({ "已发送组合键 $combo（发送≠生效，需要证据时 desktop_screenshot 核对）" },
					{ "[FAIL] [UIA_UNAVAILABLE] ${it.message}" })
		}

		ex.register("desktop_screenshot") { args, _ ->
			val req = JSONObject().put("dir", shotDir.absolutePath)
			if (args.has("hwnd")) req.put("hwnd", args.optLong("hwnd"))
			if (args.has("pid")) req.put("pid", args.optInt("pid"))
			if (args.has("title")) req.put("title", args.optString("title"))
			if (args.optBoolean("full")) req.put("full", true)
			if (!req.has("pid") && !req.has("title") && !req.has("full")) req.put("full", true)
			runCatching { sidecar.call("shot", req) as? JSONObject ?: JSONObject() }
				.fold({ o ->
					if (o.optString("error").isNotEmpty()) "[FAIL] 截图失败：${o.optString("error")}"
					else "截图：${o.optString("path")}（通道 ${o.optString("via")}）"
				},
				{ "[FAIL] [UIA_UNAVAILABLE] ${it.message}" })
		}

		ex.register("desktop_launch") { args, _ ->
			val target = args.optString("target").trim()
			if (target.isEmpty()) return@register "[FAIL] target 为空"
			if (target.any { it in "\"'|&<>`\n\r" }) {
				// 保守面：拒绝 shell 元字符，启动目标不该携带管道/重定向
				return@register "[FAIL] target 含 shell 元字符（\" ' | & > < 反引号 换行），拒绝——只接受纯路径/命令名"
			}
			runCatching { sidecar.call("launch", JSONObject().put("target", target)) as? JSONObject ?: JSONObject() }
				.fold({ "已启动 pid=${it.optInt("pid")}。注意：Store 应用（记事本等）会转发拉起，**窗口宿主可能是另一个 pid**——" +
						"以 desktop_windows 的实际窗口为准定位（按标题/类名，别死认这个 pid）" },
					{ "[FAIL] [UIA_UNAVAILABLE] ${it.message}" })
		}

		ex.register("desktop_close") { args, _ ->
			if (args.has("hwnd")) {
				return@register runCatching { sidecar.call("closehwnd", JSONObject().put("hwnd", args.optLong("hwnd"))) as? JSONObject ?: JSONObject() }
					.fold({ o ->
						when (o.optString("error")) {
							"NO_WINDOW" -> "[FAIL] 没找到该句柄的窗口（可能已关）"
							"NO_WINDOW_PATTERN" -> "[FAIL] 该窗口不支持优雅关闭（无 WindowPattern），告诉用户手动关"
							else -> "已请求关闭窗口"
						}
					}, { "[FAIL] [UIA_UNAVAILABLE] ${it.message}" })
			}
			val req = JSONObject()
			if (args.has("pid")) req.put("pid", args.optInt("pid"))
			if (args.has("title")) req.put("title", args.optString("title"))
			if (!req.has("pid") && !req.has("title")) return@register "[FAIL] 要给 hwnd/pid/title 之一"
			runCatching { sidecar.call("close", req) as? JSONObject ?: JSONObject() }
				.fold({ o ->
					when (o.optString("error")) {
						"NO_WINDOW" -> "[FAIL] 没找到该窗口（可能已关）"
						"NO_WINDOW_PATTERN" -> "[FAIL] 该窗口不支持优雅关闭（无 WindowPattern），告诉用户手动关"
						else -> "已请求关闭窗口"
					}
				},
				{ "[FAIL] [UIA_UNAVAILABLE] ${it.message}" })
		}
	}
}
