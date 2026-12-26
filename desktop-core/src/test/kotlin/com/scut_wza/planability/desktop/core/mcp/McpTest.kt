package io.github.m0use001.planability.desktop.core.mcp

import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * MCP 验收门（全部会红）：
 * 1. **地址闸**：scheme 白名单 + 远程 http 拒 + 本机 http 放（威胁模型与 web_fetch 不同）；
 * 2. **清单持久化**：add 先校验后写（被拒地址不留半条）、enabled 开关、remove；
 * 3. **kernel confine**：`..` 逃逸必须 null；同前缀目录（workspaceX）不能绕过；
 * 4. **kernel 协议**：tools/list 在只读模式不广告写工具；直接点名写工具也被拒；
 *    未知方法与未知工具返回 JSON-RPC error；
 * 5. **工具名归一**：MCP 工具合并名只含字母数字下划线。
 */
class McpTest {

	private fun tmpDir(): File = Files.createTempDirectory("mcp-test").toFile()

	// ---- 1. 地址闸 ----

	@Test
	fun `mcp url guard allows local http but refuses remote http`() {
		// 本机 http 必须放行（绝大多数 MCP 就是本机服务）
		assertEquals("127.0.0.1", McpUrlGuard.requireValid("http://127.0.0.1:3000/mcp").host)
		assertEquals("localhost", McpUrlGuard.requireValid("http://localhost:8080/mcp").host)
		// 远程 http 必须拒（明文过网）
		val remoteHttp = assertFailsWith<IllegalArgumentException> {
			McpUrlGuard.requireValid("http://mcp.example.com/mcp")
		}
		assertTrue(remoteHttp.message!!.contains("必须用 https"), remoteHttp.message!!)
		// 远程 https 放行
		assertEquals("mcp.example.com", McpUrlGuard.requireValid("https://mcp.example.com/mcp").host)
		// 非 http(s) scheme 必须拒（new URL 世代会接受 file:/javascript:）
		assertFailsWith<IllegalArgumentException> { McpUrlGuard.requireValid("file:///C:/secret.txt") }
		assertFailsWith<IllegalArgumentException> { McpUrlGuard.requireValid("javascript:alert(1)") }
		assertFailsWith<IllegalArgumentException> { McpUrlGuard.requireValid("not a url") }
	}

	// ---- 2. 清单 ----

	@Test
	fun `hub validates before writing and persists list`() {
		val dir = tmpDir()
		val hub = McpHub(dir)
		// 被拒地址不能留半条
		assertFailsWith<IllegalArgumentException> { hub.add("坏地址", "http://evil.example.com/mcp") }
		assertTrue(hub.list().isEmpty(), "被拒的地址不能落盘")

		val def = hub.add("本地工具", "http://127.0.0.1:3000/mcp", now = 1_700_000_000_000)
		assertEquals(1, hub.list().size)
		assertEquals(false, def.enabled, "新增默认不启用")
		assertTrue(File(dir, "mcp_servers.json").exists(), "清单必须落盘")

		// 重新打开（模拟重启）能读回
		val hub2 = McpHub(dir)
		assertEquals(1, hub2.list().size)
		assertEquals("本地工具", hub2.list()[0].name)

		assertTrue(hub2.setEnabled(def.id, true))
		assertTrue(hub2.list()[0].enabled)
		assertTrue(hub2.remove(def.id))
		assertTrue(hub2.list().isEmpty())
		assertTrue(!hub2.remove(def.id), "重复删除返回 false")
		dir.deleteRecursively()
	}

	@Test
	fun `hub is not part of dump collections`() {
		// 清单文件名必须不是 dump 集合名（否则导入备份就能植入服务器）
		val names = io.github.m0use001.planability.shared.DumpContract.COLLECTION_FIELDS.keys
		assertTrue(names.none { "mcp" in it }, "mcp_servers.json 绝不能是 dump 集合：$names")
	}

	// ---- 3. confine ----

