package app.shell

import io.github.m0use001.planability.desktop.core.DesktopPaths
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption

/**
 * 实例互斥（P0 门 7）：数据目录是单写者契约（ai.db WAL + JSON store），两个壳同时运行必坏数据。
 *
 * 三层防线：
 *  1. 文件锁 —— 防止本壳双开（FileLock 随进程死亡自动释放，无残留锁文件问题）；
 *  2. 旧壳探测 —— Electron 版（Planability.exe）仍在跑时拒绝启动；
 *  3. 提示信息 —— 拒绝时说明原因，不留静默失败。
 *
 * **锁文件路径走 :desktop-core 的 DesktopPaths.instanceLockFile()**（pc-a 定的唯一来源：
 * 放应用根而非数据根，因为数据根可能被同步工具搬动）。
 */
object InstanceLock {

    sealed interface Result {
        data class Acquired(val lock: FileLock, val channel: FileChannel) : Result
        data object AlreadyRunning : Result
        data class ElectronRunning(val processName: String) : Result
        data class Failed(val reason: String) : Result
    }

    /** 数据目录（统一走 DesktopPaths，别自己拼）。 */
    val dataDir: File get() = DesktopPaths.dataDir()

    /** Electron 壳的可执行名（win-unpacked / NSIS 安装均为 Planability.exe）。 */
    private const val ELECTRON_EXE = "Planability.exe"

    fun tryAcquire(): Result = tryAcquireAt(DesktopPaths.instanceLockFile(), checkElectron = true)

    /**
     * 可注入锁文件版本（测试用；也便于多实例）。
     * [checkElectron] = false 时跳过旧壳探测，只验文件锁语义。
     */
    fun tryAcquireAt(lockFile: File, checkElectron: Boolean = false): Result {
        lockFile.parentFile?.let { if (!it.exists() && !it.mkdirs()) return Result.Failed("锁目录无法创建：${it.absolutePath}") }

        // 防线 2：旧壳在跑就拒绝（在拿锁之前查——旧壳不认这个锁，先查先提示）
        if (checkElectron) {
            electronRunning()?.let { return Result.ElectronRunning(it) }
        }

        // 防线 1：文件锁
        return try {
            val channel = FileChannel.open(
                lockFile.toPath(),
                StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE,
            )
            val lock = try {
                channel.tryLock()
            } catch (e: OverlappingFileLockException) {
                channel.close()
                return Result.AlreadyRunning
            }
            if (lock == null) {
                channel.close()
                Result.AlreadyRunning
            } else {
                Result.Acquired(lock, channel)
            }
        } catch (e: Exception) {
            Result.Failed("锁文件不可用：${e.message}")
        }
    }

    /**
     * 同名异进程判据（纯函数，门：InstanceLockGuardTest）：只把**路径不同**的同名 exe
     * 当旧 Electron。打包版自己也叫 Planability.exe（nativeDistributions.packageName），
     * 旧版按名字判定 → 打包版启动后异步探测撞见自己、exit(3)（2026-12-19 实锤）。
     * 路径拿不到按「可能是外进程」保守处理（不放宽为旧壳放行）。
     */
    fun isForeignSameName(exePath: String?, selfExePath: String?): Boolean {
        if (exePath == null || selfExePath == null) return true
        val a = runCatching { java.io.File(exePath).canonicalPath }.getOrDefault(exePath)
        val b = runCatching { java.io.File(selfExePath).canonicalPath }.getOrDefault(selfExePath)
        return !a.equals(b, ignoreCase = true)
    }

    /** 用进程表探测旧壳（同名+异路径才算；找不到/出错一律视为不在跑，别挡启动）。 */
    fun electronRunning(): String? = try {
        val self = ProcessHandle.current().info().command().orElse(null)
        val hit = ProcessHandle.allProcesses().anyMatch { p ->
            val cmd = p.info().command().orElse(null) ?: return@anyMatch false
            java.io.File(cmd).name.equals(ELECTRON_EXE, ignoreCase = true) && isForeignSameName(cmd, self)
        }
        if (hit) ELECTRON_EXE else null
    } catch (e: Exception) {
        null
    }

    /**
     * 异步探测（tasklist 要 ~300-800ms，**别挡首帧**）：锁已在手，这只是补充信息。
     */
    fun probeElectronAsync(onResult: (String?) -> Unit = {}): java.util.concurrent.CompletableFuture<String?> =
        java.util.concurrent.CompletableFuture.supplyAsync { electronRunning() }
            .thenApply { onResult(it); it }
}
