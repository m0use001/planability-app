package app.shell

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 子进程管理（对标 desktop/main/syncthing.ts —— where 定位 → spawn serve --home →
 * 逐行捕获 → stop 树杀 → zip 解压自装）。
 *
 * 探针实证的坑，全收在这里，业务层不用再想：
 *  - 控制台程序中文输出是 GBK（`where.exe` 实测乱码）→ 默认按 GBK 解码；
 *  - 杀进程必须带 `/T`（树杀），否则 Syncthing 派生的子进程残留并占端口；
 *  - `waitFor(timeout)` 返回 **true = 已退出**（曾把语义写反导致误判）。
 */
class SubprocessRunner {

    data class RunResult(val exitCode: Int, val lines: List<String>, val finished: Boolean)

    /** 跑完就收（where/locate 这类短命令）。 */
    fun runOnce(vararg cmd: String, charset: String = "GBK", timeoutSec: Long = 20): RunResult {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val lines = p.inputStream.bufferedReader(charset(charset)).readLines()
        val finished = p.waitFor(timeoutSec, TimeUnit.SECONDS)
        return RunResult(if (finished) p.exitValue() else -1, lines, finished)
    }

    /** 定位可执行文件（where.exe），返回首个路径或 null。 */
    fun locate(name: String): String? {
        val r = runOnce("where.exe", name)
        if (r.exitCode != 0) return null
        return r.lines.firstOrNull { it.isNotBlank() }?.trim()
    }

    /** 长驻子进程：起 + 逐行回调（Syncthing serve 这类）。 */
    fun spawnStreaming(
        cmd: List<String>,
        env: Map<String, String> = emptyMap(),
        charset: String = "UTF-8",
        onLine: (String) -> Unit,
    ): Process {
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        if (env.isNotEmpty()) pb.environment().putAll(env)
        val p = pb.start()
        Thread({
            try {
                p.inputStream.bufferedReader(charset(charset)).forEachLine { line ->
                    runCatching { onLine(line) }
                }
            } catch (_: Exception) { /* 进程结束 */ }
        }, "subproc-reader-${p.pid()}").apply { isDaemon = true; start() }
        return p
    }

    /** 树杀（含派生进程）。返回 true = 已确认退出。 */
    fun killTree(p: Process, timeoutSec: Long = 10): Boolean {
        runCatching {
            Runtime.getRuntime().exec(arrayOf("taskkill", "/PID", p.pid().toString(), "/T", "/F"))
                .waitFor(timeoutSec, TimeUnit.SECONDS)
        }
        return p.waitFor(timeoutSec, TimeUnit.SECONDS)
    }

    /** 解 zip（Syncthing Windows 发行版是 .zip）。防 zip slip。 */
    fun unzip(zip: File, destDir: File): File {
        destDir.mkdirs()
        java.util.zip.ZipFile(zip).use { zf ->
            zf.entries().asSequence().forEach { e ->
                val out = File(destDir, e.name).canonicalFile
                require(out.toPath().startsWith(destDir.canonicalFile.toPath())) { "zip 条目逃逸：${e.name}" }
                if (e.isDirectory) out.mkdirs() else {
                    out.parentFile?.mkdirs()
                    zf.getInputStream(e).use { input -> out.outputStream().use { input.copyTo(it) } }
                }
            }
        }
        return destDir
    }

    private fun charset(name: String): java.nio.charset.Charset =
        if (name.equals("UTF-8", true)) Charsets.UTF_8 else java.nio.charset.Charset.forName("GBK")
}
