package app.ui.info

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.ai.ShellWiring
import app.ui.ChatPane
import app.ui.ChatSessionsLedger
import app.ui.hub.HealthCheckPane
import app.ui.hub.SearchPane
import app.ui.hub.UsageStatsPane
import app.ui.common.subPageTransitionSpec
import io.github.m0use001.planability.desktop.core.DesktopPaths

/**
 * 「信息」tab（对齐手机端平板形态：信息 tab 以对话为底，树板入口进子页）。
 *
 * 桌面宽屏/窄窗统一：会话（ChatPane：左内容板 + 右工作台树板）为默认子页；
 * 子页 = 搜索 / 使用统计 / AI 能力体检 / 自动化 / 记忆库 / 文件库 / 智能体 / 信息中枢——
 * 全部是已接真数据的页面（phone-c 2026-12-19 补齐此前留空的搜索/统计/体检）。
 * 子页左上角「← 返回会话」回对话。
 *
 * 动效（2026-12-19 夜 phone-c）：会话↔子页切换走 [AnimatedContent] 横向纸条——
 * 进子页从右滑入、返回反向（手机 InfoCenterScreen v70h 同款口径，过渡收在
 * [subPageTransitionSpec] 唯一一份）。同一子页内不重播（key = 子页键）。
 */
private val INFO_SUBS = listOf(
    "search" to "搜索", "usage" to "使用统计", "healthcheck" to "AI 能力体检",
    "automations" to "自动化", "memories" to "记忆库", "files" to "文件库",
    "agents" to "模型与智能体", "hub" to "工具与扩展", "sessions" to "管理全部会话",
)

/** 信息 tab 的全部子页键（MainPage 的 APP_PAGE 诊断通道也认这些）。 */
val INFO_SUB_KEYS: Set<String> = (INFO_SUBS.map { it.first } + "chat").toSet()

/** 子页在胶条上的序号（0 = 会话底；越大越深）。forward 判定用。 */
private val DEPTH: Map<String, Int> = INFO_SUBS.withIndex().associate { (i, e) -> e.first to i + 1 }

@Composable
fun InfoTabPane(
    wiring: ShellWiring,
    initialSub: String = "chat",
    modifier: Modifier = Modifier,
    /** 跨 tab 跳转（搜索命中笔记 → 笔记页）；null = 无宿主（测试/独立用法）。 */
    onOpenTab: ((String) -> Unit)? = null,
) {
    var sub by remember(initialSub) { mutableStateOf(initialSub) }
    // 搜索点中会话：回对话并打开它（ChatPane 自己消费这个 id）
    var pendingSessionId by remember { mutableStateOf<String?>(null) }

    // 方向在 content lambda **外**算好（transitionSpec 不是 @Composable，里面不许调 composable 函数）
    val forward = (DEPTH[sub] ?: 0) >= (DEPTH["chat"] ?: 0)
    AnimatedContent(
        targetState = sub,
        transitionSpec = { subPageTransitionSpec(forward) },
        label = "info-sub-push",
        modifier = modifier.fillMaxSize(),
    ) { key ->
        if (key == "chat") {
            ChatPane(
                wiring, Modifier.fillMaxSize(),
                onOpenSub = { sub = it },
                onOpenPlan = { onOpenTab?.invoke("plan") },
                openSessionId = pendingSessionId,
                onSessionOpened = { pendingSessionId = null },
            )
        } else {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(start = 8.dp, top = 4.dp, bottom = 4.dp)) {
                    TextButton(onClick = { sub = "chat" }) { Text("← 返回会话") }
                    Text(
                        INFO_SUBS.firstOrNull { it.first == key }?.second ?: "",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(start = 8.dp, top = 10.dp),
                    )
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when (key) {
                        "search" -> SearchPane(
                            wiring = wiring,
                            ledger = remember { ChatSessionsLedger(DesktopPaths.dataDir()) },
                            onOpenSession = { id -> pendingSessionId = id; sub = "chat" },
                            onOpenNotes = { onOpenTab?.invoke("notes") ?: run { sub = "chat" } },
                            modifier = Modifier.fillMaxSize(),
                        )
                        "usage" -> UsageStatsPane(wiring, Modifier.fillMaxSize())
                        "healthcheck" -> HealthCheckPane(wiring, Modifier.fillMaxSize())
                        "automations" -> app.ui.automation.AutomationsPane(wiring, Modifier.fillMaxSize())
                        "memories" -> app.ui.memories.MemoriesPane(wiring, Modifier.fillMaxSize())
                        "files" -> app.ui.files.FilesPane(wiring, Modifier.fillMaxSize())
                        "agents" -> app.ui.agents.AgentsPane(wiring, Modifier.fillMaxSize())
                        "hub" -> app.ui.hub.InfoHubPane(wiring, Modifier.fillMaxSize())
                        "sessions" -> SessionsPane(
                            ledger = remember { ChatSessionsLedger(DesktopPaths.dataDir()) },
                            onOpen = { id -> pendingSessionId = id; sub = "chat" },
                            modifier = Modifier.fillMaxSize(),
                        )
                        else -> ChatPane(wiring, Modifier.fillMaxSize(), onOpenSub = { sub = it })
                    }
                }
            }
        }
    }
}