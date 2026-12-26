package app.shell

import java.nio.file.Files
import java.nio.file.Path

/**
 * 自动更新机制（Electron 端本无 autoUpdater，属新能力双方从零做）。
 *
 * 语义：下载 → staging → **spawn 新进程 → 旧进程先退、不等** → 新进程由 OS 托管独立存活。
 *
 * 两条产品纪律（探针踩出来的）：
 *  1. **更新日志必须落盘**，不能只写 stdout —— 旧进程退出后 stdout 随父进程消失；
 *  2. 文件名由清单**定死**，不收运行时路径（防路径穿越）。
 *
 * 真实 HTTP 下载与包完整性/签名校验留给 P3（update4j 或自写替换策略）。
 */
class SelfUpdateManager(
    private val stagingDir: Path,
    /** 拉取更新包：(version, 目标文件) -> Unit。真实实现走 HttpClient。 */
    private val download: (String, Path) -> Unit,
    /** 拉起新版本：包路径 -> 新进程。 */
    private val spawnNewVersion: (Path) -> Process,
) {

    private val log: Path = stagingDir.resolve("update.log")

    data class Plan(val version: String, val packageFile: Path)

    /** 下载并落 staging；失败抛出，由调用方决定是否提示（更新失败不能影响主功能）。 */
    fun stage(version: String, packageName: String): Plan {
        require(packageName.none { it == '/' || it == '\\' } && ".." !in packageName) {
            "包名必须是清单定死的裸文件名：$packageName"
        }
        Files.createDirectories(stagingDir)
        val target = stagingDir.resolve(packageName).normalize()
        check(target.startsWith(stagingDir.normalize())) { "包路径逃逸 staging：$target" }
        appendLog("stage begin version=$version file=$packageName")
        download(version, target)
        check(Files.exists(target) && Files.size(target) > 0) { "下载后文件不存在或为空：$target" }
        appendLog("stage done bytes=${Files.size(target)}")
        return Plan(version, target)
    }

    /** 执行更新：拉起新进程 → **本进程应先退出**（调用方在返回后 exitProcess）。返回新进程 pid。 */
    fun launch(plan: Plan): Long {
        appendLog("launch begin version=${plan.version}")
        val child = spawnNewVersion(plan.packageFile)
        appendLog("launch spawned childPid=${child.pid()} parentExiting=true")
        return child.pid()
    }

    fun appendLog(line: String) {
        runCatching {
            Files.createDirectories(stagingDir)
            Files.writeString(
                log, "[${java.time.Instant.now()}] $line\n", Charsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND,
            )
        }
    }

    fun logContent(): String = runCatching { Files.readString(log, Charsets.UTF_8) }.getOrDefault("")

    companion object {
        /** 语义化版本比较，够用即可。返回 true = remote 更新。 */
        fun isNewer(remote: String, current: String): Boolean {
            fun parts(v: String) = v.trim().removePrefix("v").split('.').mapNotNull { it.toIntOrNull() }
            val r = parts(remote)
            val c = parts(current)
            for (i in 0 until maxOf(r.size, c.size)) {
                val a = r.getOrElse(i) { 0 }
                val b = c.getOrElse(i) { 0 }
                if (a != b) return a > b
            }
            return false
        }
    }
}
