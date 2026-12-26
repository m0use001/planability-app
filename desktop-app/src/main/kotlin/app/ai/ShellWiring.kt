package app.ai

import io.github.m0use001.planability.desktop.core.DesktopPaths
import io.github.m0use001.planability.desktop.core.agents.AgentManager
import io.github.m0use001.planability.desktop.core.agents.AgentEvent
import io.github.m0use001.planability.desktop.core.agents.Budget
import io.github.m0use001.planability.desktop.core.agents.MemoryExtractor
import io.github.m0use001.planability.desktop.core.agents.SessionHistory
import io.github.m0use001.planability.desktop.core.agents.ToolLoop
import io.github.m0use001.planability.desktop.core.db.AgentEntity
import io.github.m0use001.planability.desktop.core.db.AiDatabase
import io.github.m0use001.planability.desktop.core.db.AiDbFactory
import io.github.m0use001.planability.desktop.core.model.DualSlotProvider
import io.github.m0use001.planability.desktop.core.model.ProviderClient
import io.github.m0use001.planability.desktop.core.model.SlotConfig
import io.github.m0use001.planability.desktop.core.store.JsonStore
import io.github.m0use001.planability.desktop.core.store.StoreChange
import io.github.m0use001.planability.desktop.core.tools.ApprovalPolicy
import io.github.m0use001.planability.desktop.core.tools.Batch14Tools
import io.github.m0use001.planability.desktop.core.tools.CoreTools
import io.github.m0use001.planability.desktop.core.tools.DocumentReadTools
import io.github.m0use001.planability.desktop.core.tools.DocumentTools
import io.github.m0use001.planability.desktop.core.tools.ExtendTools
import io.github.m0use001.planability.desktop.core.tools.FsTools
import io.github.m0use001.planability.desktop.core.tools.LifeTools
import io.github.m0use001.planability.desktop.core.tools.LibraryFsTools
import io.github.m0use001.planability.desktop.core.tools.LibraryTools
import io.github.m0use001.planability.desktop.core.tools.MiscTools
import io.github.m0use001.planability.desktop.core.tools.PhoneAlignedPlanTools
import io.github.m0use001.planability.desktop.core.tools.PlanWorkspaceTools
import io.github.m0use001.planability.desktop.core.tools.SettingsTools
import io.github.m0use001.planability.desktop.core.tools.WebTools
import io.github.m0use001.planability.desktop.core.tools.MemoryAndSystemTools
import io.github.m0use001.planability.desktop.core.tools.ToolExecutor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.BufferOverflow
import java.io.File
import java.nio.file.Path

/**
 * M1 全链接线（pc-a 配方落地）：
 * JsonStore + AiDb(认领) + ToolExecutor(四类工具全注册) + ApprovalBroker + 双槽 Provider
 * + ToolLoop(onEvent 桥流式) + AgentManager(队列/事件)。
 *
 * 模型槽选择（第十五批对齐 Electron `mainSlotConfig` 契约）：
 *  - 缺省 = **远端**（url/key/model 走 config.json `mainBaseUrl`/`mainKey`/`mainModel` 与
 *    env `PLANABILITY_AI_MAIN_URL`/`_KEY`/`_MODEL`，缺省 `https://api.xiaomimimo.com/v1` +
 *    `mimo-v2.6-flash`——与 Electron provider.ts 逐项同源）；
 *  - 显式设 `PLANABILITY_LOCAL_MODEL_URL=http://127.0.0.1:8081/v1` 才走本地通道
 *    （tabletshot 指死端口即为此；M1 时曾把缺省写成本地 8081，导致装好的壳永远连不上远端）。
 */
