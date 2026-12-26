package app.ui

import app.ui.common.motionEnter
import org.json.JSONObject

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Chat
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DriveFileMove
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Send
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.ShowChart
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ai.ShellWiring
import app.ui.common.boardFrameViewport
import app.ui.common.canSplit
import app.ui.common.pressScale
import app.ui.info.ProjectDetailPane
import io.github.m0use001.planability.desktop.core.DesktopPaths
import io.github.m0use001.planability.desktop.core.agents.LinkedRef
import io.github.m0use001.planability.desktop.core.agents.ToolLoop
import io.github.m0use001.planability.desktop.core.store.JsonStore
import io.github.m0use001.planability.desktop.core.tools.ToolExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/**
 * P2 Chat 最小版：流式渲染 loop.onEvent 桥 + AgentManager 事件，审批经 [ApprovalBroker] 弹卡。
 * 数据真链：用户输入 → AgentManager.submitPrimary → ToolLoop → 工具（审批）→ 业务库。
 *
 * P2 收口（拍板 3B）：**三态布局**（宽屏 = 会话列表板 + 会话板；窄窗单列）+ **内容列 880dp**
 * （手机端聊天宽屏铁律：限宽上提到消息列表，气泡/工具行共用一条左右基线）+
 * **会话持久化**（[ChatSessionsLedger] 直写 Electron `chat_sessions.json`，回合结束回写
 * history：user / assistant(+tool_calls) / [tool results] 文本条目，与 Electron 同形状互通）。
 */
