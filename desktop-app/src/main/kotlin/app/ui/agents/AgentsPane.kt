package app.ui.agents

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ai.ShellWiring
import app.ui.common.BoardHeader
import app.ui.common.BoardRowDivider
import app.ui.common.BoardSectionTitle
import app.ui.common.MasterDetail
import app.ui.common.SplitBoards
import app.ui.common.canSplit
import app.ui.common.winSizeOf
import org.json.JSONObject

/**
 * 模型与智能体页（C6，桌面第 11 页）：只读汇总三个真源——
 * 助手人格（JsonStore assistants，assistant_* 工具写）、驱动智能体（ai.db agents 表，多 agent 面）、
 * 模型槽（kv model.current/models.enabled，热装 observe 已在壳层接线）。
 *
 * 编辑入口刻意不做：创建/切换都已有工具面（assistant_create/model_switch 带审批与校验），
 * UI 复制一份写路径=第二真源（可测试性网点名的多处定义病因）。切换动作的正确位置=对话里说一句。
 * Electron 的 workflows 页在桌面**无数据源**（dump 集合里没有 workflows），如实不设此段——
 * 不是漏做，是范围按数据真源收窄（与计划页对打卡系列的处置同款）。
 */

fun assistantRow(a: JSONObject): String =
    a.optString("name").ifBlank { "(无名)" } + if (a.optInt("builtin", 0) != 0) "  ·内置" else ""

@Composable
fun AgentsPane(wiring: ShellWiring, modifier: Modifier = Modifier) {
    var tick by remember { mutableStateOf(0) }
    val assistants = remember(wiring, tick) { wiring.store.live("assistants") }
    var agents by remember { mutableStateOf<List<io.github.m0use001.planability.desktop.core.db.AgentEntity>>(emptyList()) }
    LaunchedEffect(tick) {
        runCatching { agents = wiring.db.agents().all() }
        // 中枢变更流到达时刷新（assistants 写在 store，agents 表写走工具面）
    }
    LaunchedEffect(Unit) { wiring.store.observe.collect { tick++ } }

    val modelCurrent = wiring.store.kvGet("model.current") ?: "(未设，用初始槽)"
    val modelsEnabled = wiring.store.kvGet("models.enabled") ?: "(未设)"

    BoxWithConstraints(modifier.fillMaxSize()) {
        val wide = winSizeOf(maxWidth).canSplit()
        SplitBoards(
            twoPane = wide,
            detailWidth = MasterDetail.detailWidthFor(maxWidth, content = true),
            primary = {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    BoardHeader(title = "模型与智能体", subtitle = "只读汇总 · 编辑请走对话（同一执行面，带校验与审批）")
                    BoardRowDivider()
                    BoardSectionTitle("助手人格（${assistants.size}）")
                    if (assistants.isEmpty()) Text("（还没有助手人格）", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
                    assistants.forEach { a ->
                        Text(assistantRow(a), Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
                    }
                    BoardRowDivider()
                    BoardSectionTitle("驱动智能体（${agents.size}）")
                    if (agents.isEmpty()) Text("（agents 表为空——多 agent 队列未用过）", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
                    agents.forEach { ag ->
                        Column(Modifier.fillMaxWidth().clickable { }.padding(horizontal = 16.dp, vertical = 8.dp)) {
                            Text(ag.name, fontWeight = FontWeight.SemiBold)
                            Text("id=${ag.id} · 权限=${ag.permMode} · 轮次上限=${ag.maxTurns}", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            },
            secondary = {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BoardSectionTitle("模型槽")
                    Text("主槽当前：$modelCurrent", style = MaterialTheme.typography.bodyMedium)
                    Text("启用清单：$modelsEnabled", style = MaterialTheme.typography.bodySmall)
                    Text(
                        if (wiring.localMode) "运行模式：本地槽（切换模型走设置页/说一声，热生效已接线）"
                        else "运行模式：远端槽（model_switch 写 kv 即热换，在途回合不受打扰）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    BoardRowDivider()
                    Text(
                        "工作流页未设：桌面数据源（dump 集合）里没有 workflows，有源再加页——空壳页比没有页更糟。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
        )
    }
}
