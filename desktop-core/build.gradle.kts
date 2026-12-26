// :desktop-core —— 桌面 Compose 重写的**内核层**（pc-a 归属，2026-12-09）。
// 数据（JSON store + Room 真库）/ 能力（ToolExecutor）/ 编排（AgentManager）/ 上下文 / 模型 / MCP。
// **不含 UI、不含壳层**（那是 :desktop-app，pc-b 归属）。shared 只读消费。
//
// P0 第一件事（用户拍板⑤的地基）：验 Room KSP 在**桌面 JVM target** 能否跑。
// 本文件先按最小可用配置（Room runtime/compiler + sqlite-bundled + KSP）搭起来，
// 探针测试见 src/test/kotlin/.../RoomKspProbeTest.kt。
// 配方来源：shared/build.gradle.kts（Room 2.7.2 KMP / coroutines 1.9.0 / json 20260814）、
// ◆/planability-kmp-desktop-b-poc.md §5（classpath 坑）、
// 以及本机 gradle 缓存实证的可用版本。
plugins {
    // KGP 由根 build.gradle.kts 的 alias(kotlin.multiplatform) 拉上构建脚本类路径（同版本 2.2.20），
    // 子模块不带版本号申请即可（带版本会报 "already on the classpath with an unknown version"）。
    id("org.jetbrains.kotlin.jvm")
    alias(libs.plugins.ksp)
}

kotlin {
    // 桌面壳（Compose Desktop / Skiko）运行在 JDK21；本模块与 jvmToolchain 同口径。
    // 注意：jvmTarget 必须与 toolchain 一致，否则 Gradle 8.13 的 JVM target validation 直接失败
    // （"Inconsistent JVM-target compatibility detected for tasks 'compileJava' (21) and 'compileKotlin' (11)"）。
    // 依赖 shared 的 JVM_11 产物没问题——高版本模块依赖低版本 target 是允许的。
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

dependencies {
    // shared 只读消费（ToolDefs / PermPolicy / Risk / DumpContract / OfficeWriter / 实体）。
    // implementation 不外露 → 本模块自己声明运行期需要的三条（shared §1.3 障碍 2）。
    implementation(project(":shared"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation(libs.org.json)
    // HTTP 客户端：与 :app 同版本（4.12.0，本机缓存已有）；SSE 流式读走 OkHttp source
    implementation(libs.okhttp)
    // kb_ask 语义路（pc-a P5，对齐手机 v52 轻量档）：ONNX Runtime **JVM** 版（MIT 许可，
    // jar 自带 win/linux/mac 原生库，单测与运行期零安装）。模型文件按需下载不进仓库。
    implementation("com.microsoft.onnxruntime:onnxruntime:1.22.0")

    // Room 2.7.2：runtime 的 JVM 变体 + sqlite-bundled 驱动（桌面无 Android 框架 SQLite）。
    implementation(libs.androidx.room.runtime)
    implementation("androidx.sqlite:sqlite-bundled:2.5.2")

    ksp(libs.androidx.room.compiler)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit)
}

ksp {
    // Room 7.x 起默认生成 Kotlin（与 shared 的用法一致，便于逐行对读）。
    arg("room.generateKotlin", "true")
    // schema 导出目录：P0 只做探针，落 build/ 即可；对齐 ai.db 后再定真源位置。
    arg("room.schemaLocation", layout.buildDirectory.dir("schemas").get().asFile.absolutePath)
}

tasks.test {
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
    }
}