@Composable
fun ChatPane(
    wiring: ShellWiring,
    modifier: Modifier = Modifier,
    /** 信息 tab 的抽屉入口（手机端信息抽屉同构）：null=不显示（历史独立用法兼容）。 */
    onOpenSub: ((String) -> Unit)? = null,
    /** 落地页「今日安排」行 → 计划 tab（手机 Router.openTodo/openSchedule 的桌面降级：整页跳转）。 */
    onOpenPlan: () -> Unit = {},
    /** 外部要求打开某个会话（搜索结果点中）；消费后回调 [onSessionOpened] 清空。 */
    openSessionId: String? = null,
    onSessionOpened: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val ledger = remember { ChatSessionsLedger(DesktopPaths.dataDir()) }
    // 出图钩子环境命中时**初值**即第一条会话：无头 ImageComposeScene 的 AnimatedContent
    // 弹簧时钟不推进，事后改 sessionId 会冻在落地页首帧（2026-12-20 实测）；初值给对，
    // 首帧直接是对话板。真机/真窗口不设此变量，行为不变。
    var sessionId by remember {
        mutableStateOf(
            if (System.getenv("TABLETSHOT_OPEN_FIRST_SESSION") == "1")
                runCatching { ledger.list().firstOrNull()?.id ?: "" }.getOrDefault("")
            else ""
        )
    }
    // 对话板纸条 nonce：同会话内切换会话也触发一次「从右滑入」轻推（手机 chatNonce 同语义）
    var chatNonce by remember { mutableIntStateOf(0) }

    val lines = remember { mutableStateListOf<ChatLine>() }
    var input by remember { mutableStateOf("") }
    /** 本轮勾选的条目（@引用）：发送时随消息进 system（手机端 v8 勾连语义）。 */
    val linkedChips = remember { mutableStateListOf<LinkedChip>() }
    var running by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // 本回合待落账的 history 条目（RunDone 时统一 append）
    val turnEntries = remember { mutableStateListOf<org.json.JSONObject>() }
    // 本回合工具调用暂存（name → argsJson；assistant tool_calls 条目在落账时组装）
    val pendingToolCalls = remember { mutableStateListOf<Pair<String, String>>() }
    // 本回合用户原文（落账第一条 user 条目）
    var lastUserText by remember { mutableStateOf("") }
    var sessionsTick by remember { mutableStateOf(0) }
    // 上下文面板：最新一轮的 token manifest（ToolLoop 每轮发 Context 事件）
    var contextManifest by remember {
        mutableStateOf<io.github.m0use001.planability.desktop.core.context.ContextBudget.Manifest?>(null)
    }
    var showContext by remember { mutableStateOf(false) }
    // Top6 上下文轮览（手机 ContextEditorScreen 同语义）：非空 = 整页覆盖显示该会话轮分组
    var contextRoundsSession by remember { mutableStateOf<JSONObject?>(null) }
    /** 打开上下文轮览：history 在 store 的 chat_sessions 原记录里（ledger meta 只有标题/pinned）。 */
    fun openContextRounds() {
        contextRoundsSession = wiring.store.live("chat_sessions").firstOrNull {
            it.optString("id") == sessionId
        }
    }
    // 出图钩子 TABLETSHOT_OPEN_CONTEXT_ROUNDS=1：初态直开第一条会话的上下文轮览（初值式）
    LaunchedEffect(Unit) {
        if (System.getenv("TABLETSHOT_OPEN_CONTEXT_ROUNDS") == "1") {
            val first = wiring.store.live("chat_sessions").firstOrNull()
            contextRoundsSession = first
        }
    }
    // 项目详情（第十一批）：非空 = 右板显示该项目详情而非工作台树，返回清空。
    // 出图钩子 TABLETSHOT_OPEN_PROJECT=1：初态直开第一个项目的详情（无头时钟坑同前，初值式）。
    val shotOpenProject = System.getenv("TABLETSHOT_OPEN_PROJECT") == "1"
    var projectDetailId by remember {
        mutableStateOf(
            if (shotOpenProject) runCatching {
                wiring.store.live("projects").firstOrNull()?.optString("id") ?: ""
            }.getOrDefault("") else ""
        )
    }
    val listState = rememberLazyListState()
    val pendingApproval by wiring.approval.pending.collectAsState()

    // 会话列表板当前选中（宽屏两板共用）
    val selectedId = sessionId
    val sessions = remember(sessionsTick) { ledger.list() }

    fun openSession(id: String) {
        sessionId = id
        chatNonce++
        lines.clear()
        turnEntries.clear()
        val seedMsgs = mutableListOf<io.github.m0use001.planability.desktop.core.context.ContextBudget.Message>()
        ledger.historyOf(id).forEach { h ->
            val role = h.optString("role")
            val content = h.optString("content")
            when {
                role == "user" && content.startsWith("[tool results]") -> {
                    lines += ChatLine.System(content.removePrefix("[tool results]").trim())
                    seedMsgs += io.github.m0use001.planability.desktop.core.context.ContextBudget.Message(role = "user", content = content)
                }
                role == "user" -> {
                    lines += ChatLine.User(content)
                    seedMsgs += io.github.m0use001.planability.desktop.core.context.ContextBudget.Message(role = "user", content = content)
                }
                role == "assistant" -> {
                    val calls = h.optJSONArray("tool_calls")
                    if (calls != null) {
                        for (i in 0 until calls.length()) {
                            val f = calls.getJSONObject(i).optJSONObject("function") ?: continue
                            lines += ChatLine.Tool(f.optString("name"), f.optString("arguments"), done = true)
                        }
                        seedMsgs += io.github.m0use001.planability.desktop.core.context.ContextBudget.Message(
                            role = "assistant", content = content, toolCallsJson = calls.toString(),
                        )
                    } else {
                        if (content.isNotBlank()) {
                            lines += ChatLine.Assistant(content)
                            seedMsgs += io.github.m0use001.planability.desktop.core.context.ContextBudget.Message(role = "assistant", content = content)
                        }
                    }
                }
            }
        }
        // 旧会话回填 transcript（幂等：DB 已有就不动）——模型下一轮起看得见前文
        if (seedMsgs.isNotEmpty()) {
            scope.launch { runCatching { wiring.sessionHistory.seedIfEmpty(id, seedMsgs) } }
        }
    }

    fun newSession() {
        sessionId = ledger.create("新会话")
        lines.clear()
        turnEntries.clear()
        sessionsTick++
    }

    /** 项目 ⋮ 菜单「新建对话」（手机 onNewChatIn(pid, 0) 同语义：直接挂到该项目）。 */
    fun newSessionIn(projectId: String) {
        sessionId = ledger.create("新会话", projectId)
        lines.clear()
        turnEntries.clear()
        sessionsTick++
    }

    /** 会话被删（工作台树 ⋮ 菜单）：删的正是当前打开的 → 回落地页。 */
    fun onSessionDeleted(id: String) {
        if (sessionId == id) {
            sessionId = ""
            lines.clear()
            turnEntries.clear()
        }
        sessionsTick++
    }

    suspend fun seedAgent() = wiring.ensureDefaultAgent()

    // 外部打开指定会话（搜索结果点中）：打开后清请求
    LaunchedEffect(openSessionId) {
        val id = openSessionId
        if (id != null) {
            openSession(id)
            onSessionOpened()
        }
    }

    LaunchedEffect(wiring) {
        val agent = seedAgent()
        // 首次进入**停落地页**（手机 InfoCenterScreen 同口径，2026-12-20 用户点名「细分页面还是不对」）：
        // 旧行为启动自动打开最近会话，用户看到的是一块没有板头的空对话板；手机永远先给落地页，
        // 会话由用户从右板/最近会话点开。出图钩子：tabletshot 用 TABLETSHOT_OPEN_FIRST_SESSION=1
        // 打开第一条会话（真机环境不设此变量，行为不受影响）。
        // 钩子环境命中时 sessionId 初值已是第一条会话（见 remember 初值注）；这里只补回放历史
        if (sessionId != "" && lines.isEmpty()) openSession(sessionId)
        // 流式增量：loop.onEvent 桥
        wiring.turnEvents.onEach { ev ->
            when (ev) {
                is ToolLoop.TurnEvent.Text -> appendAssistant(lines, ev.value)
                is ToolLoop.TurnEvent.Reasoning -> appendReasoning(lines, ev.value)
                is ToolLoop.TurnEvent.ToolStarted -> {
                    lines += ChatLine.Tool(ev.name, ev.argsJson, done = false)
                    // 记进回合账（assistant tool_calls 条目在落账时组装）
                    pendingToolCalls.add(ev.name to ev.argsJson)
                }
                is ToolLoop.TurnEvent.ToolFinished -> {
                    finishTool(lines, ev)
                    pendingToolCalls.removeAll { it.first == ev.name && it.second.isNotBlank() }
                    turnEntries += org.json.JSONObject()
                        .put("role", "user")
                        .put("content", "[tool results]\n" + org.json.JSONObject().put("tool", ev.name).put("ok", ev.ok).put("value", ev.text.take(2000)))
                }
                is ToolLoop.TurnEvent.Context -> contextManifest = ev.manifest
                is ToolLoop.TurnEvent.Compacted -> lines += ChatLine.System("上下文已压缩（${ev.tier}，省 ${ev.savedTokens} tokens）")
                is ToolLoop.TurnEvent.Aborted -> lines += ChatLine.System("回合中止：${ev.reason}")
                is ToolLoop.TurnEvent.Done -> { /* 最终文本已在 Text 增量里；RunDone 兜底 */ }
            }
        }.launchIn(this)
        // 队列状态：RunDone 收尾（错误兜底 + 落账）
        wiring.manager.observe.onEach { ev ->
            when (ev) {
                is io.github.m0use001.planability.desktop.core.agents.AgentEvent.RunDone -> {
                    running = false
                    if (!ev.ok) {
                        lines += ChatLine.System("回合失败：${ev.error ?: "未知错误"}")
                    } else if (ev.result.isNullOrBlank() && lines.none { it is ChatLine.Assistant }) {
                        lines += ChatLine.Assistant("(空回应)")
                    }
                    // 落账：本回合 user + assistant(tool_calls) + [tool results]
                    val out = mutableListOf<org.json.JSONObject>()
                    out += org.json.JSONObject().put("role", "user").put("content", lastUserText)
                    if (pendingToolCalls.isNotEmpty()) {
                        val calls = org.json.JSONArray()
                        pendingToolCalls.forEach { (name, args) ->
                            calls.put(org.json.JSONObject()
                                .put("id", "call_" + java.lang.Long.toString(System.nanoTime(), 36))
                                .put("type", "function")
                                .put("function", org.json.JSONObject().put("name", name).put("arguments", args)))
                        }
                        val assistantText = lines.lastOrNull { it is ChatLine.Assistant }?.let { (it as ChatLine.Assistant).text } ?: ""
                        out += org.json.JSONObject().put("role", "assistant").put("content", assistantText).put("tool_calls", calls)
                    } else {
                        val assistantText = lines.lastOrNull { it is ChatLine.Assistant }?.let { (it as ChatLine.Assistant).text } ?: ""
                        if (assistantText.isNotBlank()) {
                            out += org.json.JSONObject().put("role", "assistant").put("content", assistantText)
                        }
                    }
                    out.addAll(turnEntries)
                    ledger.appendHistory(sessionId, out)
                    turnEntries.clear()
                    pendingToolCalls.clear()
                    sessionsTick++
                }
                is io.github.m0use001.planability.desktop.core.agents.AgentEvent.RunStarted -> error = null
                else -> {}
            }
        }.launchIn(this)
        // 「已就绪」行只属于**空会话首入**（手机语义：回放历史不追加状态行——
        // 旧写法在 openSession 之后无条件 +=，把就绪行甩到历史消息尾巴上）
        if (lines.isEmpty()) {
            lines += ChatLine.System("已就绪 · ${if (wiring.localMode) "本地模型" else "远端模型"} · 可用工具 ${runCatching { wiring.executor.registeredNames().size }.getOrDefault(0)} 个")
        }
    }

    /** 统一发送（输入框与卡片回灌共用同一条真链）。 */
    fun send(text: String, linked: List<LinkedRef> = emptyList()) {
        val t = text.trim()
        if (t.isEmpty() || running) return
        lastUserText = t
        input = ""
        if (linked.isNotEmpty()) linkedChips.clear()
        // 落地页发送即建会话（手机同口径：首页输入卡发送才开 session）；带项目胶囊就挂项目——
        // 右板「项目与会话」按此分组并给项目行挂计数（ChatSessionsLedger 可选 project 字段）。
        if (sessionId == "") {
            sessionId = ledger.create(t.take(20), linked.firstOrNull { it.kind == "project" }?.id)
            sessionsTick++
        }
        lines += ChatLine.User(t)
        running = true
        scope.launch {
            runCatching {
                val agent = seedAgent()
                wiring.manager.submitPrimary(agent.id, sessionId, t, linked)
            }.onFailure { running = false; error = it.message }
        }
    }

    /** 卡片留痕写回当前 assistant 消息文本（parse 的 metaOf 据此还原"已回复"态）。 */
    fun trace(marker: String) {
        val idx = lines.indexOfLast { it is ChatLine.Assistant }
        if (idx < 0) return
        val a = lines[idx] as ChatLine.Assistant
        lines[idx] = a.copy(text = a.text + "\n" + marker)
    }

    // ---- 检查点 / 回滚（P2.5；core SessionHistory 真源，Electron M17 同语义）----
    var showCheckpoints by remember { mutableStateOf(false) }
    var checkpointList by remember {
        mutableStateOf<List<io.github.m0use001.planability.desktop.core.agents.SessionHistory.CheckpointInfo>>(emptyList())
    }
    var rewindTarget by remember {
        mutableStateOf<io.github.m0use001.planability.desktop.core.agents.SessionHistory.CheckpointInfo?>(null)
    }
    var checkpointMsg by remember { mutableStateOf<String?>(null) }

    fun refreshCheckpoints() {
        scope.launch {
            runCatching { wiring.sessionHistory.checkpoints(sessionId) }
                .onSuccess { checkpointList = it }
        }
    }

    /** transcript → 账本条目（回滚后账本/界面与 transcript 对齐；tool 消息走 Electron 的 [tool results] 约定）。 */
    fun transcriptToLedgerEntry(m: io.github.m0use001.planability.desktop.core.context.ContextBudget.Message): org.json.JSONObject {
        if (m.role == "tool") {
            return org.json.JSONObject().put("role", "user").put(
                "content",
                "[tool results]\n" + org.json.JSONObject()
                    .put("tool", m.toolName ?: "").put("ok", true).put("value", m.content).toString(),
            )
        }
        val o = org.json.JSONObject().put("role", m.role).put("content", m.content)
        if (m.toolCallsJson != null) o.put("tool_calls", org.json.JSONArray(m.toolCallsJson))
        return o
    }

    fun pushCheckpoint() {
        scope.launch {
            runCatching {
                val label = java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
                wiring.sessionHistory.pushCheckpoint(sessionId, label)
            }.onSuccess { cp ->
                checkpointMsg = "已打检查点 #${cp.seq}（${cp.label}，${cp.turns} 条消息）"
                refreshCheckpoints()
            }.onFailure { checkpointMsg = "打点失败：${it.message}" }
        }
    }

    fun doRewind(cp: io.github.m0use001.planability.desktop.core.agents.SessionHistory.CheckpointInfo) {
        scope.launch {
            runCatching { wiring.sessionHistory.rewindTo(sessionId, cp.seq) }
                .onSuccess { r ->
                    if (r == null) {
                        checkpointMsg = "回滚失败：检查点已不存在"
                    } else {
                        // transcript 已被 core 替换落库；账本与界面跟着对齐
                        val msgs = wiring.sessionHistory.load(sessionId)
                        ledger.replaceHistory(sessionId, msgs.map { transcriptToLedgerEntry(it) })
                        openSession(sessionId)
                        sessionsTick++
                        checkpointMsg = "已回滚到 #${r.seq}（${r.label}）" +
                            if (r.lostTurns > 0) "，之后 ${r.lostTurns} 条消息已丢弃，不可恢复" else "，之后没有消息被丢弃"
                    }
                    rewindTarget = null
                    refreshCheckpoints()
                }
                .onFailure { checkpointMsg = "回滚失败：${it.message}"; rewindTarget = null }
        }
    }

    // 宽屏两板；窄窗单列（会话切换收进板头下拉语义 → 窄窗先给「新建会话」按钮）
    androidx.compose.foundation.layout.BoxWithConstraints(modifier.fillMaxSize()) {
    val size = app.ui.common.winSizeOf(maxWidth)

    if (size.canSplit()) {
        // 手机平板形态（用户 11-21 拍板，勿「纠正」）：**内容板在左、工作台树板在右**。
        // 左板 = ChatWideLayout 三态语义：未开会话是落地页（问候+输入卡+今日安排+最近会话），
        // 开了会话是对话板；右板 380 = 工作台（动作行 + 项目与会话 + 子页入口）。
        app.ui.common.SplitBoards(
            twoPane = true,
            modifier = Modifier.fillMaxSize().boardFrameViewport(),
            detailWidth = app.ui.common.BoardLayout.DetailWidth,
            primary = {
                // 落地页 ↔ 对话板：只推内容板（手机 InfoCenterScreen v70h 同款口径）。
                // targetState 带 sessionId/nonce：同会话内「点另一条会话」也按从右滑入轻推一次
                //（与手机 targetState = Triple(pane, sessionId, nonce) 同语义）。
                androidx.compose.animation.AnimatedContent(
                    targetState = Triple(
                        sessionId != "",
                        if (sessionId != "") sessionId else null,
                        chatNonce,
                    ),
                    transitionSpec = {
                        // 落地→对话 = forward；对话→落地（理论上只有清空会话）= 反向
                        app.ui.common.subPageTransitionSpec(targetState.first)
                    },
                    label = "chat-pane-push",
                    modifier = Modifier.fillMaxSize(),
                ) { (conv, _, _) ->
                    if (!conv) {
                        ChatLandingPane(
                            wiring = wiring, sessions = sessions, onOpen = ::openSession,
                            input = input, onInput = { input = it },
                            onSend = { send(input, linkedChips.map { c -> c.ref }) },
                            running = running, error = error,
                            chips = linkedChips,
                            onAddChip = { linkedChips.add(it) },
                            onChipRemove = { c -> linkedChips.remove(c) },
                            onOpenPlan = onOpenPlan,
                        )
                    } else {
                        androidx.compose.runtime.key(sessionId) {
                            val meta = sessions.firstOrNull { it.id == sessionId }
                            ChatConversationPane(
                                wiring = wiring, lines = lines, listState = listState,
                                input = input, onInput = { input = it },
                                running = running, error = error,
                                chips = linkedChips,
                                onChipAdd = { linkedChips.add(it) },
                                onChipRemove = { linkedChips.remove(it) },
                                onSend = { send(input, linkedChips.map { c -> c.ref }) },
                                onCardSend = { s -> send(s) },
                                onTrace = ::trace,
                                onBack = { sessionId = "" },
                                sessionTitle = meta?.title?.ifBlank { "新对话" } ?: "新对话",
                                pinned = meta?.pinned ?: false,
                                onTogglePin = {
                                    ledger.setPinned(sessionId, !(meta?.pinned ?: false))
                                    sessionsTick++
                                },
                                onRename = { t -> ledger.rename(sessionId, t); sessionsTick++ },
                                onCheckpoints = { showCheckpoints = true; refreshCheckpoints() },
                                onContext = { showContext = true },
                                onContextRounds = ::openContextRounds,
                            )
                        }
                    }
                }
            },
            secondary = {
                // 项目详情用的项目对象：projects 变动极少，简单 remember 即可
                val projects = remember(wiring.store) { wiring.store.live("projects") }
                // 右板 详情⇄工作台树 切换也走子页推入动画（第十四批补齐；手机是抽屉里叠层屏）
                AnimatedContent(
                    targetState = projectDetailId,
                    transitionSpec = { app.ui.common.subPageTransitionSpec(targetState != "") },
                    label = "chat-right-push",
                    modifier = Modifier.fillMaxSize(),
                ) { detailId ->
                    val detailProject = projects.firstOrNull { it.optString("id") == detailId }
                    if (detailId != "" && detailProject != null) {
                        ProjectDetailPane(
                            project = detailProject,
                            sessions = sessions,
                            onBack = { projectDetailId = "" },
                            onOpenSession = { projectDetailId = ""; openSession(it) },
                        )
                    } else WorkbenchTreePane(
                        sessions = sessions, selectedId = selectedId,
                        onOpen = ::openSession, onNew = ::newSession,
                        onNewIn = ::newSessionIn,
                        onSessionDeleted = ::onSessionDeleted,
                        onSessionsChanged = { sessionsTick++ },
                        store = wiring.store,
                        ledger = ledger,
                        dataDir = wiring.dataDir,
                        onOpenSub = onOpenSub,
                        onProjectDetail = { projectDetailId = it },
                    )
                }
            },
        )
    } else {
        Column(modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("AI 工作台", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = { showCheckpoints = true; refreshCheckpoints() }) { Text("检查点") }
                TextButton(onClick = { showContext = true }) { Text("上下文") }
                TextButton(onClick = ::newSession) { Text("新建会话") }
            }
            ChatConversationPane(
                wiring = wiring, lines = lines, listState = listState,
                input = input, onInput = { input = it },
                running = running, error = error,
                chips = linkedChips,
                onChipAdd = { linkedChips.add(it) },
                onChipRemove = { linkedChips.remove(it) },
                onSend = { send(input, linkedChips.map { c -> c.ref }) },
                onCardSend = { s -> send(s) },
                onTrace = ::trace,
                onBack = {},
                sessionTitle = sessions.firstOrNull { it.id == sessionId }?.title?.ifBlank { "新对话" }
                    ?: "新对话",
                pinned = sessions.firstOrNull { it.id == sessionId }?.pinned ?: false,
                onTogglePin = {
                    ledger.setPinned(sessionId, !(sessions.firstOrNull { it.id == sessionId }?.pinned ?: false))
                    sessionsTick++
                },
                onRename = { t -> ledger.rename(sessionId, t); sessionsTick++ },
                onCheckpoints = { showCheckpoints = true; refreshCheckpoints() },
                onContext = { showContext = true },
                onContextRounds = ::openContextRounds,
            )
        }
    }

    pendingApproval?.let { req ->
        ApprovalDialog(req, onDecision = { wiring.approval.respond(it) })
    }

    // 上下文面板（手机端 ContextPanelSheet 口径）：逐项 token 明细 + 开关（下一轮生效）
    // 上下文轮览覆盖层（Top6：手机 ContextEditorScreen 同语义，按轮+token+选区；压缩无数据链不摆）
    contextRoundsSession?.let { rec ->
        androidx.compose.animation.AnimatedContent(
            targetState = rec,
            transitionSpec = { app.ui.common.subPageTransitionSpec(true) },
            label = "context-rounds-push",
            modifier = Modifier.fillMaxSize(),
        ) { r ->
            ContextRoundsPane(r, Modifier.fillMaxSize(), onBack = { contextRoundsSession = null })
        }
    }

    if (showContext) {
        val m = contextManifest
        androidx.compose.material3.AlertDialog(modifier = Modifier.motionEnter(),
            onDismissRequest = { showContext = false },
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("上下文", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.weight(1f))
                    Text(
                        m?.let { "≈ ${it.total} tokens" } ?: "尚未生成",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "个人上下文每次请求注入，可逐项关闭（下一轮生效）。以下为最近一轮载荷，不含工具定义。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (m == null) Text("发一条消息后显示明细", style = MaterialTheme.typography.bodySmall)
                    m?.rows?.forEach { row ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.weight(1f)) {
                                Text(row.label, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    if (row.compacted) "已压缩" else "≈ ${row.tokens} tokens · ${(row.share * 100).toInt()}%",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            androidx.compose.material3.Switch(
                                checked = row.enabled,
                                onCheckedChange = { on ->
                                    wiring.loop.contextToggles[row.key] = on
                                    // 面板立即反映选择（下一次请求才真正生效）
                                    contextManifest = contextManifest?.copy(
                                        rows = contextManifest!!.rows.map {
                                            if (it.key == row.key) it.copy(enabled = on) else it
                                        }
                                    )
                                },
                            )
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showContext = false }) { Text("完成") } },
        )
    }

    // 检查点面板：打点 + 列表 + 回滚（回滚 danger——Electron 同款语义，之后的轮次不可恢复）
    if (showCheckpoints) {
        androidx.compose.material3.AlertDialog(modifier = Modifier.motionEnter(),
            onDismissRequest = { showCheckpoints = false },
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("检查点", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.weight(1f))
                    Text(
                        "保留最近 ${io.github.m0use001.planability.desktop.core.agents.SessionHistory.LIMIT} 个",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    checkpointMsg?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                    Text(
                        "打一个检查点=快照当前会话记录；回滚把会话恢复到那一刻，之后的消息不可恢复。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (checkpointList.isEmpty() && checkpointMsg == null) {
                        Text("还没有检查点。先打一个，之后就能回滚到这里。", style = MaterialTheme.typography.bodySmall)
                    }
                    checkpointList.forEach { cp ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "#${cp.seq}  ${cp.label}  ${cp.turns} 条消息",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    java.time.Instant.ofEpochMilli(cp.at)
                                        .atZone(java.time.ZoneId.systemDefault())
                                        .format(java.time.format.DateTimeFormatter.ofPattern("M-d HH:mm:ss")),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(onClick = { rewindTarget = cp }) { Text("回滚") }
                        }
                        app.ui.common.BoardRowDivider()
                    }
                }
            },
            confirmButton = { TextButton(onClick = ::pushCheckpoint) { Text("打检查点") } },
            dismissButton = { TextButton(onClick = { showCheckpoints = false }) { Text("关闭") } },
        )
    }
    rewindTarget?.let { cp ->
        androidx.compose.material3.AlertDialog(modifier = Modifier.motionEnter(),
            onDismissRequest = { rewindTarget = null },
            title = { Text("回滚到检查点 #${cp.seq}？", fontWeight = FontWeight.SemiBold) },
            text = { Text("该检查点之后的对话都会被丢弃，不可恢复。已写入的数据不随之删除（可用对应工具的撤销）。") },
            confirmButton = { TextButton(onClick = { doRewind(cp) }) { Text("回滚") } },
            dismissButton = { TextButton(onClick = { rewindTarget = null }) { Text("取消") } },
        )
    }

    // 流式跟随：有新行就贴底（与手机端 autoFollow 同款纪律）
    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) listState.animateScrollToItem(lines.size - 1)
    }
    }
}

