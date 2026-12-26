package app.ui.profile

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * P2 门：我的页结构守卫（源码断言；每条都做过植入故障验证——
 * 把 merge-patch 改成整文件覆写 / 删掉 permMode 四档后对应断言 FAIL）。
 */
class ProfilePaneGuardTest {

    private val src: String by lazy {
        java.nio.file.Files.readString(
            java.nio.file.Path.of("src/main/kotlin/app/ui/profile/ProfilePane.kt")
        )
    }

    @Test
    fun `config dot json shares electron path and merge-patch write`() {
        // 与 Electron index.ts:258 同文件同写语义：merge-patch（{...cur, ...patch}），不整文件覆写
        assertTrue("\"config.json\"" in src, "必须读写 appDir/config.json（与 Electron 互通）")
        // merge 链关键行：setConfig 内先重读现值，再把它展开为新对象基底
        assertTrue("val cur = readConfig(configPath)" in src && "val out = JSONObject(cur.toString())" in src,
            "写入前必须重读现值并以其为基底 merge（吞字段=丢用户配置）")
    }

    @Test
    fun `perm mode has four gears`() {
        assertTrue("\"ro\"" in src && "\"confirm\"" in src && "\"auto\"" in src && "\"full\"" in src,
            "权限档四档齐全（ro/confirm/auto/full）")
        assertTrue("permMode" in src, "写的是 permMode 字段")
    }

    @Test
    fun `real config fields only`() {
        // 只接 config.json 真字段；第十五批起模型槽可编辑（mainModel/mainKey/mainBaseUrl + 热重建双槽）
        assertTrue("memInject" in src && "syncAutoStart" in src && "thinkMode" in src, "开关走真字段")
        assertTrue("optString(\"mainModel\")" in src, "模型槽读写 config 真字段")
        assertTrue("\"mainKey\"" in src && "PasswordVisualTransformation()" in src, "API Key 字段遮蔽显示")
    }

    @Test
    fun `perm mode switch takes effect in running process`() {
        // 之前硬编码 ApprovalPolicy("confirm") → 设置页切档是假开关（只落盘不生效）
        val wireSrc = java.nio.file.Files.readString(
            java.nio.file.Path.of("src/main/kotlin/app/ai/ShellWiring.kt")
        )
        assertTrue("ApprovalPolicy(permMode" in wireSrc, "启动时必须从 config.json 读 permMode")
        assertTrue("approvalPolicy.tier = out.optString(\"permMode\"" in src,
            "切档必须同步改运行时策略，不能只写盘")
    }

    @Test
    fun `overview board when nothing selected`() {
        assertTrue("currentModel" !in src, "概览不发明字段")
        // 第十五批：只读模型槽升级为可编辑「模型槽（对话用的主模型）」
        assertTrue("保存模型槽" in src && "当前模型槽（只读）" !in src, "模型槽编辑区在（只读占位已撤）")
    }

    @Test
    fun `data center weekly usage routed to real panes (batch 18)`() {
        // 第十八批：使用统计/数据中心/周小结从「尚未接入」升级为真页（数据齐全）；
        // 成就墙无 xp 集合仍走 PendingNote（不摆假勋章）。
        assertTrue("ProfileSub.Usage -> app.ui.hub.UsageStatsPane" in src, "使用统计未路由到真页")
        assertTrue("ProfileSub.DataCenter -> DataCenterPane" in src, "数据中心未路由到真页")
        assertTrue("ProfileSub.Weekly -> WeeklyPane" in src, "周小结未路由到真页")
        assertTrue("ProfileSub.Achieve ->" !in src, "成就墙无 XP 数据链，不应路由到假页（应保持挂账）")
    }

    // ---------- 第二十二批：备份/应用锁/图表默认设置 ----------

    /** 取 [start] 标记到 [end] 标记之间的源码段（找不到起点返回空串 → 断言会红）。 */
    private fun section(start: String, end: String): String {
        val i = src.indexOf(start)
        if (i < 0) return ""
        val rest = src.substring(i)
        val j = rest.indexOf(end, start.length)
        return if (j < 0) rest else rest.substring(0, j)
    }

    @Test
    fun `backup page does real export and import (batch 22)`() {
        assertTrue("ProfileSub.Backup -> SubScroll { BackupSettings(wiring) }" in src, "备份页未接 wiring")
        val body = section("private fun BackupSettings", "/** 系统权限")
        assertTrue(body.isNotEmpty(), "BackupSettings 函数体找不到")
        assertTrue("exportDump()" in body, "导出必须走 JsonStore.exportDump 真导出")
        assertTrue("mergeDump(" in body, "导入必须走 JsonStore.mergeDump 真合并")
        assertTrue("尚未接入" !in body, "备份页已接真功能，不许再挂「尚未接入」")
        assertTrue("FileDialog" in body, "文件选择走系统对话框")
    }

    @Test
    fun `app lock page wired with real config fields (batch 22)`() {
        assertTrue("ProfileSub.AppLock -> SubScroll { AppLockSettings(config, setConfig) }" in src, "应用锁未接真页")
        val body = section("private fun AppLockSettings", "/** 使用指引")
        assertTrue(body.isNotEmpty(), "AppLockSettings 函数体找不到")
        assertTrue("lockEnabled" in body && "lockPin" in body, "锁字段必须写 config.json 真字段")
        assertTrue("lockBiometric" !in body, "生物识别是 Android 独有，桌面不摆假开关")
        // 启动门在 Main.kt（同源断言，三候选防 cwd 假绿）
        val main = listOf(
            "src/main/kotlin/app/Main.kt",
            "desktop-app/src/main/kotlin/app/Main.kt",
            "../desktop-app/src/main/kotlin/app/Main.kt",
        ).mapNotNull { p -> runCatching { java.nio.file.Files.readString(java.nio.file.Path.of(p)) }.getOrNull() }
            .firstOrNull { "AppLockGate" in it }
        assertTrue(main != null, "Main.kt 找不到——启动锁门必须接线")
        assertTrue("needLock" in main!!, "启动读 lockEnabled/lockPin")
        // 钉主窗分支确切形状：只钉 "AppLockGate(pin = lockPin)" 会被胶囊分支的同串假绿（本轮实测）
        assertTrue("if (unlocked) MainPage(wiring = wiring)" in main, "主窗内容必须经锁门")
        assertTrue("else AppLockGate(pin = lockPin)" in main, "锁着必须渲染锁门")
        val gate = listOf(
            "src/main/kotlin/app/shell/AppLockGate.kt",
            "desktop-app/src/main/kotlin/app/shell/AppLockGate.kt",
            "../desktop-app/src/main/kotlin/app/shell/AppLockGate.kt",
        ).mapNotNull { p -> runCatching { java.nio.file.Files.readString(java.nio.file.Path.of(p)) }.getOrNull() }
            .firstOrNull { "onUnlocked" in it }
        assertTrue(gate != null, "AppLockGate.kt 找不到")
        assertTrue("input == pin" in gate!!, "PIN 必须真比对，输对才放行")
    }

    @Test
    fun `chart defaults routed to real pane (batch 22)`() {
        assertTrue("ProfileSub.ChartDefaults -> SubScroll { ChartDefaultsPane(wiring) }" in src, "图表默认设置未接真页")
        val body = section("private fun ChartDefaultsPane", "/** 使用指引")
        assertTrue(body.isNotEmpty(), "ChartDefaultsPane 函数体找不到")
        assertTrue("saveTo(store::kvPut" in body, "设置必须写 kv chart.* 真键")
        assertTrue("showLegend" !in body, "图例无桌面消费方，不摆开关")
    }
}
