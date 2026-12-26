package io.github.m0use001.planability

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 工具链版本守卫（2026-12-08 新增）。
 *
 * 背景：Phase 5（桌面 Compose Desktop 重写）的前置之一是主仓 Kotlin ≥ 2.2.20——
 * Compose Multiplatform 1.13.0（2026-12-01 转正）的 POM 钉 kotlin-stdlib 2.2.20，
 * 桌面模块的 KGP 必须与主仓/shared 的 KGP 同版本，否则 shared 产物与桌面侧二进制对不齐。
 *
 * 这个守卫存在的理由是「升级 Kotlin 不是改一行就完事」：KGP / compose 编译器插件 / KSP
 * 三者版本必须互相咬合，历史上最容易出的事是有人只升其中一个、或把插件版本写死，
 * 结果构建期报「plugin is already on the classpath」/「compose 编译器版本与 Kotlin 不符」，
 * 排查成本高。这里把四条会红的断言钉死：
 *
 *  ① kotlin 版本 ≥ 2.2.20（Phase 5 的硬前置）
 *  ② KSP 版本号的前半段 == kotlin 版本（KSP 2.x 仍沿用 KGP 版本前缀的约定）
 *  ③ compose / multiplatform / ksp 三个插件都必须走 version.ref，不许写死版本
 *  ④ 根 build.gradle.kts 必须以 alias(...compose) / alias(...multiplatform) apply false 引入插件
 *     —— 这两个 alias 是把 KGP 版本抬到「构建脚本类路径最高版本」的唯一手段：
 *     AGP 9.3.0 内置的 Kotlin 版本钉死在 2.2.10（AGP 自己的 POM），只有靠类路径冲突解析
 *     （AGP 带 2.2.10 vs alias 带 2.2.20 → 取 2.2.20）才能让 app 也用上新版 KGP。
 *     少了 ④，①②③ 全绿但 app 仍用 2.2.10 编译，属静默漂移。
 */
class ToolchainVersionGuardTest {

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile && File(dir, "gradle/libs.versions.toml").isFile) {
                return dir
            }
            dir = dir.parentFile
        }
        throw AssertionError(
            "找不到仓库根（工作目录 ${System.getProperty("user.dir")}，向上找不到 settings.gradle.kts）"
        )
    }

    private fun repoFile(rel: String): File = File(repoRoot(), rel)

    private fun versionsToml(): String =
        repoFile("gradle/libs.versions.toml").readText(Charsets.UTF_8)

    /** 取 [versions] 段里的标量版本，例如 kotlin = "2.2.20" → 2.2.20 */
    private fun versionOf(key: String): String {
        val m = Regex("""(?m)^${Regex.escape(key)}\s*=\s*"([^"]+)"""")
            .find(versionsToml())
        return m?.groupValues?.get(1)
            ?: throw AssertionError("libs.versions.toml 里没有 $key = \"...\"")
    }

    private fun versionTriple(v: String): List<Int> =
        v.split(".").map { part -> part.substringBefore("-").toIntOrNull() ?: 0 }

    /** 逐段比版本号：a ≥ b 返回 true（段数不足按 0 补） */
    private fun versionAtLeast(actual: List<Int>, required: List<Int>): Boolean {
        for (i in required.indices) {
            val a = actual.getOrElse(i) { 0 }
            val b = required[i]
            if (a != b) return a > b
        }
        return true
    }

    @Test
    fun `kotlin 版本不低于 Phase 5 桌面重写的前置 2_2_20`() {
        val v = versionOf("kotlin")
        assertTrue(
            "Kotlin 版本 $v 低于 Phase 5（Compose Multiplatform 1.13.0）要求的 2.2.20",
            versionAtLeast(versionTriple(v), listOf(2, 2, 20))
        )
    }

    @Test
    fun `KSP 版本与 KGP 严格对齐`() {
        val kotlin = versionOf("kotlin")
        val ksp = versionOf("ksp")
        assertTrue(
            "KSP 版本 $ksp 的前半段不是 Kotlin 版本 $kotlin —— KSP 2.x 的版本号必须以 KGP 版本开头",
            ksp.startsWith("$kotlin-")
        )
    }

    @Test
    fun `kotlin 相关插件都走 version_ref 不写死版本`() {
        val toml = versionsToml()
        // compose / multiplatform 插件直接吃 KGP 版本号；
        // KSP 插件吃自己的 ksp 版本号（它已在另一条断言里与 KGP 前缀对齐）。
        mapOf(
            "org.jetbrains.kotlin.plugin.compose" to "kotlin",
            "org.jetbrains.kotlin.multiplatform" to "kotlin",
            "com.google.devtools.ksp" to "ksp"
        ).forEach { (id, ref) ->
            val line = toml.lines().firstOrNull { it.contains("id = \"$id\"") }
                ?: throw AssertionError("libs.versions.toml 的 [plugins] 里找不到 $id")
            assertTrue(
                "$id 没走 version.ref = \"$ref\"：插件版本会与 KGP 版本脱钩，" +
                    "compose 编译器插件会报版本不符",
                line.contains("""version.ref = "$ref"""")
            )
        }
    }

    @Test
    fun `根构建脚本用 alias 引入 compose 与 multiplatform 插件`() {
        val root = repoFile("build.gradle.kts").readText(Charsets.UTF_8)
        listOf(
            "alias(libs.plugins.kotlin.compose) apply false",
            "alias(libs.plugins.kotlin.multiplatform) apply false"
        ).forEach { expected ->
            assertTrue(
                "根 build.gradle.kts 缺少 `$expected` —— 它是让 AGP 内置 Kotlin 也用上新版 KGP 的唯一手段",
                root.contains(expected)
            )
        }
    }
}