/** 会话板本体：内容列限宽 880dp + 输入区（窄窗/宽屏共用一份）。 */
@Composable
private fun ChatConversationPane(
    wiring: ShellWiring,
    lines: MutableList<ChatLine>,
    listState: androidx.compose.foundation.lazy.LazyListState,
    input: String,
    onInput: (String) -> Unit,
    running: Boolean,
    error: String?,
    onSend: () -> Unit,
    /** 已勾选的条目（@引用）：显示为输入框上方的 chip，点一下即移除。 */
    chips: List<LinkedChip>,
    onChipAdd: (LinkedChip) -> Unit,
    onChipRemove: (LinkedChip) -> Unit,
    /** 卡片「发送回答/创建请求/转待办」回灌进真链（与输入框同一条路）。 */
    onCardSend: (String) -> Unit,
    /** 卡片留痕行（[qa-result] 等）写回当前 assistant 消息文本，用于状态还原。 */
    onTrace: (String) -> Unit,
    /** 板头返回落地页（手机同构：← 回信息页落地）。 */
    onBack: () -> Unit,
    /** 板头标题（会话名）。 */
    sessionTitle: String,
    /** 板头 ⋮ 的置顶态与动作。 */
    pinned: Boolean,
    onTogglePin: () -> Unit,
    onRename: (String) -> Unit,
    onCheckpoints: () -> Unit,
    /** 上下文面板（右板「详细设置」下钻后收进 ⋮ 菜单：手机右板底部没有这行，但桌面真能力不能丢）。 */
    onContext: () -> Unit,
    /** 上下文轮览（Top6：手机 ContextEditorScreen 同语义，按轮分组+token+连续选区）。 */
    onContextRounds: () -> Unit,
) {
    // ---- @勾选（手机端 v8 勾连语义）----
    // 末尾出现 @ 时打开候选，@ 后可继续打字过滤；选中条目 → 加成 chip 并从输入框摘掉 @词。
    // 候选读的是真库（磁盘 IO）——必须放 IO 线程，别卡 UI。
    var atQuery by remember { mutableStateOf<String?>(null) }
    var candidates by remember { mutableStateOf<List<LinkedChip>>(emptyList()) }
    /** 键盘当前选中的候选下标（↑↓ 移动，Enter 确认）——鼠标之外必须能选，否则无指针设备用不了。 */
    var selectedIdx by remember { mutableStateOf(0) }
    val candidateListState = rememberLazyListState()

    fun handleInput(next: String) {
        onInput(next)
        atQuery = linkedAtQuery(next)
        selectedIdx = 0
    }

    /** 选中一条候选 → 加成 chip，并把输入框里的 @词摘掉（其余文字保留）。 */
    fun pickCandidate(c: LinkedChip) {
        onChipAdd(c)
        onInput(linkedAtStrip(input))
        atQuery = null
        candidates = emptyList()
        selectedIdx = 0
    }

    LaunchedEffect(atQuery) {
        val q = atQuery
        candidates = if (q == null) emptyList() else withContext(Dispatchers.IO) {
            searchLinkedCandidates(wiring.store, q)
        }
    }

    // 键盘选中的候选要跟着滚进可视区（长列表时否则选到看不见的行）
    LaunchedEffect(selectedIdx, candidates.size) {
        if (candidates.isNotEmpty()) {
            candidateListState.scrollToItem(selectedIdx.coerceIn(0, candidates.size - 1))
        }
    }

    Column(Modifier.fillMaxSize()) {
        // 对话板头（手机 InfoCenterScreen 同构，2026-12-20 真机取证）：返回 + 标题 + ⋮（重命名/置顶/检查点）。
        // 旧桌面版对话板**没有板头**——用户截图里那块「空板」就是缺了它。
        var menu by remember { mutableStateOf(false) }
        var renaming by remember { mutableStateOf(false) }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            IconButton(onClick = onBack, modifier = Modifier.pressScale()) {
                Icon(Icons.Rounded.ArrowBack, "返回落地页")
            }
            Text(
                sessionTitle,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, "会话菜单") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("重命名") }, onClick = { menu = false; renaming = true })
                    DropdownMenuItem(
                        text = { Text(if (pinned) "取消置顶" else "置顶") },
                        onClick = { menu = false; onTogglePin() },
                    )
                    DropdownMenuItem(
                        text = { Text("检查点") },
                        onClick = { menu = false; onCheckpoints() },
                    )
                    DropdownMenuItem(
                        text = { Text("上下文轮览") },
                        onClick = { menu = false; onContextRounds() },
                    )
                    DropdownMenuItem(
                        text = { Text("注入项开关") },
                        onClick = { menu = false; onContext() },
                    )
                }
            }
        }
        if (renaming) {
            var draft by remember { mutableStateOf(sessionTitle) }
            AlertDialog(modifier = Modifier.motionEnter(),
                onDismissRequest = { renaming = false },
                title = { Text("重命名会话", fontWeight = FontWeight.SemiBold) },
                text = {
                    OutlinedTextField(
                        value = draft, onValueChange = { draft = it },
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
                confirmButton = {
                    TextButton(onClick = { renaming = false; onRename(draft.trim().ifBlank { sessionTitle }) }) {
                        Text("好")
                    }
                },
                dismissButton = { TextButton(onClick = { renaming = false }) { Text("取消") } },
            )
        }
        // 内容列 880：限宽上提的消息列表（气泡/工具行共用一条左右基线，手机端铁律直译）
        // 空态占位**必须和列表同一个作用域**：旧写法占位 Text 与 LazyColumn 是 Box 兄弟节点，
        // lines 作为参数（MutableList 静态类型）的 isEmpty 读取在 AnimatedContent 子树里失效
        // 不可靠——2026-12-20 出图实锤：历史回放后占位残影叠在第一条消息上。
        // 改成 LazyColumn 首个 item：与 items(lines) 同一数据源、同一次内容构建，永不打架。
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().widthIn(max = 880.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 8.dp, horizontal = 12.dp),
            ) {
                if (lines.isEmpty()) {
                    // 空会话不再是一块无从解释的黑板：给一句真话占位（手机空会话同语义）
                    item(key = "empty-hint") {
                        Text(
                            "说点什么，就开始这段对话",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth().padding(top = 40.dp),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        )
                    }
                }
                items(lines) { line ->
                    when (line) {
                        is ChatLine.User -> RightBubble(line.text)
                        is ChatLine.Assistant -> {
                            // P2.5：正文解析成 文本段/组件卡，四卡就地交互（未闭合围栏等止损见 ChatComp.parse）
                            val segs = remember(line.text) { ChatComp.parse(line.text) }
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                segs.forEach { seg ->
                                    when (seg) {
                                        // 手机 assistant 正文是**纯文本**（无气泡底，真机 2026-12-20 取证）；
                                        // 桌面旧版 surfaceContainerHigh 气泡是自己脑补的形态
                                        is ChatSegment.Md -> if (seg.text.isNotBlank()) Text(
                                            seg.text, style = MaterialTheme.typography.bodyMedium,
                                        )
                                        is ChatSegment.Card -> ChatCard(seg, line.text, onCardSend, onTrace)
                                        is ChatSegment.RawCard -> Text(
                                            "〔${seg.type} 原文卡〕", style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                // 手机 assistant 消息尾部动作行：桌面先接复制（真剪贴板）；重新生成等假动作不摆
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    TextButton(onClick = { copyToClipboard(line.text) }) {
                                        Text("复制", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                        // 思考流：手机折叠成元行；桌面显示为 muted 小字行
                        is ChatLine.Reasoning -> Text(
                            "💡 " + line.text,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                            is ChatLine.Tool -> if (!line.done) LiveToolRow(line) else ToolCard(line)
                        is ChatLine.System -> Text(
                            line.text,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 12.dp)) }

        // @候选面板：记忆/技能、待办、日程、笔记（手机端勾连的桌面化）
        if (atQuery != null && candidates.isNotEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            ) {
                LazyColumn(
                    state = candidateListState,
                    modifier = Modifier.heightIn(max = 240.dp).padding(vertical = 4.dp),
                ) {
                    itemsIndexed(candidates.take(LINKED_CANDIDATE_LIMIT)) { idx, c ->
                        Row(
                            Modifier.fillMaxWidth()
                                .background(
                                    if (idx == selectedIdx) MaterialTheme.colorScheme.surfaceContainerHighest
                                    else Color.Transparent,
                                )
                                .pressScale()
                                .clickable { pickCandidate(c) }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                c.label, style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (candidates.size > LINKED_CANDIDATE_LIMIT) {
                        item {
                            Text(
                                "还有 ${candidates.size - LINKED_CANDIDATE_LIMIT} 条，继续输入关键词过滤（↑↓ 选择，Enter 确认）",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
        }

        // 已勾选的条目：点 chip 即移除（发送时随消息进 system）
        if (chips.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                chips.forEach { c ->
                    AssistChip(
                        onClick = { onChipRemove(c) },
                        label = {
                            Text(c.label + " ×", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                    )
                }
            }
        }

        // 输入卡（手机对话板底卡同构，真机 2026-12-20 取证）：圆角卡 + 拖拽把手 +
        // 无边框输入框 + 底行（左：项目/模型胶囊；右：+ 附件与圆形发送）。
        // 旧桌面版是「裸工具排 + 描边输入框 + 方按钮」三件套散在板底，与手机差得最远。
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            ),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Column(
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Box(
                        Modifier.width(40.dp).height(4.dp).clip(CircleShape)
                            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)),
                    )
                }
                OutlinedTextField(
                    value = input,
                    onValueChange = ::handleInput,
                    modifier = Modifier.fillMaxWidth().onPreviewKeyEvent { ev ->
                        // 候选面板开着时：↑↓ 移动选中、Enter 确认、Esc 关闭。
                        // 方向键在 preview 里**裸键也截获**（Enter 同路实测收得到）；
                        // 面板关着时一律放行，输入框光标行为不受影响。
                        val open = atQuery != null && candidates.isNotEmpty()
                        if (!open || ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (ev.key) {
                            Key.Enter -> { candidates.getOrNull(selectedIdx)?.let { pickCandidate(it) }; true }
                            Key.Escape -> { atQuery = null; candidates = emptyList(); true }
                            else -> {
                                val d = arrowDelta(ev.key)
                                if (d == 0) false
                                else {
                                    selectedIdx = (selectedIdx + d + candidates.size) % candidates.size
                                    true
                                }
                            }
                        }
                    },
                    placeholder = { Text("输入消息…（@ 勾选条目，↑↓ 选择，Enter 确认）") },
                    maxLines = 4,
                    colors = borderlessFieldColors(),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val data = rememberComposerData(wiring.store)
                    val pickedProject =
                        chips.firstOrNull { it.ref.kind == "project" }?.label?.removePrefix("项目·")
                    ProjectPicker(data, pickedProject, onChipAdd)
                    ModelPicker(data, onRefreshModels = { wiring.fetchModelCatalog() })
                    Spacer(Modifier.weight(1f))
                    AttachmentPicker(onChipAdd, asIcon = true)
                    androidx.compose.material3.FilledIconButton(
                        onClick = onSend, enabled = !running, modifier = Modifier.pressScale(),
                    ) { Icon(Icons.Rounded.Send, "发送") }
                }
            }
        }
    }
}

/** 无边框输入框（手机输入卡内嵌文本域同口径：去描边去容器底色）。 */
@Composable
private fun borderlessFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = Color.Transparent,
    unfocusedBorderColor = Color.Transparent,
    disabledBorderColor = Color.Transparent,
    focusedContainerColor = Color.Transparent,
    unfocusedContainerColor = Color.Transparent,
    disabledContainerColor = Color.Transparent,
)

/** 复制动作行（手机 assistant 消息尾动作）：真系统剪贴板。 */
private fun copyToClipboard(text: String): Boolean = runCatching {
    java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(
        java.awt.datatransfer.StringSelection(text), null,
    )
}.isSuccess

/**
 * 一条被勾选的条目（@引用）：[ref] 供 core 解析注入，[label] 供输入框上方的 chip 显示。
 * 手机端 v8「@勾连引用」的桌面化——用户把材料显式递进对话，而不是指望模型自己去检索。
 */
data class LinkedChip(val ref: LinkedRef, val label: String)

/** @候选一次最多展示多少条（真实库里 todo/note 常有几十条，超过部分提示加关键词）。 */
private const val LINKED_CANDIDATE_LIMIT = 50

/**
 * 方向键识别：返回 +1 / -1 / 0（不匹配）。
 *
 * zh-CN Windows 上 skiko 把方向键报成**本地化键名**（2026-12-12 插桩实测「向下箭头」），
 * 打包值不等于 [Key.DirectionDown] 常量——`ev.key == Key.DirectionDown` 在中文系统恒不命中，
 * 候选面板键盘导航整条哑掉（placeholder 承诺 ↑↓ 就是谎报）。
 * 三重匹配兜住：常量相等 / keyCode 相等 / 本地化名后缀；其他 locale 走前两条。
 * 键名与 keyCode 做成带默认值的参数，测试才能造出中文键名的形状（Key 无公开工厂）。
 */
internal fun arrowDelta(key: Key, name: String = key.toString(), keyCode: Long = key.keyCode): Int = when {
    key == Key.DirectionDown || keyCode == Key.DirectionDown.keyCode -> 1
    key == Key.DirectionUp || keyCode == Key.DirectionUp.keyCode -> -1
    name.endsWith("向下箭头") -> 1
    name.endsWith("向上箭头") -> -1
    else -> 0
}

/**
 * 输入框里末尾的 @词（手机端 v8 勾连语义的桌面化）：`@` 必须在行首或空白后，
 * 其后到行尾为过滤词——`a@b` 这种不触发（免得邮箱/路径误开面板）。
 * 返回 null = 没有 @ 词（面板关闭）。
 */
internal fun linkedAtQuery(text: String): String? =
    Regex("(?:^|\\s)@([^\\s@]*)$").find(text)?.groupValues?.get(1)

/** 把输入框末尾的 @词摘掉（选中候选后调用），其余文字保留。 */
internal fun linkedAtStrip(text: String): String =
    Regex("(?:^|\\s)@([^\\s@]*)$").replace(text, "")

/**
 * @候选检索：记忆/技能、待办、日程、笔记（手机端勾连的桌面化）。
 * skill 不是独立集合，是 memories 的一种 type=skill——统一用 kind=memory，由 core 按实际 type 定标签。
 */
internal fun searchLinkedCandidates(store: JsonStore, query: String): List<LinkedChip> {
    val q = query.trim().lowercase()
    fun hit(vararg texts: String): Boolean =
        q.isEmpty() || texts.any { it.lowercase().contains(q) }
    val out = mutableListOf<LinkedChip>()
    store.live("memories").forEach { m ->
        val name = m.optString("name")
        if (hit(name, m.optString("body"))) {
            val tag = if (m.optString("type") == "skill") "技能·" else "记忆·"
            out += LinkedChip(LinkedRef("memory", m.optString("id"), name), tag + name)
        }
    }
    store.live("todos").forEach { t ->
        val title = t.optString("title")
        if (hit(title)) out += LinkedChip(LinkedRef("todo", t.optString("id"), title), "待办·" + title)
    }
    store.live("schedules").forEach { s ->
        val title = s.optString("title")
        if (hit(title)) out += LinkedChip(LinkedRef("schedule", s.optString("id"), title), "日程·" + title)
    }
    store.live("notes").forEach { n ->
        val title = n.optString("title")
        if (hit(title, n.optString("content"))) out += LinkedChip(LinkedRef("note", n.optString("id"), title), "笔记·" + title)
    }
    return out
}

private fun contractCount(): Int =
    runCatching { io.github.m0use001.planability.desktop.core.tools.ToolCatalog.all().size }.getOrDefault(0)

/** 工具中文标签（手机端 ui/info/ChatScreen.kt toolLabel 核心子集；未收录的原样返回）。 */
fun toolLabel(tool: String): String = when (tool) {
    "qa" -> "追问"; "plan" -> "出方案"; "schedule" -> "排日程"; "checklist" -> "出清单"
    "now" -> "查时间"; "schedule_query" -> "查日程"; "schedule_create" -> "建日程"
    "schedule_delete" -> "删日程"; "todo_query" -> "查待办"; "todo_create" -> "建待办"
    "todo_edit" -> "改待办"; "todo_complete" -> "打卡"; "todo_delete" -> "删待办"
    "note_create" -> "写笔记"; "memory_search" -> "查记忆"; "memory_add" -> "记记忆"
    "ask_expert" -> "智能体协作"; "deep_plan" -> "深度规划"
    "web_fetch" -> "联网抓取"; "web_search" -> "联网搜索"; "web_extract" -> "网页正文提取"
    "file_read" -> "读取文件"; "file_read_image" -> "查看图片"; "file_write_document" -> "写文档"
    "data_history" -> "查数据历史"
    else -> tool
}

/** 实时秒：按当前时间算（切后台不漂——手机端 2026-11-11 真机铁律）。 */
fun elapsedSeconds(startedAt: Long, now: Long = java.lang.System.currentTimeMillis()): Long =
    ((now - startedAt) / 1000L).coerceAtLeast(0L)

/** 工具运行活行（手机端 LiveToolRow 直译）：加载动画 + 中文标签 + 实时秒。 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LiveToolRow(line: ChatLine.Tool) {
    // tick 只用于每秒重组；秒数由当前时间算，不累加（写而不读的 State 会冻死）
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(line.startedAt) {
        while (true) {
            delay(1000)
            tick++
        }
    }
    @Suppress("UNUSED_VARIABLE") val used = tick
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        androidx.compose.material3.LoadingIndicator(
            Modifier.size(14.dp), color = MaterialTheme.colorScheme.primary
        )
        Spacer(Modifier.width(6.dp))
        Text(
            "⚙ ${toolLabel(line.name)} · ${elapsedSeconds(line.startedAt)} 秒",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

// ---------------- 行模型 ----------------

sealed interface ChatLine {
    data class User(val text: String) : ChatLine
    data class Assistant(val text: String) : ChatLine
    data class Reasoning(val text: String) : ChatLine
    data class Tool(
        val name: String, val args: String, val done: Boolean, val ok: Boolean = true,
        val summary: String = "",
        /** 开始时刻（活行实时秒从这里算，不能用累加 tick——切后台会漂）。 */
        val startedAt: Long = java.lang.System.currentTimeMillis(),
    ) : ChatLine
    data class System(val text: String) : ChatLine
}

private fun appendAssistant(lines: MutableList<ChatLine>, delta: String) {
    if (delta.isEmpty()) return
    val last = lines.lastOrNull()
    if (last is ChatLine.Assistant) lines[lines.lastIndex] = ChatLine.Assistant(last.text + delta)
    else lines += ChatLine.Assistant(delta)
}

private fun appendReasoning(lines: MutableList<ChatLine>, delta: String) {
    if (delta.isEmpty()) return
    val last = lines.lastOrNull()
    if (last is ChatLine.Reasoning) lines[lines.lastIndex] = ChatLine.Reasoning(last.text + delta)
    else lines += ChatLine.Reasoning(delta)
}

private fun finishTool(lines: MutableList<ChatLine>, ev: ToolLoop.TurnEvent.ToolFinished) {
    val idx = lines.indexOfLast { it is ChatLine.Tool && it.name == ev.name && !it.done }
    if (idx >= 0) {
        val t = lines[idx] as ChatLine.Tool
        lines[idx] = t.copy(done = true, ok = ev.ok, summary = ev.text.take(120))
    } else {
        lines += ChatLine.Tool(ev.name, "", done = true, ok = ev.ok, summary = ev.text.take(120))
    }
}

// ---------------- 展示件 ----------------

@Composable
private fun RightBubble(text: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Bubble(
            text, MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimary,
            shape = RoundedCornerShape(16.dp, 4.dp, 16.dp, 16.dp),
        )
    }
}


@Composable
private fun Bubble(text: String, bg: Color, fg: Color, shape: RoundedCornerShape) {
    Text(
        text,
        color = fg,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier
            .widthIn(max = 620.dp)
            .clip(shape)
            .background(bg)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    )
}

@Composable
private fun ToolCard(line: ChatLine.Tool) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
    ) {
        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    when {
                        !line.done -> "⏳"
                        line.ok -> "✅"
                        else -> "❌"
                    },
                    style = MaterialTheme.typography.labelMedium,
                )
                Text(line.name, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (line.args.isNotBlank()) Text(
                line.args.take(200),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3, overflow = TextOverflow.Ellipsis,
            )
            if (line.done && line.summary.isNotBlank()) Text(
                line.summary,
                style = MaterialTheme.typography.bodySmall,
                color = if (line.ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                maxLines = 4, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ApprovalDialog(req: ToolExecutor.ApprovalRequest, onDecision: (ToolExecutor.Decision) -> Unit) {
    AlertDialog(modifier = Modifier.motionEnter(),
        onDismissRequest = { onDecision(ToolExecutor.Decision.DENY) },
        title = {
            Text(
                if (req.danger) "⚠ 危险操作确认" else "需要你的确认",
                color = if (req.danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(req.title, style = MaterialTheme.typography.titleSmall)
                Text(req.preview, style = MaterialTheme.typography.bodySmall)
                Text("工具：${req.tool}", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            Row {
                TextButton({ onDecision(ToolExecutor.Decision.ALLOW_ONCE) }) { Text("允许一次") }
                TextButton({ onDecision(ToolExecutor.Decision.ALLOW_SESSION) }) { Text("本会话总是") }
                TextButton({ onDecision(ToolExecutor.Decision.DENY) }) { Text("拒绝") }
            }
        },
        dismissButton = {},
    )
}

/** 今日安排数据（手机 InfoTodayPlanPanel 同口径：schedules 命中今天 + todos 今天未完成）。 */
private class TodayPlan(val schedules: List<Pair<String, String>>, val todos: List<Pair<String, String>>)

/**
 * 落地页「今日安排」的真数据源（store.live schedules/todos，observe 热更新）。
 * 日期命中同时认 ISO（`yyyy-MM-dd`，startIso 前 10 位）与紧凑式（`yyyy-M-d`，naturalKey 同形）。
 */
@Composable
private fun rememberTodayPlan(store: JsonStore): TodayPlan {
    var plan by remember { mutableStateOf(TodayPlan(emptyList(), emptyList())) }
    LaunchedEffect(store) {
        fun reload() {
            val now = java.time.LocalDate.now()
            val iso = now.toString()
            val compact = "${now.year}-${now.monthValue}-${now.dayOfMonth}"
            val sch = store.live("schedules")
                .filter {
                    it.optString("date") in setOf(iso, compact) ||
                        it.optString("startIso").take(10) == iso
                }
                .sortedBy { it.optString("startIso").ifBlank { it.optString("date") } }
                .map { e ->
                    e.optString("startIso").drop(11).take(5).ifBlank { e.optString("time") } to
                        e.optString("title")
                }
            val todo = store.live("todos")
                .filter { it.optString("date") in setOf(iso, compact) && it.optString("status") != "done" }
                .map { e -> e.optString("title") to e.optString("time") }
            plan = TodayPlan(sch, todo)
        }
        reload()
        store.observe.collect { reload() }
    }
    return plan
}

/**
 * 信息 tab 左板**落地页**（手机 InfoCenterScreen 宽屏 Home 同构，2026-12-20 真机 + 源码对账）：
 * 问候 + 副行 → 输入卡（项目行/描边输入域/图标排/勾连胶囊/Tune 摘要+发送）→ 今日安排卡 → 最近会话卡。
 *
 * 手机图标排里的图片/悬浮窗/麦克风/权限档是 Android 独有或桌面未接的能力 → 不摆假图标；
 * 附件/技能是桌面真通道，保留。
 */
@Composable
private fun ChatLandingPane(
    wiring: ShellWiring,
    sessions: List<ChatSessionsLedger.Meta>,
    onOpen: (String) -> Unit,
    input: String,
    onInput: (String) -> Unit,
    onSend: () -> Unit,
    running: Boolean,
    error: String?,
    chips: List<LinkedChip>,
    onAddChip: (LinkedChip) -> Unit,
    onChipRemove: (LinkedChip) -> Unit,
    onOpenPlan: () -> Unit,
) {
    val data = rememberComposerData(wiring.store)
    val today = rememberTodayPlan(wiring.store)
    val pickedProject =
        chips.firstOrNull { it.ref.kind == "project" }?.label?.removePrefix("项目·")
    // 问候语与手机 ChatComponents.greetingText 逐字同源（2026-12-20 源码对账）
    val hour = java.time.LocalTime.now().hour
    val greeting = when {
        hour in 5..10 -> "早上好，今天从哪开始？"
        hour in 11..12 -> "中午好，上午进展如何？"
        hour in 13..17 -> "下午好，继续推进"
        hour in 18..22 -> "晚上好呀，今天辛苦啦"
        else -> "夜深了，早点休息"
    }
    Column(
        Modifier.fillMaxSize().widthIn(max = 920.dp)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
        // 手机落地页问候是**左对齐**（真机 2026-12-20 取证）；桌面旧版居中是自己脑补
        horizontalAlignment = Alignment.Start,
    ) {
        Text(greeting, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text(
            java.time.LocalDate.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("M月d日")) + " · 工作台已就绪",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp),
        )
        Spacer(Modifier.height(16.dp))
        // 输入卡（手机 InfoCenterScreen 落地卡同构，2026-12-20 真机 + 源码对账）：
        // 项目行 → **描边**输入域（14dp 圆角、3~6 行）→ 图标排（附件/技能 + 勾连胶囊横滚）→
        // 底行 Tune 摘要 + 发送。底色 surfaceContainer（手机同值；板底 Low 时拉开一档）。
        Card(
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(14.dp)) {
                ProjectPicker(data, pickedProject, onAddChip, asRow = true)
                OutlinedTextField(
                    value = input,
                    onValueChange = onInput,
                    placeholder = { Text("向工作台提问…（/ 快捷菜单 · @ 勾连）") },
                    minLines = 3,
                    maxLines = 6,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    AttachmentPicker(onAddChip, asIcon = true)
                    SkillPicker(data, chips.any { it.ref.kind == "skill" }, onAddChip, asIcon = true)
                    Spacer(Modifier.width(8.dp))
                    // 勾连胶囊在图标行内横滚（手机同构：secondaryContainer 小胶囊 + × 移除）
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f, fill = false).horizontalScroll(rememberScrollState()),
                    ) {
                        chips.forEach { c ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.secondaryContainer)
                                    .clickable { onChipRemove(c) }
                                    .padding(horizontal = 6.dp, vertical = 3.dp),
                            ) {
                                Text(
                                    "@" + c.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.width(3.dp))
                                Icon(
                                    Icons.Rounded.Close, "移除", Modifier.size(11.dp),
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                            }
                            Spacer(Modifier.width(6.dp))
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(end = 4.dp),
                ) {
                    ModelPicker(
                        data, modifier = Modifier.weight(1f), asSummaryRow = true,
                        onRefreshModels = { wiring.fetchModelCatalog() },
                    )
                    Spacer(Modifier.width(8.dp))
                    androidx.compose.material3.Button(
                        onClick = onSend,
                        enabled = !running && input.isNotBlank(),
                    ) { Text(if (running) "运行中…" else "发送") }
                }
            }
        }
        if (error != null) {
            Spacer(Modifier.height(8.dp))
            Text(error, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.height(16.dp))
        // 今日安排卡（手机宽屏首页**有**这一节——InfoHomePanels.InfoTodayPlanPanel 同构；
        // 上一批误信「手机没有」删掉是错的，2026-12-20 真机 + 源码双证翻正）。空则整卡不渲染。
        if (today.schedules.isNotEmpty() || today.todos.isNotEmpty()) {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp)) {
                    Text(
                        "今日安排",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(8.dp))
                    today.schedules.forEach { (time, title) ->
                        Row(
                            verticalAlignment = Alignment.Top,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onOpenPlan() }
                                .padding(vertical = 6.dp, horizontal = 4.dp),
                        ) {
                            Text(
                                time,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.width(46.dp),
                            )
                            Text(
                                title,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    today.todos.forEach { (title, time) ->
                        Row(
                            verticalAlignment = Alignment.Top,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onOpenPlan() }
                                .padding(vertical = 6.dp, horizontal = 4.dp),
                        ) {
                            Icon(
                                Icons.Rounded.FiberManualRecord, null, Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                title,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (time.isNotBlank()) {
                                Text(
                                    time,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
        // 最近会话卡（手机 InfoRecentSessionsPanel 同构：卡 + 标题 + 绿点行；空则不渲染）
        if (sessions.isNotEmpty()) {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp)) {
                    Text(
                        "最近会话",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(8.dp))
                    sessions.take(6).forEach { s ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onOpen(s.id) }
                                .padding(vertical = 7.dp, horizontal = 4.dp),
                        ) {
                            Box(
                                Modifier.size(8.dp).clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary),
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                s.title.ifBlank { "新对话" },
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** 相对时间（手机 ChatScreen.relTime 逐字同源：刚刚 / N 分钟前 / N 小时前 / 昨天 / M/d）。 */
fun treeRelTime(millis: Long, now: Long = System.currentTimeMillis()): String {
    val m = (now - millis) / 60000
    return when {
        m < 1 -> "刚刚"
        m < 60 -> "$m 分钟前"
        m < 60 * 24 -> "${m / 60} 小时前"
        m < 60 * 48 -> "昨天"
        else -> java.time.Instant.ofEpochMilli(millis)
            .atZone(java.time.ZoneId.systemDefault()).toLocalDate()
            .format(java.time.format.DateTimeFormatter.ofPattern("M/d"))
    }
}

/** 项目在 library/ 下的目录名（与 LibraryFsTools.projectDir 同口径：空白→_global，分隔符/.. 清洗）。 */
fun projectDirName(project: String): String {
    val p = project.trim().ifBlank { "全局" }
    val safe = p.replace(Regex("""[\\/]"""), "_").replace("..", "_")
    return if (safe == "全局" || safe.equals("global", true)) "_global" else safe
}

/** 项目文件数（手机「项目数据 → 项目文件」leaf 的计数；桌面 = dataDir/library/<项目目录> 顶层文件数）。 */
fun projectFileCount(dataDir: java.io.File?, project: String): Int {
    val root = dataDir ?: return 0
    val dir = java.io.File(java.io.File(root, "library"), projectDirName(project))
    return runCatching { dir.listFiles()?.count { it.isFile } }.getOrNull() ?: 0
}

/**
 * 信息 tab 右板**工作台树**（手机 [WorkbenchDrawer] 逐构件对齐，2026-12-20 第十三批）：
 * 工作台头 → 动作行 →「项目与会话」绿节标题 → 项目胶囊（TreeGroupRow 同构：全圆角 40dp +
 * 计数 + 48dp 尾块 ⋮）→ 项目数据子文件夹（项目记忆/项目文件 leaf）→ 会话叶（SessionTreeRow 同构：
 * chat 图标 + 相对时间 + ⋮ 菜单）→ 自动化胶囊（展开：设置/任务 leaf）→ 管理全部会话 →
 * 分隔 → 底部入口组。
 *
 * 手机还有「信息提取 / 助理中枢（待处理 N）/ 资料 hub / 新建子文件夹 / 添加文件 / 归档 / 删除项目」
 * ——桌面无数据链或无可安全做的级联（不摆假钮，挂账见真源文档 §15）。
 */
@Composable
private fun WorkbenchTreePane(
    sessions: List<ChatSessionsLedger.Meta>,
    selectedId: String,
    onOpen: (String) -> Unit,
    onNew: () -> Unit,
    onNewIn: (String) -> Unit,
    onSessionDeleted: (String) -> Unit,
    onSessionsChanged: () -> Unit,
    store: JsonStore,
    ledger: ChatSessionsLedger,
    dataDir: java.io.File?,
    onOpenSub: ((String) -> Unit)?,
    /** 项目详情（手机 TreeGroupRow ⋮ 菜单里的「项目详情」同位入口）。 */
    onProjectDetail: (String) -> Unit = {},
) {
    val data = rememberComposerData(store)
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(emptySet<String>()) }
    fun toggle(key: String) {
        expanded = if (key in expanded) expanded - key else expanded + key
    }
    // 出图钩子（TABLETSHOT_EXPAND_TREE=1）：展开前两个项目 + 项目数据 + 自动化，供树板出图对账
    // （树无位移弹簧动画，LaunchedEffect 改态在无头场景可渲染；与 AnimatedContent 弹簧坑不同）
    val shotExpandTree = remember { System.getenv("TABLETSHOT_EXPAND_TREE") == "1" }
    LaunchedEffect(data.projects) {
        if (shotExpandTree && expanded.isEmpty()) {
            val keys = data.projects
                .filter { it.optString("name") != "信息提取" && it.optString("name") != "助理中枢" }
                .take(2)
                .flatMap { p -> val pid = p.optString("id"); listOf("p$pid", "pd$pid") }
            if (keys.isNotEmpty()) expanded = expanded + keys + "auto"
        }
    }
    var renameProject by remember { mutableStateOf<org.json.JSONObject?>(null) }
    var renameProjectText by remember { mutableStateOf("") }
    var renameSession by remember { mutableStateOf<ChatSessionsLedger.Meta?>(null) }
    var renameSessionText by remember { mutableStateOf("") }
    var moveSession by remember { mutableStateOf<ChatSessionsLedger.Meta?>(null) }
    var deleteSession by remember { mutableStateOf<ChatSessionsLedger.Meta?>(null) }
    Column(Modifier.fillMaxSize().verticalScroll(scrollState)) {
        app.ui.common.BoardHeader(title = "工作台")
        // 动作行（手机 DrawerActionRow 同构：40dp 高 / 图标 18 + 12 间距 / bodyMedium）
        TreeRow(Icons.Rounded.Add, "新建对话", onNew, chevron = false)
        if (onOpenSub != null) {
            // onClick 必须显式传：trailing lambda 会绑到末参 chevron(Boolean) 上
            TreeRow(Icons.Rounded.Search, "搜索", { onOpenSub("search") }, chevron = false)
            TreeRow(Icons.Rounded.ShowChart, "使用统计", { onOpenSub("usage") }, chevron = false)
        }
        // 详细设置 = 手机下钻行：不就地折叠，把树板滚到底部入口组（WorkbenchDrawer 同语义）
        TreeRow(
            Icons.Rounded.ExpandMore, "详细设置",
            { scope.launch { scrollState.animateScrollTo(scrollState.maxValue) } },
            chevron = false,
        )
        Spacer(Modifier.height(12.dp))
        // 节标题与手机抽屉同款：labelMedium primary SemiBold（start 4 / bottom 6）
        Text(
            "项目与会话",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
        )
        // 项目胶囊行（手机 WorkbenchDrawer.TreeGroupRow 逐件同构：全圆角胶囊 40dp + 会话计数 +
        // 48dp 尾块 ⋮；无展开 chevron——展开态由 Folder→FolderOpen 表达）。
        // 手机 2026-11-15 定案：「信息提取」是系统项目（提纯会话挂它），**不渲染**在项目树里。
        data.projects.filter { it.optString("name") != "信息提取" }.forEach { p ->
            val pid = p.optString("id")
            val pkey = "p$pid"
            val open = pkey in expanded
            val pSessions = sessions.filter { it.project == pid }
            val pname = p.optString("name").ifBlank { "未命名项目" }
            TreeGroupRowBox(
                depth = 0, expanded = open,
                icon = if (open) Icons.Rounded.FolderOpen else Icons.Rounded.Folder,
                title = pname,
                badge = if (pSessions.isNotEmpty()) pSessions.size.toString() else "",
                pillColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                onToggle = { toggle(pkey) },
                menu = { close ->
                    // 手机项目 ⋮ 菜单：新建对话/新建子文件夹/添加文件/重命名/项目详情/归档/删除。
                    // 桌面有真数据链的才画：新建对话（chat_sessions.project）/重命名（projects.json）/
                    // 项目详情。子文件夹(folders 表)/添加文件(文件选择通道)/归档(无 archived 字段)/
                    // 删除(无安全级联清理) = 假旋钮纪律 → 挂账不摆。
                    DropdownMenuItem(
                        modifier = Modifier.clip(RoundedCornerShape(10.dp)),
                        text = { Text("新建对话") },
                        leadingIcon = { Icon(Icons.Rounded.Chat, null, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                        onClick = { close(); onNewIn(pid) },
                    )
                    DropdownMenuItem(
                        modifier = Modifier.clip(RoundedCornerShape(10.dp)),
                        text = { Text("重命名") },
                        leadingIcon = { Icon(Icons.Rounded.DriveFileRenameOutline, null, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                        onClick = { close(); renameProjectText = pname; renameProject = p },
                    )
                    DropdownMenuItem(
                        modifier = Modifier.clip(RoundedCornerShape(10.dp)),
                        text = { Text("项目详情") },
                        leadingIcon = { Icon(Icons.Rounded.Info, null, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                        onClick = { close(); onProjectDetail(pid) },
                    )
                },
            )
            if (open) {
                // 手机「项目数据」子文件夹（depth=1）：项目记忆 / 项目文件 两个 leaf。
                // 手机第三项「已归档（N）」= chat_sessions.archived，桌面契约无此字段 → 挂账不画。
                val pdkey = "pd$pid"
                TreeGroupRowBox(
                    depth = 1, expanded = pdkey in expanded,
                    icon = Icons.Rounded.Storage, title = "项目数据", badge = "",
                    pillColor = MaterialTheme.colorScheme.surfaceContainer,
                    onToggle = { toggle(pdkey) }, menu = null,
                )
                if (pdkey in expanded) {
                    LeafRow(2, Icons.Rounded.Memory, MaterialTheme.colorScheme.primary, "项目记忆", "") {
                        onOpenSub?.invoke("memories")
                    }
                    val files = projectFileCount(dataDir, pname)
                    LeafRow(
                        2, Icons.Rounded.Description, MaterialTheme.colorScheme.onSurfaceVariant,
                        "项目文件", if (files == 0) "空" else "$files 项",
                    ) { onOpenSub?.invoke("files") }
                }
                // 会话叶（手机 SessionTreeRow 同构：chat 图标 + 相对时间 + 48dp 尾块 ⋮ 菜单）
                pSessions.forEach { s ->
                    SessionRow(
                        s = s, depth = 1,
                        onOpen = { onOpen(s.id) },
                        onMove = { moveSession = s },
                        onRename = { renameSessionText = s.title; renameSession = s },
                        onDelete = { deleteSession = s },
                    )
                }
            }
        }
        // 自动化文件夹（手机 v53.4 同构：顶级胶囊可展开 → 「自动化设置」leaf + 任务夹）
        if (onOpenSub != null) {
            val akey = "auto"
            val enabledAutos = data.automations.count { it.optBoolean("enabled", true) }
            TreeGroupRowBox(
                depth = 0, expanded = akey in expanded,
                icon = Icons.Rounded.Sync, title = "自动化",
                badge = if (enabledAutos > 0) "$enabledAutos" else "",
                pillColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                onToggle = { toggle(akey) }, menu = null,
            )
            if (akey in expanded) {
                LeafRow(
                    1, Icons.Rounded.Sync, MaterialTheme.colorScheme.primary,
                    "自动化设置", "任务 · MCP · 导入",
                    pillColor = MaterialTheme.colorScheme.surfaceContainer,
                ) { onOpenSub("automations") }
                if (data.automations.isEmpty()) {
                    LeafRow(
                        1, Icons.Rounded.Sync, MaterialTheme.colorScheme.onSurfaceVariant,
                        "暂无自动化任务", "",
                        pillColor = MaterialTheme.colorScheme.surfaceContainer,
                    ) {}
                }
                data.automations.forEach { a ->
                    val skey = "a" + a.optLong("id")
                    val on = a.optBoolean("enabled", true)
                    TreeGroupRowBox(
                        depth = 1, expanded = skey in expanded,
                        icon = if (skey in expanded) Icons.Rounded.FolderOpen else Icons.Rounded.Folder,
                        tint = if (on) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.outline.copy(alpha = 0.6f),
                        title = a.optString("name").ifBlank { "未命名任务" },
                        badge = if (on) app.ui.automation.automationTriggerLabel(a) else "已停用",
                        pillColor = MaterialTheme.colorScheme.surfaceContainer,
                        onToggle = { toggle(skey) }, menu = null,
                    )
                    if (skey in expanded) {
                        // 桌面自动化引擎不把会话挂回任务（无锚点会话链）——空提示同手机文案
                        LeafRow(
                            2, Icons.Rounded.Chat, MaterialTheme.colorScheme.onSurfaceVariant,
                            "暂无会话（执行后出现在这里）", "",
                        ) {}
                        LeafRow(
                            2, Icons.Rounded.DriveFileRenameOutline, MaterialTheme.colorScheme.primary,
                            "编辑任务", if (!on) "已停用" else "",
                        ) { onOpenSub("automations") }
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        // 管理全部会话 →（手机 TextButton 中性色同构；桌面开 sessions 子页）
        if (onOpenSub != null) {
            TextButton(
                onClick = { onOpenSub("sessions") },
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
            ) { Text("管理全部会话 →") }
        }
        // 手机尾部几何：14 / 1dp 线（outlineVariant 0.5）/ 10
        Spacer(Modifier.height(14.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Spacer(Modifier.height(10.dp))
        // 底部入口组（手机底部纯数据/设置入口同构；全部是真子页）
        if (onOpenSub != null) {
            TreeRow(Icons.Rounded.Memory, "记忆库", { onOpenSub("memories") }, chevron = false)
            TreeRow(Icons.Rounded.Folder, "文件库", { onOpenSub("files") }, chevron = false)
            TreeRow(Icons.Rounded.Settings, "模型与智能体", { onOpenSub("agents") }, chevron = false)
            TreeRow(Icons.Rounded.Extension, "工具与扩展", { onOpenSub("hub") }, chevron = false)
            TreeRow(Icons.Rounded.HealthAndSafety, "AI 能力体检", { onOpenSub("healthcheck") }, chevron = false)
        }
        Spacer(Modifier.height(16.dp))
    }

    // ---------- 弹层（手机 WorkbenchDrawer 同名弹层同构，全部挂 motionEnter）----------

    renameProject?.let { p ->
        AlertDialog(
            onDismissRequest = { renameProject = null },
            modifier = Modifier.motionEnter(),
            title = { Text("重命名") },
            text = {
                OutlinedTextField(
                    value = renameProjectText,
                    onValueChange = { renameProjectText = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = renameProjectText.isNotBlank(),
                    onClick = {
                        val nn = renameProjectText.trim()
                        renameProject = null
                        if (nn.isNotBlank()) {
                            runCatching {
                                store.upsert("projects", org.json.JSONObject(p.toString()).put("name", nn))
                            }
                        }
                    },
                ) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { renameProject = null }) { Text("取消") } },
        )
    }

    renameSession?.let { s ->
        AlertDialog(
            onDismissRequest = { renameSession = null },
            modifier = Modifier.motionEnter(),
            title = { Text("重命名") },
            text = {
                OutlinedTextField(
                    value = renameSessionText,
                    onValueChange = { renameSessionText = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = renameSessionText.isNotBlank(),
                    onClick = {
                        val nn = renameSessionText.trim()
                        renameSession = null
                        if (nn.isNotBlank()) {
                            ledger.rename(s.id, nn)
                            onSessionsChanged()
                        }
                    },
                ) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { renameSession = null }) { Text("取消") } },
        )
    }

    deleteSession?.let { s ->
        AlertDialog(
            onDismissRequest = { deleteSession = null },
            modifier = Modifier.motionEnter(),
            title = { Text("删除") },
            text = { Text("删除对话「${s.title.ifBlank { "新对话" }}」？消息将一并删除。") },
            confirmButton = {
                TextButton(onClick = {
                    deleteSession = null
                    ledger.delete(s.id)
                    onSessionDeleted(s.id)
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteSession = null }) { Text("取消") } },
        )
    }

    // 移动到…（手机 FolderMoveSheet 同构：列项目根；桌面无 folders 表 → 只列项目）
    moveSession?.let { s ->
        AlertDialog(
            onDismissRequest = { moveSession = null },
            modifier = Modifier.motionEnter(),
            title = { Text("移动到…") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    data.projects.filter { it.optString("name") != "信息提取" }.forEach { p ->
                        val pid = p.optString("id")
                        val selected = pid == s.project
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    ledger.setProject(s.id, pid)
                                    onSessionsChanged()
                                    moveSession = null
                                }
                                .padding(horizontal = 10.dp, vertical = 12.dp),
                        ) {
                            Icon(
                                Icons.Rounded.Folder, null, Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                p.optString("name").ifBlank { "未命名项目" },
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { moveSession = null }) { Text("关闭") } },
        )
    }
}

/**
 * 分组行（手机 WorkbenchDrawer.TreeGroupRow 直译）：全圆角胶囊 + 固定 40dp 行高
 * （padding 上下各 4dp 留缝）+ 48dp 尾块（⋮ 居中 / 无菜单时等宽占位）。
 */
@Composable
private fun TreeGroupRowBox(
    depth: Int,
    expanded: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    badge: String,
    onToggle: () -> Unit,
    menu: (@Composable (close: () -> Unit) -> Unit)?,
    pillColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .padding(start = (depth * 16).dp, top = 4.dp, bottom = 4.dp)
            .background(pillColor, RoundedCornerShape(percent = 50))
            .pressScale()
            .clip(RoundedCornerShape(percent = 50))
            .clickable { onToggle() }
            .padding(start = 22.dp, end = 6.dp),
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = tint)
        Spacer(Modifier.width(8.dp))
        Text(
            title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (badge.isNotEmpty()) {
            Text(badge, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(6.dp))
        }
        if (menu != null) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                IconButton(onClick = { menuOpen = true }, modifier = Modifier.fillMaxSize()) {
                    Icon(Icons.Rounded.MoreVert, "更多", Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) { menu { menuOpen = false } }
            }
        } else {
            Spacer(Modifier.width(48.dp))
        }
    }
}

/** 叶子行（手机 WorkbenchDrawer.LeafRow 直译）：项目记忆/项目文件/自动化设置/编辑任务。 */
@Composable
private fun LeafRow(
    depth: Int,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: Color,
    title: String,
    sub: String,
    pillColor: Color? = null,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (pillColor == null) Modifier.clip(RoundedCornerShape(10.dp))
                else Modifier
                    .height(40.dp)
                    .padding(start = (depth * 16).dp, top = 4.dp, bottom = 4.dp)
                    .background(pillColor, RoundedCornerShape(percent = 50))
                    .clip(RoundedCornerShape(percent = 50)),
            )
            .then(if (pillColor == null) Modifier.height(40.dp) else Modifier)
            .pressScale()
            .clickable(onClick = onClick)
            .padding(start = (if (pillColor == null) (22 + depth * 16) else 22).dp, end = 6.dp),
    ) {
        Icon(icon, null, Modifier.size(15.dp), tint = tint)
        Spacer(Modifier.width(7.dp))
        Text(
            title, style = MaterialTheme.typography.bodySmall,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(6.dp))
        // 空尾块：只为对齐（让 sub 与 session 时间/分组计数落同一竖线；手机同构）
        Box(Modifier.size(48.dp))
    }
}

/** 会话叶（手机 WorkbenchDrawer.SessionTreeRow 直译：chat 图标 + 相对时间 + 48dp 尾块 ⋮ 菜单）。 */
@Composable
private fun SessionRow(
    s: ChatSessionsLedger.Meta,
    depth: Int,
    dimmed: Boolean = false,
    onOpen: () -> Unit,
    onMove: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember(s.id) { mutableStateOf(false) }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .clip(RoundedCornerShape(10.dp))
            .pressScale()
            .clickable { onOpen() }
            .padding(start = (22 + depth * 16).dp, end = 6.dp)
            .then(if (dimmed) Modifier.alpha(0.55f) else Modifier),
    ) {
        Icon(Icons.Rounded.Chat, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(7.dp))
        Text(
            s.title.ifBlank { "新对话" }, style = MaterialTheme.typography.bodySmall,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(treeRelTime(s.updatedAt), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(6.dp))
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            IconButton(onClick = { menuOpen = true }, modifier = Modifier.fillMaxSize()) {
                Icon(Icons.Rounded.MoreVert, "更多", Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                // 菜单项 = 手机 SessionTreeRow：移动到… / 重命名 / 归档（桌面 chat_sessions.json
                // 无 archived 字段 → 挂账不摆）/ 删除
                DropdownMenuItem(
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)),
                    text = { Text("移动到…") },
                    leadingIcon = { Icon(Icons.Rounded.DriveFileMove, null, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                    onClick = { menuOpen = false; onMove() },
                )
                DropdownMenuItem(
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)),
                    text = { Text("重命名") },
                    leadingIcon = { Icon(Icons.Rounded.DriveFileRenameOutline, null, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                    onClick = { menuOpen = false; onRename() },
                )
                DropdownMenuItem(
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)),
                    text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                    leadingIcon = { Icon(Icons.Rounded.Delete, null, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.error) },
                    onClick = { menuOpen = false; onDelete() },
                )
            }
        }
    }
}

/** 动作行（手机 WorkbenchDrawer.DrawerActionRow 直译：40dp 高 / clip 12 / 图标 18 + 12 间距）。 */
@Composable
private fun TreeRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    chevron: Boolean = true,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
            .height(40.dp)
            .pressScale()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        if (chevron) {
            Text("›", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
