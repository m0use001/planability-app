package app.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.json.JSONObject

/**
 * 第十五批门：「模型都没法选择」修复——远端槽解析对齐 Electron 契约 + 模型选择器三条回退链。
 * 每条都做过植入故障验证（缺省回 8081 / 删「刷新模型列表」/ remoteSlotConfig 忽略 config → 红）。
 */
class ShellWiringModelTest {

    private fun repoFile(vararg candidates: String): File {
        for (c in candidates) {
            val f = File(c)
            if (f.isFile) return f
        }
        throw AssertionError("源码不在了（候选：${candidates.joinToString(" / ")}）")
    }

    private val wiringSrc: String by lazy {
        repoFile(
            "src/main/kotlin/app/ai/ShellWiring.kt",
            "desktop-app/src/main/kotlin/app/ai/ShellWiring.kt",
        ).readText(Charsets.UTF_8).replace("\r\n", "\n")
    }

    private val composerSrc: String by lazy {
        repoFile(
            "src/main/kotlin/app/ui/ComposerTools.kt",
            "desktop-app/src/main/kotlin/app/ui/ComposerTools.kt",
        ).readText(Charsets.UTF_8).replace("\r\n", "\n")
    }

    private val chatSrc: String by lazy {
        repoFile(
            "src/main/kotlin/app/ui/ChatPane.kt",
            "desktop-app/src/main/kotlin/app/ui/ChatPane.kt",
        ).readText(Charsets.UTF_8).replace("\r\n", "\n")
    }

    @Test
    fun `remote slot defaults match electron contract (batch 15)`() {
        val none = { _: String -> null as String? }
        val slot = app.ai.remoteSlotConfig(JSONObject(), none)
        assertEquals("https://api.xiaomimimo.com/v1", slot.url, "缺省端点必须与 Electron provider.ts 同源")
        assertEquals("mimo-v2.6-flash", slot.model, "缺省主模型必须与 Electron 同源")
        assertNull(slot.key, "没配 key = null（内核显式报未配置 API Key）")
    }

    @Test
    fun `config overrides env and env overrides default (batch 15)`() {
        val env = mapOf(
            "PLANABILITY_AI_MAIN_URL" to "https://env.example/v1/",
            "PLANABILITY_AI_MAIN_MODEL" to "env-model",
            "PLANABILITY_AI_MAIN_KEY" to "env-key",
        )
        val lookup = { k: String -> env[k] }
        val fromEnv = app.ai.remoteSlotConfig(JSONObject(), lookup)
        assertEquals("https://env.example/v1", fromEnv.url, "env 覆盖缺省且去尾斜杠")
        assertEquals("env-model", fromEnv.model)
        assertEquals("env-key", fromEnv.key)
        val cfg = JSONObject().put("mainModel", "cfg-model").put("mainKey", "cfg-key").put("mainBaseUrl", "https://cfg.example/v1")
        val fromCfg = app.ai.remoteSlotConfig(cfg, lookup)
        assertEquals("https://cfg.example/v1", fromCfg.url, "config.json 优先于 env（Electron readSlot 同序）")
        assertEquals("cfg-model", fromCfg.model)
        assertEquals("cfg-key", fromCfg.key)
    }

    @Test
    fun `local mode must be opt-in not the default (batch 15)`() {
        val none = { _: String -> null as String? }
        assertNull(app.ai.ShellWiring.resolveLocalUrl(none), "缺省必须是远端模式——旧版缺省 8081 让装好的壳永远连不上远端")
        assertNull(app.ai.ShellWiring.resolveLocalUrl { "off" })
        assertNull(app.ai.ShellWiring.resolveLocalUrl { "  " })
        assertEquals("http://127.0.0.1:9/v1", app.ai.ShellWiring.resolveLocalUrl { "http://127.0.0.1:9/v1/" }, "tabletshot 死端口照旧走本地")
        assertTrue("PLANABILITY_LOCAL_MODEL_URL" in wiringSrc)
        // 钉函数体（构造性判据）：KDoc 里提 8081 是背景，不算缺省
        val fnBody = wiringSrc.substringAfter("fun resolveLocalUrl(").substringBefore("suspend fun create(")
        assertTrue("8081" !in fnBody, "resolveLocalUrl 里不许再有 8081 缺省")
        assertTrue("remoteSlotConfig(configJson)" in wiringSrc, "远端分支必须用 remoteSlotConfig（config 优先）")
    }

