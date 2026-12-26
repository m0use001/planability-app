package io.github.m0use001.planability.desktop.core.tools

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * automation 引擎·调度半边（P4，pc-a）——补 pc-b P3 批1 刻意推给 P4 的三件：
 * `automation_run` / `automation_actions` / `automation_pin`，外加到期轮询调度器。
 *
 * ## 数据面零分叉
 * 全部建在他的 `AutomationStore`（automations.json + automation-logs/<id>.tasklog.json/.md）上，
 * 运行记录形状 = 读取面已有的 `{at, ok, runId, error}`（+summary 供回报），log 工具不改一行也能看见。
 *
 * ## 到期判据（Electron `AutomationEngine.isDue` 同语义）
 * - `enabled=false` 或 `manual=true` → 永不自动到期（manual 只能 run/应用内点）；
 * - interval：`now - lastRun >= 分钟`（**lastRun=0 的新任务到第一拍就跑**——Electron 同款，
 *   「建完立刻见结果」比「等满一个周期」更符合用户直觉）；
 * - daily：今天 HH:MM 已过 **且** lastRun < 今天的目标时刻（一天一次，跑过不再触发）。
 *
 * ## 动作半边（steps 流水线 / event 触发 / 钉桌面）——**不做，诚实拒绝**
 * 手机端这三类依赖无障碍层与系统事件（boot/unlock/app_open/启动器图标），桌面没有宿主；
 * 等 pc-b 拍板键鼠动作选型（Robot vs JNA/UIA）再扩。`automation_actions` 返回诚实空表而非缺执行体，
 * 模型据此告知用户，而不是反复试 `steps`。
 */
