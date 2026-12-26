package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.desktop.core.store.JsonStore
import org.json.JSONObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * 第十批门（会红）：
 * 1. **开关热生效**：关掉域/插件后该域工具立刻不可用（不必重启）；
 * 2. **system 域不可关**（关掉连 now 都没了）；
 * 3. **全量清单语义**：键不存在（=全开）时关一个 → 必须变成「除它之外全开」，
 *    不能变成「只剩它」（手机/Electron 都踩过的坑）；
 * 4. **phone 插件明确拒绝**（桌面端不存在，不许假装能开）；
 * 5. **持久化**：重启后 applyTo 能装回来。
 */
class SettingsToolsTest {

	private fun setup(dir: java.io.File = Files.createTempDirectory("settings").toFile()): Triple<JsonStore, ToolExecutor, java.io.File> {
		val store = JsonStore(dir)
		val ex = ToolExecutor(store, ApprovalPolicy("full")).also { e ->
			CoreTools(store).registerAll(e)
			SettingsTools(store, e).registerAll(e)
			e.setApprovalHandler { ToolExecutor.Decision.ALLOW_ONCE }
		}
		return Triple(store, ex, dir)
	}

	@Test
	fun `disabling a domain takes effect immediately`(): Unit = runBlocking {
		val (_, ex, _) = setup()
		assertTrue(ex.isToolEnabled("now"))
		assertTrue(ex.isToolEnabled("memory_search"))

		val off = ex.execute("capability_toggle", JSONObject().put("domain", "memory").put("enabled", false))
		assertTrue(off.ok, off.content)

		assertFalse(ex.isToolEnabled("memory_search"), "关掉 memory 域后该工具必须不可用")
		assertTrue(ex.isToolEnabled("now"), "别的域不受影响")

		val call = ex.execute("memory_search", JSONObject().put("query", "x"))
		assertTrue(call.denied, call.content)
		assertTrue(call.content.contains("能力已关闭"), call.content)

		val on = ex.execute("capability_toggle", JSONObject().put("domain", "memory").put("enabled", true))
		assertTrue(on.ok, on.content)
		assertTrue(ex.isToolEnabled("memory_search"))
	}

	@Test
	fun `system domain cannot be disabled`(): Unit = runBlocking {
		val (_, ex, _) = setup()
		val r = ex.execute("capability_toggle", JSONObject().put("domain", "system").put("enabled", false))
		assertFalse(r.ok, r.content)
		assertTrue(r.content.contains("常开"), r.content)
		assertTrue(ex.execute("now", JSONObject()).ok)
	}

	@Test
	fun `disabling one plugin from all-on keeps the rest on`(): Unit = runBlocking {
		val (store, ex, _) = setup()
		assertTrue(store.kvGet(SettingsTools.KV_PLUGINS) == null, "初始键不存在 = 全开")

		ex.execute("plugin_toggle", JSONObject().put("plugin", "web").put("enabled", false))
		val stored = store.kvGet(SettingsTools.KV_PLUGINS)!!
		assertTrue(stored.contains("office"), "全量清单必须保留其它插件：$stored")
		assertTrue(stored.contains("ics"), "全量清单必须保留其它插件：$stored")
		assertFalse(stored.contains("web"), "被关的不能在里面：$stored")

		assertFalse(ex.isToolEnabled("web_fetch"), "web 插件关掉后其工具不可用")
		assertTrue(ex.isToolEnabled("file_export_document"), "office 插件仍开")
	}

	@Test
	fun `phone plugin is refused with reason`(): Unit = runBlocking {
		val (_, ex, _) = setup()
		val r = ex.execute("plugin_toggle", JSONObject().put("plugin", "phone").put("enabled", true))
		assertFalse(r.ok, r.content)
		assertTrue(r.content.contains("移动端专有"), r.content)

		assertFalse(ex.execute("plugin_toggle", JSONObject().put("plugin", "bogus")).ok)
		assertFalse(ex.execute("plugin_toggle", JSONObject()).ok)
		assertFalse(ex.execute("capability_toggle", JSONObject()).ok)
	}

	@Test
	fun `settings persist and reapply after restart`(): Unit = runBlocking {
		val dir = Files.createTempDirectory("settings2").toFile()
		val (_, ex, _) = setup(dir)
		ex.execute("capability_toggle", JSONObject().put("domain", "focus").put("enabled", false))
		ex.execute("plugin_toggle", JSONObject().put("plugin", "office").put("enabled", false))

		// 模拟重启：同目录新 store + 新执行器，applyTo 装回
		val store2 = JsonStore(dir)
		val ex2 = ToolExecutor(store2, ApprovalPolicy("full")).also { e ->
			CoreTools(store2).registerAll(e)
			SettingsTools(store2, e).applyTo(e)
		}
		assertFalse(ex2.isToolEnabled("focus_query"), "重启后 focus 域仍应是关的")
		assertFalse(ex2.isToolEnabled("file_export_document"), "重启后 office 插件仍应是关的")
		assertTrue(ex2.isToolEnabled("now"), "system 域仍开")
	}
}