class ShellWiring(
    val store: JsonStore,
    val db: AiDatabase,
    val executor: ToolExecutor,
    val provider: DualSlotProvider,
    val loop: ToolLoop,
    val manager: AgentManager,
    val approval: ApprovalBroker,
    val localMode: Boolean,
    /** 会话 transcript 真源 + 检查点/回滚（P2.5；ChatPane 打点/回滚与旧会话回填都走它）。 */
    val sessionHistory: SessionHistory,
    /** 工具循环流事件（Text/Reasoning/ToolStarted/ToolFinished/Done），UI 订阅渲染。 */
    val turnEvents: SharedFlow<ToolLoop.TurnEvent>,
    /** kb_ask 语义路（pc-a P5）：close 释放 ORT 会话；null = 未接。 */
    val semanticKb: io.github.m0use001.planability.desktop.core.rag.SemanticKb? = null,
    /** 语义路模型选择/下载面（pc-b 接设置页 UI 用；与 semanticKb 同一个 ModelStore 实例，kv+目录天然同步）。 */
    val kbModels: io.github.m0use001.planability.desktop.core.rag.ModelStore? = null,
    /** browser×6 无头宿主（2026-12-15 拍板）：close 杀 Edge 进程树；profile 目录保留复用。 */
    val browserEngine: io.github.m0use001.planability.desktop.core.browser.BrowserEngine? = null,
    /** 数据根（automation 账本/侧车等文件面 UI 直连用；与 store 同目录，真源唯一）。 */
    val dataDir: java.io.File? = null,
) {
    /**
     * UI 动作入口（构造后立即赋值）：经 ToolExecutor 跑一次工具，审批/风险策略**不旁路**——
     * 自动化页「立刻运行」等按钮与模型调用走同一条执行面，行为一致才可审计。
     */
    var runTool: (suspend (String, org.json.JSONObject) -> io.github.m0use001.planability.desktop.core.tools.ToolExecutor.ToolResult)? = null
    /** 记忆抽取在后台独立 scope（P3；主对话已结束，抽取失败绝不影响它）。 */
    private val memoryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val extractor = MemoryExtractor(store) { system, user -> provider.summarize(system, user) }
    /** RunStarted→RunDone 的 sessionId 桥（RunDone 事件本身不带 sessionId）。 */
    private val runSessions = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** 每会话节流：连续追问不每轮都打 worker（手机端空闲 2 分钟，桌面无后台事件用 60s 节流近似）。 */
    private val lastExtract = java.util.concurrent.ConcurrentHashMap<String, Long>()

    init {
        manager.observe.onEach { ev ->
            when (ev) {
                is AgentEvent.RunStarted -> runSessions[ev.runId] = ev.sessionId
                is AgentEvent.RunDone -> {
                    val sid = runSessions.remove(ev.runId) ?: return@onEach
                    if (!ev.ok || sid.isBlank()) return@onEach
                    val now = System.currentTimeMillis()
                    if (now - (lastExtract[sid] ?: 0L) < 60_000L) return@onEach
                    lastExtract[sid] = now
                    // 后台跑：任何失败由 extractor 内部吞掉并留痕，绝不回流主链
                    memoryScope.launch {
                        val r = extractor.extractAndMerge(sid, sessionHistory.load(sid))
                        // 留痕（手机端 EXTRACT_FAIL 注释同款纪律）：**空也是证据**——
                        // 用户问「你不是记住了吗」时要能证明当时跑没跑、模型判了什么；
                        // 只打 stderr 一行，绝不回流主对话
                        System.err.println(
                            "MEM_EXTRACT sid=$sid ok=${r.ok} ops=${r.ops} applied=${r.applied} detail=${r.detail}"
                        )
                    }
                }
                else -> Unit
            }
        }.launchIn(memoryScope)
        // #6 热装（pc-a b26a7922 KV 事件 + 本订阅）：model_switch 写 kv model.current 即发 KV 事件，
        // 壳层收到热换主槽、不重启；在途回合不受打扰（槽在流开始读），下一回合按新模型生效。
        // 热装面走纯函数 kvHotApplyTarget 钉住（门：KvHotApplyTest），别把全体 kv 键塞进来。
        store.observe.onEach { ev ->
            kvHotApplyTarget(ev.kind, ev.id, localMode)?.let { key ->
                Batch14Tools.applyModelCurrent(
                    store.kvGet(key)?.trim()?.takeIf { it.isNotEmpty() }, provider,
                )
            }
        }.launchIn(memoryScope)
    }

    suspend fun ensureDefaultAgent(): AgentEntity {
        val dao = db.agents()
        dao.byId(DEFAULT_AGENT_ID)?.let { return it }
        val now = System.currentTimeMillis()
        val agent = AgentEntity(id = DEFAULT_AGENT_ID, name = "桌面助手", createdAt = now, updatedAt = now)
        dao.upsert(agent)
        return agent
    }

    fun close() {
        memoryScope.cancel()
        runCatching { semanticKb?.close() }
        runCatching { browserEngine?.close() }
        runCatching { db.close() }
    }

    /**
     * config.json 改了模型槽字段后即时生效（第十五批，对应 Electron 每次调用 readSlot() 现读）：
     * 重读 config.json → 重建主/worker 槽 → kv model.current 优先装回（界面选的模型不被 config 覆盖）。
     */
    fun reloadProviderConfig() {
        if (localMode) return
        val cfg = runCatching {
            org.json.JSONObject(File(DesktopPaths.appRoot(), "config.json").readText(Charsets.UTF_8))
        }.getOrDefault(org.json.JSONObject())
        val main = remoteSlotConfig(cfg)
        provider.setMain(main)
        val wm = cfg.optString("workerModel").trim()
        val wk = cfg.optString("workerKey").trim()
        provider.setWorker(if (wm.isNotEmpty() && wk.isNotEmpty()) main.copy(model = wm, key = wk) else null)
        Batch14Tools.applyModelCurrent(store.kvGet("model.current")?.trim()?.takeIf { it.isNotEmpty() }, provider)
    }

    /**
     * 模型选择器目录（第十五批）：本地模式 = 单槽 ["local"]；远端 = GET {url}/models（OpenAI 兼容，
     * 主槽 key 鉴权）。失败以 [Result.failure] 返回原因，界面明确展示不装死。
     */
    suspend fun fetchModelCatalog(): Result<List<String>> {
        if (localMode) return Result.success(listOf("local"))
        return withContext(Dispatchers.IO) {
            runCatching { ProviderClient().listModels(provider.mainSlot()) }
        }
    }

    companion object {
        const val DEFAULT_AGENT_ID = "ag_desktop"
        /**
     * 本地推理端点；返回 null = 远端模式。
     * 第十五批：缺省改回远端（Electron 契约）；本地通道必须显式设 `PLANABILITY_LOCAL_MODEL_URL`
     * （tabletshot 会设成死端口，行为不变）。
     */
        fun resolveLocalUrl(env: (String) -> String? = { System.getenv(it) }): String? {
            val v = env("PLANABILITY_LOCAL_MODEL_URL") ?: return null
            return if (v.isBlank() || v.equals("off", ignoreCase = true)) null else v.trimEnd('/')
        }

        suspend fun create(
            dataDir: File = DesktopPaths.dataDir(),
            aiDbPath: Path = DesktopPaths.aiDbFile().toPath(),
        ): ShellWiring {
            val store = JsonStore(dataDir)
            val db = AiDbFactory.openAdopted(aiDbPath)
            // 审批档从 config.json 真源读（与 Electron index.ts readPermMode 同口径）——
            // 之前硬编码 "confirm" 让「我的」页的档位切换成了假开关。
            val permMode = runCatching {
                org.json.JSONObject(File(DesktopPaths.appRoot(), "config.json").readText(Charsets.UTF_8))
                    .optString("permMode", "confirm")
            }.getOrDefault("confirm")
            // 设置双真源都认（pc-a 12-12 接缝修正）：工具/装配写 JsonStore kv，pc-b 设置页走
            // Electron config.json（ProfilePane merge-patch 那一份）——**kv 优先、config 兜底**，
            // 两边任何一边落盘都能被装配读到；AI 刚切的不被陈旧 config 值静默覆盖。
            val configJson = runCatching {
                org.json.JSONObject(File(DesktopPaths.appRoot(), "config.json").readText(Charsets.UTF_8))
            }.getOrDefault(org.json.JSONObject())
            fun setting(vararg keys: String): String? {
                for (k in keys) {
                    store.kvGet(k)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
                }
                for (k in keys) {
                    configJson.optString(k, "").trim().takeIf { it.isNotEmpty() }?.let { return it }
                }
                return null
            }
            val executor = ToolExecutor(store, ApprovalPolicy(permMode.ifBlank { "confirm" }))

            // 工具类全注册；运行时缺哪些执行体由 executor.missingImpls() 可打（对账门：ToolCoverageTest，
            // 接线守卫门：ShellWiringToolWiringTest 钉「凡有 registerAll 的类必须出现在本文件」）
            CoreTools(store).registerAll(executor)
            LifeTools(store, dataDir).registerAll(executor)
            ExtendTools(store, dataDir).registerAll(executor)
            MemoryAndSystemTools(
				store, dataDir,
				// 撤销回路接内核栈：写成功的操作已被登记，undo_last_write 弹栈回滚
				undoLast = {
					executor.undoLastWrite()?.let {
						MemoryAndSystemTools.UndoResult(it.tool, it.collection, it.restored)
					}
				},
			).registerAll(executor)
            // pc-a 第 5~12 批新增六类（web/fs/计划/开关/文档导出/文档读取）：
            WebTools().registerAll(executor)                       // web_fetch/web_search 均可用（缺省必应中文源 + 360 兜底，见 SearchSources.kt）
            val workspaceDir = setting("workspace.dir", "workspaceDir")?.let(::File)?.takeIf { it.isDirectory }
            FsTools(workspaceDir).registerAll(executor)            // 工作区目录 kv/config.json 双源；未配置 → fs 域整体停用（安全设计：不放大范围读）
            PlanWorkspaceTools(store).registerAll(executor)
            SettingsTools(store, executor).let {                    // plugin/capability 开关：注册 + 把 kv 里持久化的开关装回
                it.registerAll(executor)
                it.applyTo(executor)
            }
            val exportsDir = File(dataDir, "exports").apply { mkdirs() }
            DocumentTools(exportsDir).registerAll(executor)
            DocumentReadTools(exportsDir).registerAll(executor)
            MiscTools(store, exportsDir).registerAll(executor)              // calendar_export_ics / memory_invalidate / plan_category_create
            LibraryFsTools(File(dataDir, "library")).registerAll(executor)  // file_library_* 项目文件库
            // 2026-12-18 接线修复：这两类早已存在（ToolCoverageTest 一直在测）却没进运行时——
            // library_search/note_link/file_list/file_read_text/timeline_query/schedule_delete_today
            // 六件模型一直看不见。workspace 同 FsTools 口径（null=文件面停用）。
            LibraryTools(store, workspaceDir).registerAll(executor)
            PhoneAlignedPlanTools(store).registerAll(executor)
            // pc-a 第十四批九枚（file_export/model_switch/kb_ask/ask_expert/deep_plan/digest_query/file_edit 三件）：
            // kb_ask 语义路（pc-a P5）：kv kb.model 选模型（off/未设=纯词面），模型按需下载在设置侧触发
            // ModelStore 提到 val：设置页（ProfilePane 知识库段）与 SemanticKb 共用同一实例
            val kbModels = io.github.m0use001.planability.desktop.core.rag.ModelStore(store, dataDir)
            val semanticKb = io.github.m0use001.planability.desktop.core.rag.SemanticKb(kbModels)
            Batch14Tools(store, exportsDir, modelRegistry = {
                val list = setting("models.enabled", "modelsEnabled")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
                if (list.isEmpty()) listOf("local") else list   // 本地模式默认槽叫 local；模型管理落清单后以清单为准
            }, semantic = semanticKb).registerAll(executor)
            // P3 批1（pc-b）：automation 数据面+5 工具（Electron automation-tools.ts 直译，同输入同输出；引擎 sweep 归 P4）
            // P4 批（pc-a）：调度半边建在**同一份** automations.json 上（零分叉），run/actions/pin + 轮询
            val automationStore = io.github.m0use001.planability.desktop.core.tools.AutomationTools.AutomationStore(dataDir)
            io.github.m0use001.planability.desktop.core.tools.AutomationTools(automationStore).registerAll(executor)
            val automationEngine = io.github.m0use001.planability.desktop.core.tools.AutomationEngine(automationStore, executor)
            automationEngine.registerAll()
            // browser×6（2026-12-15 用户拍板）：无头 CDP 驱系统 Edge，独立 profile 在 dataDir/browser/；
            // 懒起（首次工具调用才 spawn），close 杀进程树；URL 闸门与 web_fetch 同口径（Cdp.urlBlockReason）
            val browserEngine = io.github.m0use001.planability.desktop.core.browser.BrowserEngine(File(dataDir, "browser"))
            io.github.m0use001.planability.desktop.core.tools.BrowserTools(browserEngine).registerAll(executor)
            // desktop 动作族八件（#5 拍板）：pwsh UIA 侧车懒起；close 收侧车进程（目标应用不受影响）
            val uiaSidecar = io.github.m0use001.planability.desktop.core.uia.UiaSidecar(File(dataDir, "uia"))
            io.github.m0use001.planability.desktop.core.tools.UiaTools(uiaSidecar).registerAll(executor)

            val approval = ApprovalBroker()
            executor.setApprovalHandler(approval.handler)

            val localUrl = resolveLocalUrl()
            val localMode = localUrl != null
            val provider: DualSlotProvider = if (localMode) {
                val slot = SlotConfig(url = localUrl!!, model = "local")
                val key = System.getenv("PLANABILITY_LOCAL_MODEL_KEY") ?: "sk-local"
                LocalDualSlotProvider(LocalInferenceClient(localUrl, key), main = slot)
            } else {
                // 远端（第十五批对齐 Electron mainSlotConfig/readSlot）：config.json 优先 → env → 缺省。
                val mainSlot = remoteSlotConfig(configJson)
                val workerModel = configJson.optString("workerModel").trim()
                val workerKey = configJson.optString("workerKey").trim()
                DualSlotProvider(
                    main = mainSlot,
                    worker = if (workerModel.isNotEmpty() && workerKey.isNotEmpty())
                        mainSlot.copy(model = workerModel, key = workerKey) else null,
                )
            }
            // model_switch 装配闭环（pc-a 第十四批）：重启后把切到的模型装回主槽（kv 优先、config 兜底）。
            // 本地模式不装配——main.model="local" 是哨兵值，服务端不消费；只有远端槽才是真切换目标。
            if (!localMode) Batch14Tools.applyModelCurrent(setting("model.current", "modelCurrent"), provider)

            val turnEvents = MutableSharedFlow<ToolLoop.TurnEvent>(
                extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )
            // 会话记忆 + 检查点（P2.5）：ToolLoop 每轮回灌/落库 transcript，ChatPane 打检查点/回滚
            val sessionHistory = io.github.m0use001.planability.desktop.core.agents.SessionHistory(db)
            // 记忆注入开关走 config.json 真源（Electron readMemInject 同口径 `!== false` 默认开）；
            // 每轮现读 → 「我的」页切 memInject 不重开应用即生效
            fun readMemInject(): Boolean = runCatching {
                org.json.JSONObject(File(DesktopPaths.appRoot(), "config.json").readText(Charsets.UTF_8))
                    .optBoolean("memInject", true)
            }.getOrDefault(true)
            val loop = ToolLoop(
                provider, executor,
                onEvent = { ev -> turnEvents.tryEmit(ev) },
                sessionHistory = sessionHistory,
                memInjectEnabled = ::readMemInject,
                summarizer = io.github.m0use001.planability.desktop.core.agents.Summarizer.make { system, user ->
                    provider.summarize(system, user) // worker 槽（未配置回落主槽），与 Electron makeSummarizer 同语义
                },
                // 勾连注入（手机端 v8 @勾连语义）：本轮用户勾选的条目内容直接进 system
                linkedResolver = { refs ->
                    io.github.m0use001.planability.desktop.core.agents.LinkedResolver.resolve(store, refs)
                },
                // 待办提醒段（C2 补 PartKey.TODO 死段）：每轮现读，无账整段不出现
                todoProvider = {
                    runCatching {
                        io.github.m0use001.planability.desktop.core.agents.TodoReminder.text(
                            store.live("todos"), java.time.LocalDate.now(),
                        )
                    }.getOrNull()
                },
            )
            val manager = AgentManager(db, concurrency = 4, baseBudget = Budget(), turnRunner = loop.asTurnRunner())
            val w = ShellWiring(store, db, executor, provider, loop, manager, approval, localMode, sessionHistory, turnEvents.asSharedFlow(), semanticKb, kbModels, browserEngine, dataDir)
            // UI 动作统一走执行器（审批/风险策略不旁路）——自动化页「立刻运行」等按钮用
            w.runTool = { name, args -> executor.execute(name, args) }
            // 专家委托（pc-a 第十四批 ask_expert/deep_plan）：独立会话跑一轮专家 turn，不入主调度队列
            executor.setExpertRunner { agent, question ->
                val role = Batch14Tools.EXPERT_AGENTS[agent] ?: agent
                // 豁免落库（pc-b 拍板①，回 agentA 12-12 assign#2）：expert-* 是一次性委托会话，
                // 回答随工具结果带回主会话 transcript；落 SessionHistory 只留孤儿行
                loop.asTurnRunner(skipTranscript = true).run(
                    w.ensureDefaultAgent(),
                    "expert-$agent-${System.currentTimeMillis()}",
                    Budget(),
                    0,
                    "你现在是「$role」专家。用户把一个自包含的问题委托给你，请直接给出完整答案（你看不到主对话历史）：\n$question",
                    { false },
                    emptyList(),
                )
            }
            // automation 执行通道（pc-a P4）：绑定会话 auto-<id>，契约「后续回合追加在当前对话」同语义
            executor.setAutomationRunner { automation, prompt ->
                loop.asTurnRunner().run(
                    w.ensureDefaultAgent(),
                    "auto-${automation.optLong("id")}",
                    Budget(),
                    0,
                    prompt,
                    { false },
                    emptyList(),
                )
            }
            // 到期轮询（30s 一拍；判据纯函数在 AutomationEngine.isDue）。scope 生命周期收口归壳层后续批次。
            io.github.m0use001.planability.desktop.core.tools.AutomationScheduler(automationStore, automationEngine)
                .start(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()))
            return w
        }
    }
}

