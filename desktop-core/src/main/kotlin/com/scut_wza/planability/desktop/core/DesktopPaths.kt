package io.github.m0use001.planability.desktop.core

import java.io.File

/**
 * 桌面端数据根约定（**唯一来源**，壳层与内核都从这里取，不许各自拼路径）。
 *
 * 与 Electron 版完全一致（零迁移的前提）：
 * - 数据根：`%APPDATA%\planability-desktop\data\`
 * - JSON store：数据根下的 `<collection>.json` / `kv.json` / `tools_audit.jsonl`
 * - ai.db：`<数据根>\ai\ai.db`（9 表手写迁移库，由 AiDbFactory 认领后交 Room）
 *
 * 为什么集中在这里：路径拼错一次就是「读到空数据」或「写进新文件」，
 * 而这类错误在 UI 上表现为「数据没了」，极难与真正的数据损坏区分。
 */
object DesktopPaths {

	/** 兼容测试/多实例：允许显式覆盖根目录（默认取 APPDATA）。 */
	@Volatile
	var dataRootOverride: File? = null

	/** 数据根目录（不存在则创建）。 */
	fun dataDir(): File {
		val f = dataRootOverride ?: run {
			val appdata = System.getenv("APPDATA")
				?: throw IllegalStateException("缺少 APPDATA 环境变量（非 Windows 环境请设置 dataRootOverride）")
			File(appdata, "planability-desktop/data")
		}
		if (!f.exists()) f.mkdirs()
		return f
	}

	/** 应用根（Electron 侧的 `%APPDATA%\planability-desktop`，放日志/配置等）。 */
	fun appRoot(): File {
		dataRootOverride?.let { return it.parentFile ?: it }
		val appdata = System.getenv("APPDATA")
			?: throw IllegalStateException("缺少 APPDATA 环境变量")
		return File(appdata, "planability-desktop")
	}

	/** ai.db 文件（父目录会建好——better-sqlite3/Room 都不会自建目录）。 */
	fun aiDbFile(): File {
		val dir = File(dataDir(), "ai")
		if (!dir.exists()) dir.mkdirs()
		return File(dir, "ai.db")
	}

	/** MCP 服务器清单。 */
	fun mcpServersFile(): File = File(dataDir(), "mcp_servers.json")

	/** 实例互斥锁文件（放在应用根而非数据根：数据根可能被同步工具搬动）。 */
	fun instanceLockFile(): File = File(appRoot(), "instance.lock")
}
