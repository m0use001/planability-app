package io.github.m0use001.planability.desktop.core.agents

import org.json.JSONObject

/**
 * 循环防护（Kotlin 版，移植 `desktop/src/main/ai/guards.ts` 的 LoopGuard + toolSignature）。
 *
 * 防三种翻车方式：
 * 1. **原地打转**：同一 (工具, 参数) 签名重复超限 → 熔断；
 * 2. **单轮失控**：一轮里工具调用数超限 → 熔断；
 * 3. **空转**：最近一个环窗口全部落在同一工具上 → 熔断。
 *
 * 签名会**规范化**（键排序 + 去空白），否则 `{"a":1,"b":2}` 与 `{ "b":2 , "a":1 }`
 * 会被当成两次「进展」，熔断永远不触发。
 */
class LoopGuard(
	private val maxRepeat: Int = 3,
	private val ringSize: Int = 8,
	private val maxCallsPerRound: Int = 12,
) {
	private val ring = ArrayDeque<String>()
	private val counts = HashMap<String, Int>()
	private var roundCalls = 0
	private var tripped = false
	private var reason = ""

	val isTripped: Boolean get() = tripped
	val tripReason: String get() = reason
	val signatures: List<String> get() = ring.toList()

	fun reset() {
		ring.clear()
		counts.clear()
		roundCalls = 0
		tripped = false
		reason = ""
	}

	/** 每轮开始清「本轮调用数」。 */
	fun beginRound() {
		roundCalls = 0
	}

	/** 记录一次工具调用；返回是否**因这次调用**熔断。 */
	fun observe(name: String, argsJson: String): Boolean {
		if (tripped) return true
		val sig = signature(name, argsJson)
		ring.addLast(sig)
		if (ring.size > ringSize) ring.removeFirst()

		val n = (counts[sig] ?: 0) + 1
		counts[sig] = n
		roundCalls++

		if (n > maxRepeat) {
			return trip("工具 $name 以完全相同的参数调用 $n 次，判定为死循环")
		}
		if (roundCalls > maxCallsPerRound) {
			return trip("单轮工具调用数超过 $maxCallsPerRound 次，判定为失控循环")
		}
		if (ring.size >= ringSize && ring.all { it.startsWith("$name::") }) {
			return trip("最近 $ringSize 次调用全部落在同一工具 $name 上，疑似空转")
		}
		return false
	}

	private fun trip(reason: String): Boolean {
		tripped = true
		this.reason = reason
		return true
	}

	companion object {
		/** 稳定签名：解析后再按键排序序列化；解析不了就退化成压缩空白的原串。 */
		fun signature(name: String, argsJson: String): String {
			val norm = try {
				val obj = JSONObject(argsJson.ifBlank { "{}" })
				val keys = obj.keySet().sorted()
				val sb = StringBuilder("{")
				keys.forEachIndexed { i, k ->
					if (i > 0) sb.append(',')
					sb.append(JSONObject.quote(k)).append(':').append(JSONObject.valueToString(obj.get(k)))
				}
				sb.append('}').toString()
			} catch (_: Exception) {
				argsJson.replace(Regex("\\s+"), " ").trim()
			}
			return "$name::$norm"
		}
	}
}