// ---------- 对账辅助（数据面板显示用） ----------

/** shared 契约总数（107）。 */
fun contractTotal(): Int = io.github.m0use001.planability.desktop.core.tools.ToolCatalog.allNames().size

/** 已有执行体数（当前 40，随 pc-a 扩批次上涨）。 */
fun registeredCount(w: ShellWiring): Int = w.executor.registeredNames().size

/** 缺执行体数（按契约）。 */
fun missingCount(w: ShellWiring): Int = w.executor.missingImpls().size

/**
 * #6 热装映射（纯函数，门：KvHotApplyTest）：KV 事件该触发热装主槽时返回要重读的 kv 键，否则 null。
 * 只认 model.current 双键形且远端模式：models.enabled 的 modelRegistry 是 lazy lambda
 * （每次 model_switch 调用现读），kv 天然热；workspace.dir 构造期注册一次、无运行时写侧，
 * 重启即天然路径；本地模式 "local" 哨兵服务端不消费，一律不热装。
 */
internal fun kvHotApplyTarget(kind: StoreChange.Kind, key: String?, localMode: Boolean): String? =
    if (kind == StoreChange.Kind.KV && !localMode && (key == "model.current" || key == "modelCurrent")) key else null

/**
 * 远端主槽配置（纯函数，门：ShellWiringModelTest）——与 Electron `provider.ts mainSlotConfig +
 * readSlot` 逐项同源：config.json 优先 → env → 缺省。
 *  - url:   config.mainBaseUrl → env PLANABILITY_AI_MAIN_URL → https://api.xiaomimimo.com/v1
 *  - model: config.mainModel   → env PLANABILITY_AI_MAIN_MODEL → mimo-v2.6-flash
 *  - key:   config.mainKey     → env PLANABILITY_AI_MAIN_KEY
 */
fun remoteSlotConfig(
    config: org.json.JSONObject,
    env: (String) -> String? = { System.getenv(it) },
): SlotConfig {
    fun pick(cfgKey: String, envKey: String, default: String = ""): String =
        config.optString(cfgKey).trim().ifEmpty { env(envKey)?.trim() ?: "" }.ifEmpty { default }
    return SlotConfig(
        url = pick("mainBaseUrl", "PLANABILITY_AI_MAIN_URL", "https://api.xiaomimimo.com/v1").trimEnd('/'),
        model = pick("mainModel", "PLANABILITY_AI_MAIN_MODEL", "mimo-v2.6-flash"),
        key = pick("mainKey", "PLANABILITY_AI_MAIN_KEY").ifEmpty { null },
    )
}