class AutomationEngine(
	private val store: AutomationTools.AutomationStore,
	private val ex: ToolExecutor,
) {

	companion object {
		private val FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

		/** 到没到期（纯函数，判据见类注释）。 */
		fun isDue(a: JSONObject, now: Long): Boolean {
			if (!a.optBoolean("enabled", true) || a.optBoolean("manual", false)) return false
			val iv = a.optInt("intervalMinutes", 0)
			if (iv > 0) return now - a.optLong("lastRun", 0) >= iv * 60_000L
			val h = a.optInt("dailyHour", -1)
			if (h in 0..23) {
				val zone = ZoneId.systemDefault()
				val target = LocalDate.ofInstant(Instant.ofEpochMilli(now), zone)
					.atTime(h, a.optInt("dailyMinute", 0).coerceIn(0, 59))
					.atZone(zone).toInstant().toEpochMilli()
				return now >= target && a.optLong("lastRun", 0) < target
			}
			return false
		}

		/** 到期集合（按 lastRun 升序=先落后的先补跑，与 Electron 队列顺序一致）。 */
		fun dueNow(all: List<JSONObject>, now: Long): List<JSONObject> =
			all.filter { isDue(it, now) }.sortedBy { it.optLong("lastRun", 0) }

		private fun stamp(ms: Long): String =
			FMT.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))
	}

	/**
	 * 跑一条任务并留痕：AI 回合（runner 未接入也算一次「失败运行」，**必须写日志**）
	 * → tasklog.json 行 + md 行 + 推进 lastRun。返回刚写的运行记录行。
	 */
	suspend fun fire(a: JSONObject): JSONObject {
		val started = System.currentTimeMillis()
		val answer = ex.runAutomation(a, a.optString("prompt"))
		val ok = answer != null && answer.isNotBlank()
		val row = JSONObject()
			.put("at", started)
			.put("ok", ok)
			.put("runId", "r$started")
			.put(
				"error",
				when {
					answer == null -> "执行通道未接入（壳层未装配 automationRunner）"
					answer.isBlank() -> "回合返回空答案"
					else -> ""
				},
			)
			.put("summary", answer?.take(400) ?: "")
		store.appendHistory(a.optLong("id"), row)
		store.appendMd(
			a.optLong("id"),
			"[${stamp(started)}] ${if (ok) "成功" else "失败"}\n${answer?.take(800) ?: row.optString("error")}\n",
		)
		store.touchLastRun(a.optLong("id"), started)
		return row
	}

	fun registerAll() {
		// ---------------- automation_run（立刻跑一条，回报结果） ----------------
		ex.register("automation_run") { args, _ ->
			val name = args.optString("name").trim()
			if (name.isEmpty()) return@register "[FAIL] 缺 name"
			val all = store.list()
			val matched = all.filter { it.optString("name") == name }
				.ifEmpty { all.filter { it.optString("name").contains(name, ignoreCase = true) } }
			if (matched.isEmpty()) return@register "[FAIL] 没有叫「$name」的自动化或快捷指令（automation_list 查名字）"
			if (matched.size > 1) {
				return@register "[FAIL] 「$name」匹配到 ${matched.size} 条：${matched.joinToString("、") { it.optString("name") }}——请给完整名"
			}
			val a = matched.first()
			val row = fire(a)
			if (row.optBoolean("ok")) {
				"已运行「${a.optString("name")}」：成功\n结果摘要：${row.optString("summary").take(200)}"
			} else {
				"[FAIL] 已运行「${a.optString("name")}」但失败：${row.optString("error")}"
			}
		}

		// ---------------- automation_actions ----------------
		// 2026-12-15（pc-b，#5 拍板批）：动作宿主已接入（UIA 侧车，desktop_* 八件）。
		// 这里如实回报能力目录；steps 流水线仍未开（执行编排语义等手机端对齐，别假能）。
		ex.register("automation_actions") { args, _ ->
			val q = args.optString("q").trim().lowercase()
			val catalog = UiaTools.ACTION_CATALOG
			val hit = if (q.isEmpty()) null else catalog.split("；").firstOrNull { q in it.lowercase() }
			buildString {
				appendLine("桌面动作宿主 = UIA 侧车（pwsh + 系统 UIAutomation，零包体），可用动作：")
				appendLine(catalog)
				appendLine("用法边界：动作型能力以 desktop_* 工具暴露给 AI 回合——prompt 型自动化（含定时任务）运行时即可调用这些工具操作窗口；")
				appendLine("带 steps 的确定性流水线暂未开放（create 会明确拒绝），键鼠动作走 AI 回合而不是脚本回放。")
				if (hit != null) appendLine("（「${args.optString("q")}」最接近：$hit）")
			}.trimEnd()
		}

		// ---------------- automation_pin（诚实拒绝） ----------------
		ex.register("automation_pin") { args, _ ->
			"[FAIL] 「钉到桌面」是手机启动器语义，桌面端没有图标宿主（快捷入口归壳层设计）。" +
				"要「随时点一下就跑」：建 manual 快捷指令（automation_create 传 manual=true），再 automation_run 执行。" +
				args.optString("name").takeIf { it.isNotBlank() }?.let { "（「$it」没钉成，任务本身还在）" } ?: ""
		}
	}
}

/**
 * 轻量轮询调度器（默认 30 秒一拍，进程常驻所以 delay 轮询足够，不引系统闹钟设施）。
 * 纯判据在 [AutomationEngine.dueNow]——调度正确性不依赖真实时钟就能测；这里只是循环壳。
 * 单条 fire 抛异常不杀循环（runCatching），坏任务不该拖死整个调度。
 */
class AutomationScheduler(
	private val store: AutomationTools.AutomationStore,
	private val engine: AutomationEngine,
	private val now: () -> Long = System::currentTimeMillis,
) {
	fun start(scope: CoroutineScope, pollMs: Long = 30_000) {
		scope.launch {
			while (isActive) {
				val due = runCatching { AutomationEngine.dueNow(store.list(), now()) }.getOrDefault(emptyList())
				due.forEach { a -> runCatching { engine.fire(a) } }
				delay(pollMs)
			}
		}
	}
}