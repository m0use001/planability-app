import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

// :desktop-app —— 桌面 Compose 重写的**壳层 + UI**（pc-b 归属，2026-12-09）。
// 六项桌面能力（托盘/胶囊/多窗/热键/自更新/子进程）+ 宽屏件 + 17 页迁移 + 打包。
// 消费 :desktop-core（pc-a：数据/工具/编排/上下文/模型/MCP）与 :shared（契约真源）。
// 配方来源：仓库外壳工程 D:\◆\desktop-compose-app（P0 六门已过）+ kmp-desktop-poc + 探针。
plugins {
    // KGP 由根构建的 alias 拉上类路径（2.2.20），子模块不带版本号申请（带版本会报
    // "already on the classpath with an unknown version"，desktop-core 同款注释）。
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    // CMP 插件按版本目录申请（它不在根类路径上，必须带版本）
    alias(libs.plugins.compose.multiplatform)
}

kotlin {
    // Compose Desktop / Skiko 运行在 JDK21；与 :desktop-core 同口径（jvmTarget==toolchain）。
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

dependencies {
    // 内核层（数据/工具/编排/上下文/模型/MCP）
    implementation(project(":desktop-core"))
    // 契约真源（ToolDefs/PermPolicy/Risk/DumpContract）——desktop-core 已带 shared，这里显式声明
    // 是为了直接 import（implementation 不传递）。
    implementation(project(":shared"))

    implementation(compose.desktop.currentOs)
    implementation(libs.compose.material3.desktop)
    // 封面图标款（COVER_ICON）的三千个 filled 图标池；MaterialIconSet 扫它的 jar 枚举图标名
    implementation(libs.compose.material.icons.desktop)

    // 全局热键（User32.RegisterHotKey）/ 任务栏隐藏（WS_EX_TOOLWINDOW）
    implementation("net.java.dev.jna:jna:5.17.0")
    implementation("net.java.dev.jna:jna-platform:5.17.0")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    // desktop-core 的这些依赖是 `implementation`（不外露）→ 壳侧要直接用其类型时必须自己声明。
    // 计划 §1.3 障碍 2 的实证：不补就会 "Cannot access class 'JSONObject'" / "Cannot access 'RoomDatabase'"。
    implementation(libs.org.json)
    implementation(libs.androidx.room.runtime)

    testImplementation(kotlin("test"))
}

tasks.jar {
    archiveFileName.set("app.jar")
    manifest { attributes["Main-Class"] = "app.MainKt" }
}

// 手机同款字体的合成产物（phone-c 2026-12-19）：desktop-app/fonts/planability-sans-*.ttf
// = 975 圆体（中文）+ Google Sans Flex 实例化（拉丁/数字/符号），由 tools/fonts/merge_desktop_font.py 生成。
// 桌面 Compose 没有「自定义中文回退链」的公开 API，所以离线合成成一份 TTF 才能做到与手机同字形。
// 原始材料仍只有一份真源：app/src/main/res/font/{googlesansflex,yuan975_*}.ttf（合成只是构建期产物）。
abstract class CopyDesktopFontsTask : DefaultTask() {
    @get:InputDirectory abstract val srcDir: DirectoryProperty
    @get:OutputDirectory abstract val outDir: DirectoryProperty

    @TaskAction
    fun act() {
        val dst = outDir.get().dir("font").asFile
        dst.mkdirs()
        srcDir.get().asFile.listFiles { f -> f.isFile && f.extension == "ttf" }
            ?.forEach { it.copyTo(File(dst, it.name), overwrite = true) }
    }
}

val desktopFonts = tasks.register<CopyDesktopFontsTask>("desktopFonts") {
    srcDir.set(layout.projectDirectory.dir("fonts"))
    outDir.set(layout.buildDirectory.dir("generated/resources/desktopFonts"))
}
sourceSets.named("main") { resources.srcDir(desktopFonts.map { it.outDir }) }

// ---------- C3 打包链路（2026-12-18）----------
// app-image 先通（jpackage --type app-image，不吃 WiX；msi/exe 安装器待 WiX 工具链另批）。
// 验收口径沿 P0 立下的两条门：包体 ≤170MB、冷启动首帧 ≤1.2s（打包版实测数字记日志，超标如实报）。
compose.desktop {
    application {
        mainClass = "app.MainKt"
        jvmArgs("-Dfile.encoding=UTF-8")
        buildTypes.release {
            // v1 不混淆不裁剪：Room/org.json/ONNX/Compose 的反射面 keep 清单未建，
            // 手机端 R8 教训（keep 清单缺一条只有真机能炸）。清单建好再开优化（挂账）。
            proguard.isEnabled.set(false)
        }
        nativeDistributions {
            targetFormats(
                org.jetbrains.compose.desktop.application.dsl.TargetFormat.AppImage,
            )
            packageVersion = "1.0.0"
            vendor = "Planability"
            packageName = "Planability"
            // 图标按 CMP 约定放 src/windows/icon.ico（已自 desktop/resources 同步，同源图标工程）
            windows {
                menu = true
                shortcut = true
                // CMP 不会自动吃 src/windows/icon.ico（实测：不设它 exe 图标还是 Kotlin 默认 logo）
                iconFile.set(project.file("src/windows/icon.ico"))
            }
        }
    }
}

tasks.test {
    testLogging { events("passed", "failed", "skipped"); showStandardStreams = true }
}

// P0 自检（不开 GUI）：数据对账 + 壳层机制验证（真数据目录只读）
tasks.register<JavaExec>("selftest") {
    group = "verification"
    mainClass.set("app.MainKt")
    classpath(sourceSets["main"].runtimeClasspath)
    jvmArgs("-Dfile.encoding=UTF-8", "-Dapp.selftest=1")
}

// P1 封面探针（不开 GUI）：15 矢量款 + 素色/文字/图标离屏真渲染 → tmp/coverprobe/*.png，
// 唯一色数/非透明占比不达标或绘制抛异常即退出 1（逐款人眼对账走视觉验收轮）
tasks.register<JavaExec>("coverprobe") {
    group = "verification"
    mainClass.set("app.tools.CoverProbeKt")
    classpath(sourceSets["main"].runtimeClasspath)
    jvmArgs("-Dfile.encoding=UTF-8")
}

// 平板模式整页离屏出图（不开可见窗口，phone-c 2026-12-19）：与手机 1600×1000dp 同尺寸逐页渲染
// → tmp/tablet-shot/*.png，供与真机截图并排对账。**数据只走副本**（TABLETSHOT_DATA_ROOT=应用根副本），
// 不许对着用户在跑的真数据目录起第二个进程（数据目录单写者契约，见 InstanceLock）。
// 纪律：改任何页面视觉先跑它，与手机同尺寸截图并排看过再提交。
tasks.register<JavaExec>("tabletshot") {
    group = "verification"
    mainClass.set("app.tools.TabletShotKt")
    classpath(sourceSets["main"].runtimeClasspath)
    jvmArgs("-Dfile.encoding=UTF-8")
    // 出图不问模型：本地通道指到死端口（连接即拒），壳层装配里的到期轮询就算撞上也发不出请求
    environment(
        "PLANABILITY_LOCAL_MODEL_URL",
        providers.environmentVariable("PLANABILITY_LOCAL_MODEL_URL").getOrElse("http://127.0.0.1:9/v1"),
    )
    // 出图参数逐个经 providers 读：配置缓存才认得「环境变量变了」（直接继承环境下，
    // 换了 TABLETSHOT_SUFFIX 也会沿用上次缓存的任务配置——2026-12-19 实测踩过）
    for (name in listOf(
        "TABLETSHOT_DATA_ROOT", "TABLETSHOT_OUT", "TABLETSHOT_PAGES",
        "TABLETSHOT_DARK", "TABLETSHOT_SUFFIX", "TABLETSHOT_W", "TABLETSHOT_H",
        // 对话态出图钩子（ChatPane 读它截第一条会话）：不在白名单里配置缓存就吞掉，
        // 2026-12-20 实测 -conv 图停在落地页的根因
        "TABLETSHOT_OPEN_FIRST_SESSION",
        // 笔记编辑器出图钩子（NotesPane 读它初态直开第一条笔记进编辑器）：同上白名单根因
        "TABLETSHOT_OPEN_NOTE",
        // 日程/待办编辑器出图钩子（PlanPane 初值式直开编辑器）
        "TABLETSHOT_OPEN_EDITOR",
        // 笔记本管理编辑器出图钩子（NotesPane 初值式直开）
        "TABLETSHOT_OPEN_BOOK",
        // 项目详情出图钩子（ChatPane 初值式直开第一个项目）
        "TABLETSHOT_OPEN_PROJECT",
        // 文件库预览/编辑器出图钩子（FilesPane 初值式：=文件名 开该文件，=1 开第一个文本文件）
        "TABLETSHOT_OPEN_FILE",
        // 工作台树出图钩子（WorkbenchTreePane 展开前两个项目+项目数据+自动化，第十三批）
        "TABLETSHOT_EXPAND_TREE",
        // 笔记全库搜索板出图钩子（NotesPane 初值式直开搜索板，第十七批）
        "TABLETSHOT_OPEN_SEARCH",
        // 全屏日历出图钩子（MainPage 初值式直开月历，第十九批）
        "TABLETSHOT_OPEN_CALENDAR",
        // 上下文轮览出图钩子（ChatPane 初值式直开轮览，第二十一批）
        "TABLETSHOT_OPEN_CONTEXT_ROUNDS",
        // 倒数日列表出图钩子（CalendarPane 初值式直开列表页，需与 OPEN_CALENDAR 同设；第二十三批）
        "TABLETSHOT_OPEN_COUNTDOWN",
        // 分类管理出图钩子（PlanPane 初值式直开，第二十四批）
        "TABLETSHOT_OPEN_CATEGORIES",
        // 打卡面板出图钩子（PlanPane 初值式直开，第二十五批）
        "TABLETSHOT_OPEN_CHECKIN",
    )) {
        providers.environmentVariable(name).orNull?.let { environment(name, it) }
    }
}

// GUI 冒烟：CMP 插件的 run/hotRun 默认解析 JetBrains Runtime 21（本机只有 Temurin →
// "Failed to find suitable JetBrains Runtime 21"，实测 2026-12-09）；JavaExec 走 toolchain 即可，
// Skiko/Compose Desktop 在标准 HotSpot 上可跑（POC 同款配方）。装 JBR 后才切回 compose 的 run。
tasks.register<JavaExec>("smokeRun") {
    group = "verification"
    mainClass.set("app.MainKt")
    classpath(sourceSets["main"].runtimeClasspath)
    jvmArgs("-Dfile.encoding=UTF-8")
}

// M1 无头全链验收：真模型（8081 本地槽）走 AgentManager 真发两句话（读+写+审批）
tasks.register<JavaExec>("e2e") {
    group = "verification"
    mainClass.set("app.MainKt")
    classpath(sourceSets["main"].runtimeClasspath)
    jvmArgs("-Dfile.encoding=UTF-8", "-Dapp.e2e=1")
}

// P3 记忆抽取真模型验收：RunDone → 后台 worker 槽抽取 → memories.json 落库（临时库不污染真库）
tasks.register<JavaExec>("memE2e") {
    group = "verification"
    mainClass.set("app.MainKt")
    classpath(sourceSets["main"].runtimeClasspath)
    jvmArgs("-Dfile.encoding=UTF-8", "-Dapp.memE2e=1")
}

// 四卡自由生成端到端门（pc-b 12-14，云网关不占 GPU）：真实 DEFAULT_SYSTEM + 真实 ChatComp.parse。
// 端点/模型走 env（CARD_MODEL_URL/CARD_MODEL/CARD_KEY），缺省即 Routability 网关 + minimax-m3.1-flash。
tasks.register<JavaExec>("cardE2e") {
    group = "verification"
    mainClass.set("app.tools.CardE2eKt")
    classpath(sourceSets["main"].runtimeClasspath)
    jvmArgs("-Dfile.encoding=UTF-8")
}

// 打包用：按文件名分组取大者（CMP 壳 10KB 与 androidx 实包同名，简单 Copy 把实包挤掉
// → 运行期 NoClassDefFoundError: SaverScope，desktop-b-poc §5 坑 #2）。
// 配置缓存纪律（两条实测）：doLast/动作里不许引用 sourceSets/layout/tasks 容器，
// 也不许捕获脚本顶层局部变量（= script object reference）→ 必须自定义任务类放属性。
abstract class CollectRuntimeLibsTask : DefaultTask() {
    @get:InputFiles abstract val runtimeJars: ConfigurableFileCollection
    @get:InputFiles abstract val jarOutputs: ConfigurableFileCollection
    @get:OutputDirectory abstract val pkgDir: DirectoryProperty

    @TaskAction
    fun act() {
        val dst = pkgDir.get().asFile
        dst.deleteRecursively()
        dst.mkdirs()
        val jars = runtimeJars.files.filter { it.extension == "jar" } + jarOutputs.files
        jars.groupBy { it.name }.forEach { (name, fs) ->
            fs.maxByOrNull { it.length() }!!.copyTo(dst.resolve(name), overwrite = true)
        }
        println("COLLECTED=" + dst.listFiles()!!.size)
    }
}

abstract class VerifyRuntimeLibsTask : DefaultTask() {
    @get:InputDirectory abstract val pkgDir: DirectoryProperty

    @TaskAction
    fun act() {
        val dir = pkgDir.get().asFile
        val saveable = dir.listFiles()!!.filter { it.name.startsWith("runtime-saveable") }
        val realJar = (saveable.maxOfOrNull { it.length() } ?: 0L) > 20_000
        val material3 = dir.listFiles()!!.any { it.name.startsWith("material3-desktop-1.13.0") }
        println("SAVEABLE_REAL_JAR=$realJar MATERIAL3_STABLE=$material3")
        check(realJar) { "saveable 实包缺失：运行期 NoClassDefFoundError: SaverScope" }
        check(material3) { "material3-desktop-1.13.0 缺失" }
    }
}

val collect = tasks.register<CollectRuntimeLibsTask>("collectRuntimeLibs") {
    dependsOn(tasks.jar)
    runtimeJars.from(sourceSets["main"].runtimeClasspath)
    jarOutputs.from(tasks.jar.get().outputs.files)
    pkgDir.set(layout.buildDirectory.dir("package-libs"))
}

// 打包真哨兵：saveable 实包在列 + material3 是 stable
tasks.register<VerifyRuntimeLibsTask>("verifyRuntimeLibs") {
    dependsOn(collect)
    pkgDir.set(layout.buildDirectory.dir("package-libs"))
}