	@Test
	fun `confine rejects escapes and prefix-lookalike dirs`() {
		val root = tmpDir()
		val ws = root.absolutePath
		// 正常子路径
		assertNotNull(KernelServer.confine(ws, "notes/a.md"))
		// `..` 逃逸
		assertNull(KernelServer.confine(ws, "../outside.txt"), ".. 必须被拒")
		assertNull(KernelServer.confine(ws, "a/../../outside.txt"), "多级 .. 必须被拒")
		// 绝对路径越界
		assertNull(KernelServer.confine(ws, File(root.parentFile, "elsewhere.txt").absolutePath))
		// 同前缀兄弟目录（workspaceX）不能算在 workspace 内
		val sibling = File(root.parentFile, root.name + "X")
		assertNull(KernelServer.confine(ws, sibling.absolutePath), "前缀相似的兄弟目录必须被拒")
		// 根自身
		assertNotNull(KernelServer.confine(ws, "."))
		root.deleteRecursively()
	}

	// ---- 4. kernel 协议 ----

	@Test
	fun `kernel does not advertise write tools in read-only mode`(): Unit = runBlocking {
		val ws = tmpDir()
		val ro = KernelServer(ws.absolutePath, allowWrites = false)
		val listed = ro.tools().map { it.name }
		assertTrue(listed.none { it in KernelServer.WRITE_TOOLS }, "只读模式不许广告写工具：$listed")
		assertTrue("planability_memory_search" in listed, "读工具必须广告")

		val rw = KernelServer(ws.absolutePath, allowWrites = true)
		val all = rw.tools().map { it.name }
		KernelServer.WRITE_TOOLS.forEach { assertTrue(it in all, "写模式必须广告 $it") }

		// 直接点名写工具：只读服务端必须拒绝（不是靠 UI 不显示）
		val resp = ro.handle(
			JSONObject().put("jsonrpc", "2.0").put("id", 7)
				.put("method", "tools/call")
				.put("params", JSONObject().put("name", "planability_memory_add").put("arguments", JSONObject())),
		)
		val err = resp!!.optJSONObject("error")
		assertNotNull(err, "只读模式点名写工具必须报错")
		assertTrue(err!!.optString("message").contains("只读模式"), err.optString("message"))
		ws.deleteRecursively()
	}

	@Test
	fun `kernel protocol answers initialize list and call`(): Unit = runBlocking {
		val ws = tmpDir()
		val kernel = KernelServer(ws.absolutePath, allowWrites = true) { name, _ -> "结果：$name" }

		val init = kernel.handle(
			JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "initialize")
				.put("params", JSONObject().put("protocolVersion", "2025-06-18")),
		)!!
		assertEquals("2.0", init.optString("jsonrpc"))
		assertEquals("planability-kernel", init.optJSONObject("result")!!.optJSONObject("serverInfo")!!.optString("name"))

		val list = kernel.handle(JSONObject().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/list"))!!
		assertTrue(list.optJSONObject("result")!!.optJSONArray("tools")!!.length() >= 12, "12 个 kernel 工具都要广告（写模式）")

		val call = kernel.handle(
			JSONObject().put("jsonrpc", "2.0").put("id", 3).put("method", "tools/call")
				.put(
					"params",
					JSONObject().put("name", "planability_handoff_list").put("arguments", JSONObject()),
				),
		)!!
		val content = call.optJSONObject("result")!!.optJSONArray("content")!!
		assertEquals("结果：planability_handoff_list", content.optJSONObject(0)!!.optString("text"))
		assertEquals(false, call.optJSONObject("result")!!.optBoolean("isError"))

		// 未知方法
		val bad = kernel.handle(JSONObject().put("jsonrpc", "2.0").put("id", 4).put("method", "no/such"))!!
		assertEquals(-32601, bad.optJSONObject("error")!!.optInt("code"))
		// 未知工具
		val badTool = kernel.handle(
			JSONObject().put("jsonrpc", "2.0").put("id", 5).put("method", "tools/call")
				.put("params", JSONObject().put("name", "no_such_tool")),
		)!!
		assertEquals(-32601, badTool.optJSONObject("error")!!.optInt("code"))

		// 通知（无 id）不回包
		assertNull(kernel.handle(JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized")))
		ws.deleteRecursively()
	}

	@Test
	fun `failure text from handler surfaces as isError`(): Unit = runBlocking {
		val ws = tmpDir()
		val kernel = KernelServer(ws.absolutePath, allowWrites = true) { _, _ -> "[FAIL] 参数不对" }
		val resp = kernel.handle(
			JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call")
				.put("params", JSONObject().put("name", "planability_memory_search")),
		)!!
		assertEquals(true, resp.optJSONObject("result")!!.optBoolean("isError"), "FAIL 前缀必须映射成 isError")
		ws.deleteRecursively()
	}
}
