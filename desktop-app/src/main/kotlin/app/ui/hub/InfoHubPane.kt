package app.ui.hub

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
import app.ui.common.pressScale
import app.ui.common.winSizeOf
import io.github.m0use001.planability.desktop.core.tools.SettingsTools
import io.github.m0use001.planability.desktop.core.tools.ToolCatalog
import java.io.File
import kotlinx.coroutines.launch
import org.json.JSONArray

/**
 * 信息中枢页（C5，桌面第 9 页）：MCP / 插件 / 工具域 / 技能 / 统计 五段。
 *
 * 关键纪律：**一切动作与读取优先走执行面**（runTool mcp_list/skill_list/usage_report/
 * plugin_toggle/capability_toggle）——UI 不复制判定逻辑，与模型看到/改到的完全同源；
 * 仅插件/域的「当前开关状态」直接读 kv（与 SettingsTools.applyTo 同一份键）。
 */

/** 开关态解析（纯函数，与 SettingsTools 读侧同语义：键不存在=全开）。 */
fun toggleState(kvRaw: String?, all: List<String>): Set<String> =
    kvRaw?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: all.toSet()

/** mcp_servers.json → 条目行（name/url；坏文件按空处理——清单不进 dump，导入不可植入服务器）。 */
fun mcpServerRows(json: String?): List<Pair<String, String>> = runCatching {
    val arr = JSONArray(json!!.trim())
    (0 until arr.length()).mapNotNull { i ->
        arr.optJSONObject(i)?.let { it.optString("name").ifBlank { it.optString("url") } to it.optString("url") }
    }
}.getOrDefault(emptyList())

private val SECTIONS = listOf("mcp" to "MCP 服务器", "plugins" to "插件", "domains" to "工具域", "skills" to "技能", "stats" to "使用统计")

@Composable
fun InfoHubPane(wiring: ShellWiring, modifier: Modifier = Modifier) {
    var section by remember { mutableStateOf("mcp") }
    var busy by remember { mutableStateOf("") }
    var toolText by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    val dataDir = wiring.dataDir

    suspend fun runT(name: String, args: org.json.JSONObject) {
        val r = wiring.runTool?.invoke(name, args)
        toolText = r?.content ?: "（执行面未接线）"
    }
    LaunchedEffect(section, tick) {
        toolText = null
        busy = "读取中…"
        when (section) {
            "mcp" -> runT("mcp_list", org.json.JSONObject())
            "skills" -> runT("skill_list", org.json.JSONObject())
            "stats" -> runT("usage_report", org.json.JSONObject())
            else -> { busy = "" }
        }
        busy = ""
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val wide = winSizeOf(maxWidth).canSplit()
        SplitBoards(
            twoPane = wide,
            detailWidth = MasterDetail.detailWidthFor(maxWidth, content = true),
            primary = {
                Column(Modifier.fillMaxSize()) {
                    BoardHeader(title = "信息中枢")
                    BoardRowDivider()
                    SECTIONS.forEach { (key, label) ->
                        Row(
                            Modifier.fillMaxWidth().pressScale().clickable { section = key; tick++ }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(label, Modifier.weight(1f), fontWeight = if (section == key) FontWeight.SemiBold else FontWeight.Normal)
                            if (section == key) Text("›", color = MaterialTheme.colorScheme.primary)
                        }
                        BoardRowDivider()
                    }
                }
            },
            secondary = {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    when (section) {
                        "mcp" -> {
                            val servers = remember(dataDir, tick) {
                                mcpServerRows(dataDir?.let { d ->
                                    runCatching { File(d, "mcp_servers.json").readText(Charsets.UTF_8) }.getOrNull()
                                })
                            }
                            BoardSectionTitle("已登记 ${servers.size} 台（清单在 mcp_servers.json，不进备份）")
                            if (servers.isEmpty()) Text("（没有 MCP 服务器；让 AI mcp_connect 登记，或后续版本加表单）", style = MaterialTheme.typography.bodySmall)
                            servers.forEach { (name, url) ->
                                Text("$name  $url", style = MaterialTheme.typography.bodySmall, maxLines = 1)
                            }
                            if (toolText != null) ToolOutput(toolText!!)
                        }
                        "plugins" -> {
                            val known = SettingsTools.KNOWN_PLUGINS
                            val on = remember(wiring, tick) { toggleState(wiring.store.kvGet(SettingsTools.KV_PLUGINS), known) }
                            BoardSectionTitle("插件包（关=模型看不见该域工具）")
                            known.forEach { p ->
                                SwitchRow(p, on.contains(p)) { want ->
                                    scope.launch {
                                        runT("plugin_toggle", org.json.JSONObject().put("plugin", p).put("enabled", want))
                                        tick++
                                    }
                                }
                            }
                            if (toolText != null) ToolOutput(toolText!!)
                        }
                        "domains" -> {
                            val switchable = ToolCatalog.domains().keys.filter { it != "system" }.sorted()
                            val on = remember(wiring, tick) { toggleState(wiring.store.kvGet(SettingsTools.KV_DOMAINS), switchable) }
                            BoardSectionTitle("工具域（system 常开不可关）")
                            switchable.forEach { d ->
                                SwitchRow(d, on.contains(d)) { want ->
                                    scope.launch {
                                        runT("capability_toggle", org.json.JSONObject().put("domain", d).put("enabled", want))
                                        tick++
                                    }
                                }
                            }
                            if (toolText != null) ToolOutput(toolText!!)
                        }
                        "skills" -> {
                            BoardSectionTitle("技能目录（dataDir/skills）")
                            Text("只读清单。注入用法与手机端一致：对话里 @ 勾连技能条目。", style = MaterialTheme.typography.bodySmall)
                            if (toolText != null) ToolOutput(toolText!!)
                        }
                "stats" -> {
                            BoardSectionTitle("近 50 次工具审计（tools_audit.jsonl）")
                            if (toolText != null) ToolOutput(toolText!!) else Text("（读取中…）", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (busy.isNotEmpty()) Text(busy, style = MaterialTheme.typography.labelSmall)
                }
            },
        )
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun ToolOutput(text: String) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text, Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
    }
}
