package io.github.m0use001.planability.desktop.core.mcp

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * MCP 服务器清单与工具合并（Kotlin 版，移植 `desktop/src/main/ai/mcp.ts` 的 McpHub 管理面）。
 *
 * 服务器清单是 store 旁边的普通文件 `mcp_servers.json`（**不进 dump**——导入备份不能植入服务器，
 * 这是 Electron 版的既有安全属性，必须保持）。
 *
 * 工具命名：`mcp_<服务器名>_<工具名>`，非字母数字下划线一律替换；**重名跳过**（不覆盖已有工具，
 * 与 Electron `if (registry.get(name)) continue` 同语义）。
 */
class McpHub(private val dataDir: File) {

	data class ServerDef(
		val id: String,
		val name: String,
		val url: String,
		val enabled: Boolean,
		val createdAt: Long,
	)

	data class TestResult(val ok: Boolean, val toolNames: List<String> = emptyList(), val error: String? = null)

	private var defs: List<ServerDef> = emptyList()
	private var loaded = false
	private val clients = HashMap<String, McpClient>()

	private val file: File get() = File(dataDir, "mcp_servers.json")

	private fun load() {
		if (loaded) return
		defs = try {
			val arr = JSONArray(file.readText(Charsets.UTF_8))
			(0 until arr.length()).mapNotNull { i ->
				val o = arr.optJSONObject(i) ?: return@mapNotNull null
				ServerDef(
					id = o.optString("id"),
					name = o.optString("name"),
					url = o.optString("url"),
					enabled = o.optBoolean("enabled", false),
					createdAt = o.optLong("createdAt", 0),
				)
			}
		} catch (_: Exception) {
			emptyList()
		}
		loaded = true
	}

	private fun persist() {
		dataDir.mkdirs()
		val arr = JSONArray()
		defs.forEach { d ->
			arr.put(
				JSONObject()
					.put("id", d.id).put("name", d.name).put("url", d.url)
					.put("enabled", d.enabled).put("createdAt", d.createdAt)
			)
		}
		file.writeText(arr.toString(1), Charsets.UTF_8)
	}

	fun list(): List<ServerDef> {
		load()
		return defs
	}

	/** 新增服务器；**先校验再写**（被拒的地址不能留下半条记录，存的是校验过的那个串）。 */
	fun add(name: String, url: String, now: Long = System.currentTimeMillis()): ServerDef {
		load()
		val parsed = McpUrlGuard.requireValid(url)
		val def = ServerDef(
			id = "mcp_" + java.lang.Long.toString(now, 36),
			name = name.trim().ifEmpty { parsed.host ?: "mcp" },
			url = parsed.toString(),
			enabled = false,
			createdAt = now,
		)
		defs = defs + def
		persist()
		return def
	}

	fun setEnabled(id: String, enabled: Boolean): Boolean {
		load()
		val idx = defs.indexOfFirst { it.id == id }
		if (idx < 0) return false
		defs = defs.toMutableList().also { it[idx] = it[idx].copy(enabled = enabled) }
		persist()
		if (!enabled) {
			clients.remove(id)?.close()
		}
		return true
	}

	fun remove(id: String): Boolean {
		load()
		val before = defs.size
		defs = defs.filterNot { it.id == id }
		persist()
		clients.remove(id)?.close()
		return defs.size != before
	}

	/** 一次性连通性 + 工具发现探针（不留长连接）。 */
	suspend fun test(url: String): TestResult = try {
		val parsed = McpUrlGuard.requireValid(url)
		val client = McpClient(parsed)
		try {
			client.initialize()
			val tools = client.listTools()
			TestResult(ok = true, toolNames = tools.map { it.name })
		} finally {
			client.close()
		}
	} catch (e: Exception) {
		TestResult(ok = false, error = (e.message ?: e.javaClass.simpleName).take(300))
	}

	/** 连上所有 enabled 服务器，返回可注册的工具（连接失败的跳过并记录）。 */
	suspend fun connectEnabled(): Pair<List<McpTool>, List<String>> {
		load()
		val tools = mutableListOf<McpTool>()
		val failures = mutableListOf<String>()
		val seen = mutableSetOf<String>()
		for (def in defs.filter { it.enabled }) {
			try {
				// 每次连都重新校验：这个文件是手可编辑的，到达传输层的 URL 不一定是入口校验过的那个
				val parsed = McpUrlGuard.requireValid(def.url)
				val client = clients.getOrPut(def.id) { McpClient(parsed) }
				client.initialize()
				for (t in client.listTools()) {
					val name = ("mcp_" + def.name + "_" + t.name).replace(Regex("[^a-zA-Z0-9_]"), "_")
					if (!seen.add(name)) continue // 重名跳过，不覆盖
					tools += McpTool(
						name = name,
						description = "[MCP·" + def.name + "] " + t.description.ifEmpty { t.name },
						inputSchema = t.inputSchema,
						serverId = def.id,
						remoteName = t.name,
					)
				}
			} catch (e: Exception) {
				failures += def.name + "：" + (e.message ?: "连接失败")
			}
		}
		return tools to failures
	}

	/** 一个已发现的 MCP 工具（注册进 ToolExecutor 前的中介形态）。 */
	data class McpTool(
		val name: String,
		val description: String,
		val inputSchema: JSONObject,
		val serverId: String,
		val remoteName: String,
	)

	/** 调用远端工具（走已建立的客户端；没连过就先连）。 */
	suspend fun call(serverId: String, remoteName: String, arguments: JSONObject): String {
		load()
		val def = defs.firstOrNull { it.id == serverId }
			?: throw IllegalStateException("未知 MCP 服务器：$serverId")
		val client = clients.getOrPut(serverId) { McpClient(McpUrlGuard.requireValid(def.url)) }
		client.initialize()
		return client.callTool(remoteName, arguments)
	}

	fun closeAll() {
		clients.values.forEach { it.close() }
		clients.clear()
	}
}
