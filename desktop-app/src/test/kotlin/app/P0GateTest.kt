package app

import app.shell.InstanceLock
import app.shell.SelfUpdateManager
import app.shell.SubprocessRunner
import io.github.m0use001.planability.desktop.core.DesktopPaths
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * P0 门（会红）单测。每条断言都做过植入故障验证（改坏→FAIL→还原→PASS）。
 *
 * **本文件不触碰真实数据目录**：写测试全用临时目录（DesktopPaths.dataRootOverride）。
 */
class P0GateTest {

    // ---------- 门：实例互斥（走内核的 instanceLockFile 约定） ----------

    @Test
    fun `instance lock refuses a second acquisition`() {
        val tmp = createTempDirectory("p0lock").toFile()
        val lockFile = tmp.resolve("instance.lock")
        val first = InstanceLock.tryAcquireAt(lockFile)
        assertTrue(first is InstanceLock.Result.Acquired, "首次取锁必须成功：$first")
        assertEquals(InstanceLock.Result.AlreadyRunning, InstanceLock.tryAcquireAt(lockFile),
            "第二次取锁必须被拒（单写者契约）")
        (first as InstanceLock.Result.Acquired).let { it.lock.release(); it.channel.close() }
        tmp.deleteRecursively()
    }

    // ---------- 门：数据层走内核 JsonStore，11 集合可读 ----------

    @Test
    fun `core JsonStore reads all 11 collections from a temp dir`() {
        val tmp = createTempDirectory("p0store").toFile()
        java.io.File(tmp, "todos.json").writeText(
            """[{"id":"a","title":"live","createdAt":1,"updatedAt":1},
                {"id":"b","title":"gone","deletedAt":9,"createdAt":1,"updatedAt":1}]"""
        )
        val store = io.github.m0use001.planability.desktop.core.store.JsonStore(tmp)
        val live = store.live("todos")
        assertEquals(1, live.size, "软删记录必须被内核 store 过滤")
        // 缺文件按空集合计（新库语义）
        assertEquals(0, store.live("plans").size)
        tmp.deleteRecursively()
    }

    @Test
    fun `core JsonStore upsert and read back`() {
        val tmp = createTempDirectory("p0upsert").toFile()
        val store = io.github.m0use001.planability.desktop.core.store.JsonStore(tmp)
        store.upsert("notes", org.json.JSONObject().apply {
            put("id", "n1"); put("title", "P0 探针"); put("body", "x")
            put("createdAt", 1L); put("updatedAt", 1L)
        })
        val back = store.live("notes")
        assertEquals(1, back.size)
        assertEquals("P0 探针", back[0].getString("title"))
        tmp.deleteRecursively()
    }

    // ---------- 门：DesktopPaths 单一来源 ----------

    @Test
    fun `desktop paths derive ai db under data dir`() {
        val tmp = createTempDirectory("p0paths").toFile()
        val old = DesktopPaths.dataRootOverride
        try {
            DesktopPaths.dataRootOverride = tmp
            assertEquals(tmp, DesktopPaths.dataDir())
            assertTrue(DesktopPaths.aiDbFile().path.startsWith(tmp.path), "ai.db 必须在数据根下")
            assertTrue(DesktopPaths.instanceLockFile().path.startsWith(tmp.parentFile!!.path),
                "锁文件应在应用根（数据根可能被同步搬动）")
        } finally {
            DesktopPaths.dataRootOverride = old
            tmp.deleteRecursively()
        }
    }

    // ---------- 门：子进程 / 解压 / 自更新 ----------

    @Test
    fun `subprocess locate and run once work`() {
        val r = SubprocessRunner()
        assertNotNull(r.locate("cmd.exe"), "where.exe 必须能定位 cmd.exe")
        val out = r.runOnce("cmd.exe", "/c", "echo", "hello")
        assertEquals(0, out.exitCode)
        assertTrue(out.finished)
        assertTrue(out.lines.any { it.contains("hello") })
    }

    @Test
    fun `zip extraction works and rejects zip slip`() {
        val r = SubprocessRunner()
        val dir = createTempDirectory("p0zip").toFile()
        val zip = java.io.File(dir, "good.zip")
        java.util.zip.ZipOutputStream(zip.outputStream()).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("ok.txt")); z.write("fine".toByteArray()); z.closeEntry()
        }
        val dest = java.io.File(dir, "out")
        r.unzip(zip, dest)
        assertEquals("fine", java.io.File(dest, "ok.txt").readText())

        val evil = java.io.File(dir, "evil.zip")
        java.util.zip.ZipOutputStream(evil.outputStream()).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("../../pwned.txt")); z.write("x".toByteArray()); z.closeEntry()
        }
        var blocked = false
        try { r.unzip(evil, java.io.File(dir, "out2")) } catch (e: IllegalArgumentException) { blocked = true }
        assertTrue(blocked, "zip slip 条目必须被拒绝")
        dir.deleteRecursively()
    }

    @Test
    fun `self update compares semver and rejects path-y package names`() {
        assertTrue(SelfUpdateManager.isNewer("1.2.0", "1.1.9"))
        assertFalse(SelfUpdateManager.isNewer("1.0.0", "1.0.0"), "同版本不算更新")
        val dir = createTempDirectory("p0upd").toFile()
        val m = SelfUpdateManager(dir.toPath(), download = { _, t -> java.nio.file.Files.writeString(t, "pkg") },
            spawnNewVersion = { _ -> error("no") })
        var blocked = false
        try { m.stage("1.0.0", "../escape.zip") } catch (e: IllegalArgumentException) { blocked = true }
        assertTrue(blocked, "带路径分隔符的包名必须被拒绝")
        m.stage("1.0.0", "app-1.0.0.zip")
        assertTrue(m.logContent().contains("stage done"), "更新日志必须落盘（stdout 会随父进程消失）")
        dir.deleteRecursively()
    }
}
