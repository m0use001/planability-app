package io.github.m0use001.planability.desktop.core.mcp

import org.json.JSONObject

/**
 * kernel 的 stdio JSON-RPC 服务端核心（Kotlin 版，移植 `desktop/src/main/ai/mcp-kernel.ts` +
 * `mcp-server.ts` 的协议面）。
 *
 * ## 三条必须守住的实现事实
 * 1. **stdout 是协议**：任何诊断必须走 stderr——stdout 上一行杂字就会破坏 JSON-RPC 分帧，
 *    客户端挂住且没有可用报错。这是 stdio MCP 服务端最常见的死法。
 * 2. **路径一律 confine 到 workspace**：`confine()` 用规范化 + 相对路径判定，`..` 逃逸返回 null。
 * 3. **写类工具不默认广告**：`allowWrites=false` 时 `tools/list` 里根本没有它们——
 *    让调用方「看不见」而不是「调了失败」。
 *
 * 本类只做协议与工具目录，不含 IO 语义（那是宿主注入的方法）。
 */
class KernelServer(
	private val workspace: String,
	private val allowWrites: Boolean = false,
	/** 工具实现：收到 (工具名, 参数) 返回文本；缺省 = 未接入，调用会明确报错。 */
	private val handler: (suspend (String, JSONObject) -> String)? = null,
) {
	companion object {
		val TOOL_NAMES = listOf(
			"planability_workflow_list",
			"planability_workflow_validate",
			"planability_workflow_run",
			"planability_workflow_replay",
			"planability_memory_search",
			"planability_memory_history",
			"planability_memory_add",
			"planability_memory_forget",
			"planability_team_assemble",
			"planability_handoff_write",
			"planability_handoff_list",
			"planability_handoff_read",
		)

		/** 写类工具（allowWrites=false 时不广告）。 */
		val WRITE_TOOLS = setOf(
			"planability_workflow_run",
			"planability_memory_add",
			"planability_memory_forget",
			"planability_handoff_write",
		)

		/**
		 * 把候选路径 conf 到 workspace 内；逃逸返回 null。
		 *
		 * 用「规范化后相对路径是否以 .. 开头」判定（与 Electron `confine` 同法）：
		 * - 不做任何字符串前缀比较（前缀比较会被 `workspaceX` 这类同前缀目录绕过）；
		 * - Windows 跨盘符时 `relativize` 抛异常 / 返回绝对路径 → 判逃逸。
		 */
		fun confine(workspace: String, candidate: String): String? {
			val root = java.io.File(workspace).canonicalFile
			// 绝对路径候选必须直接用——`File(root, "C:\\x")` 会拼出 root\C:\x 这种非法路径
			// （Windows 上直接抛 IOException，等于把「越界」误报成「实现崩了」）。
			val cand = java.io.File(candidate.ifBlank { "." })
			val abs = if (cand.isAbsolute) cand.canonicalFile else java.io.File(root, candidate).canonicalFile
			val rootPath = root.toPath()
			val absPath = abs.toPath()
			// 用 Path.startsWith 做路径段级比较（不是字符串前缀：workspaceX 这类兄弟目录必须判越界）
			return if (absPath.startsWith(rootPath)) absPath.toString() else null
		}
	}

	/** 当前可广告的工具（写类受 allowWrites 约束）。 */
	fun tools(): List<ToolSpec> = TOOL_NAMES
		.filter { allowWrites || it !in WRITE_TOOLS }
		.map { name -> ToolSpec(name, describe(name), name in WRITE_TOOLS, schemaOf(name)) }

	data class ToolSpec(val name: String, val description: String, val write: Boolean, val inputSchema: JSONObject)

	/** 处理一条 JSON-RPC 请求，返回响应 JSON（null = 通知，无响应）。 */
	suspend fun handle(request: JSONObject): JSONObject? {
		val id = request.opt("id")
		val method = request.optString("method")
		val params = request.optJSONObject("params") ?: JSONObject()

		// 通知（无 id）不回包
		if (id == null || id == JSONObject.NULL) {
			return null
		}

		return when (method) {
			"initialize" -> ok(
				id,
				JSONObject()
					.put("protocolVersion", params.optString("protocolVersion", "2025-06-18"))
					.put("capabilities", JSONObject().put("tools", JSONObject()))
					.put("serverInfo", JSONObject().put("name", "planability-kernel").put("version", "0.1.0")),
			)
			"tools/list" -> ok(
				id,
				JSONObject().put(
					"tools",
					org.json.JSONArray().also { arr ->
						tools().forEach { t ->
							arr.put(
								JSONObject()
									.put("name", t.name)
									.put("description", t.description)
									.put("inputSchema", t.inputSchema),
							)
						}
					},
				),
			)
			"tools/call" -> {
				val name = params.optString("name")
				val args = params.optJSONObject("arguments") ?: JSONObject()
				// 未广告的写工具即便被直接点名也不执行（不是靠 UI 不显示）
				if (name in WRITE_TOOLS && !allowWrites) {
					err(id, -32601, "工具 $name 未启用（服务端以只读模式运行，需 --allow-writes）")
				} else if (name !in TOOL_NAMES) {
					err(id, -32601, "未知工具：$name")
				} else {
					val h = handler
					val text = if (h == null) "[FAIL] kernel 未接入工具实现（$name）" else h(name, args)
					ok(
						id,
						JSONObject().put(
							"content",
							org.json.JSONArray().put(JSONObject().put("type", "text").put("text", text)),
						).put("isError", text.startsWith("[FAIL]")),
					)
				}
			}
			else -> err(id, -32601, "未知方法：$method")
		}
	}

	private fun ok(id: Any, result: JSONObject): JSONObject =
		JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)

	private fun err(id: Any, code: Int, message: String): JSONObject =
		JSONObject().put("jsonrpc", "2.0").put("id", id)
			.put("error", JSONObject().put("code", code).put("message", message))

	private fun describe(name: String): String = when (name) {
		"planability_workflow_list" -> "列出工作流及其步骤"
		"planability_workflow_validate" -> "校验工作流定义（只读，不执行）"
		"planability_workflow_run" -> "运行工作流（写：会产生执行记录）"
		"planability_workflow_replay" -> "回放某次运行记录"
		"planability_memory_search" -> "检索记忆库"
		"planability_memory_history" -> "查看一条记忆的修改历史"
		"planability_memory_add" -> "写入/更新记忆（写）"
		"planability_memory_forget" -> "遗忘一条记忆（写）"
		"planability_team_assemble" -> "按任务组装团队角色建议"
		"planability_handoff_write" -> "写交接文档（写）"
		"planability_handoff_list" -> "列出交接文档"
		"planability_handoff_read" -> "读一份交接文档"
		else -> name
	}

	private fun schemaOf(name: String): JSONObject {
		val obj = JSONObject().put("type", "object").put("properties", JSONObject())
		return when (name) {
			"planability_memory_search" -> obj.put(
				"properties",
				JSONObject().put("query", JSONObject().put("type", "string"))
					.put("limit", JSONObject().put("type", "number")),
			).put("required", org.json.JSONArray().put("query"))
			"planability_handoff_read", "planability_memory_history" -> obj.put(
				"properties",
				JSONObject().put("name", JSONObject().put("type", "string")),
			).put("required", org.json.JSONArray().put("name"))
			else -> obj
		}
	}
}