    @Test
    fun `model picker recovers without models enabled (batch 15)`() {
        // 旧版：modelList 空 → 行点不开 + 菜单「未配置 models.enabled」；现在三条回退链 + 刷新入口
        val picker = composerSrc.substringAfter("fun ModelPicker(")
        assertTrue("clickable { openMenu() }" in picker, "模型行必须可点开（旧 gate 是 menu = data.modelList.isNotEmpty()）")
        assertTrue("data.modelList.isNotEmpty()" !in picker, "旧的「清单空就点不开」门禁回来了")
        assertTrue("\"models.catalog\"" in composerSrc, "缺 models.catalog（远端 /models 抓取缓存）")
        assertTrue("if (!hasExplicit) refresh()" in picker, "打开菜单时清单只有兜底一枚要自动抓一次")
        assertTrue("\"刷新模型列表\"" in picker, "菜单缺「刷新模型列表」")
        assertTrue("获取模型列表失败" in picker, "抓取失败必须明确展示原因")
        assertTrue("kvPut(\"models.catalog\"" in picker, "抓到的目录要缓存进 kv")
        assertTrue("\"mimo-v2.6-flash\"" in composerSrc, "modelCurrent 缺 Electron 同源缺省")
        // 壳层抓取口
        assertTrue("fun fetchModelCatalog()" in wiringSrc && "listModels(provider.mainSlot())" in wiringSrc,
            "ShellWiring 缺 fetchModelCatalog / ProviderClient.listModels 接线")
        assertTrue("onRefreshModels = { wiring.fetchModelCatalog() }" in chatSrc, "ChatPane 两处 ModelPicker 都要接 onRefreshModels")
        val pc = repoFile(
            "../desktop-core/src/main/kotlin/io/github/m0use001/planability/desktop/core/model/ProviderClient.kt",
            "desktop-core/src/main/kotlin/io/github/m0use001/planability/desktop/core/model/ProviderClient.kt",
        ).readText(Charsets.UTF_8)
        assertTrue("fun listModels(slot: SlotConfig)" in pc && "\"/models\"" in pc, "ProviderClient 缺 /models 目录抓取")
    }

    @Test
    fun `model slot editable in settings and hot reloads (batch 15)`() {
        val profile = repoFile(
            "src/main/kotlin/app/ui/profile/ProfilePane.kt",
            "desktop-app/src/main/kotlin/app/ui/profile/ProfilePane.kt",
        ).readText(Charsets.UTF_8)
        assertTrue("\"主槽模型\"" in profile && "\"主槽 API Key\"" in profile && "\"主槽地址（留空 = 官方端点）\"" in profile,
            "更多设置缺模型槽编辑字段（主槽模型/Key/地址）")
        assertTrue("PasswordVisualTransformation()" in profile, "API Key 字段必须遮蔽显示")
        assertTrue("\"保存模型槽\"" in profile, "缺保存按钮")
        assertTrue("wiring.reloadProviderConfig()" in profile, "保存模型槽后必须重建双槽（不用重启）")
        assertTrue("fun reloadProviderConfig()" in wiringSrc, "ShellWiring 缺 reloadProviderConfig")
    }

    @Test
    fun `pickers mirror phone model sheet composition (batch 20)`() {
        // 用户截图点名：桌面模型菜单是裸 DropdownMenu（文字塞 ✓、无标题、行距松散），
        // 手机 ModelPickerSheet 是「标题+副标题+前置 CheckCircle/FiberManualRecord+限高滚动」。
        // 桌面统一收成 PickerMenu/PickerRow，Model/Project/Skill 三个选择器共用。
        assertTrue("private fun PickerMenu(" in composerSrc, "缺统一选择器弹层")
        assertTrue("private fun PickerRow(" in composerSrc, "缺统一选择器行")
        assertTrue("\"选择模型\"" in composerSrc && "\"切换后本会话后续轮次使用新模型\"" in composerSrc,
            "模型菜单缺手机同款标题/副标题")
        assertTrue("Icons.Rounded.CheckCircle" in composerSrc && "Icons.Rounded.FiberManualRecord" in composerSrc,
            "选择行缺手机同款前置选中图标（不是文字塞 ✓）")
        assertTrue("heightIn(max = 420.dp)" in composerSrc && "verticalScroll(rememberScrollState())" in composerSrc,
            "选择列表必须限高内滚（手机 42% 屏高同语义）")
        assertTrue("\"选择项目\"" in composerSrc && "\"选择技能\"" in composerSrc,
            "项目/技能选择器也要用统一弹层（其他类似地方一并整改）")
        // 三个选择器都走 PickerMenu，裸 DropdownMenuItem 清零
        val pickerCount = Regex("PickerMenu\\(\\s*expanded = menu").findAll(composerSrc).count()
        assertTrue(pickerCount >= 3, "Model/Project/Skill 三处都要接 PickerMenu（当前 $pickerCount）")
        assertTrue("DropdownMenuItem(" !in composerSrc, "裸 DropdownMenuItem 未清零（旧裸菜单构图残留）")
    }
}
