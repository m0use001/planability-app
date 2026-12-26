package app.ui.info

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ui.ChatSessionsLedger
import app.ui.common.BoardSubHeader
import app.ui.common.PaneEmptyBlock
import app.ui.common.pressScale
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 项目详情（手机 `info/ProjectSheets.kt ProjectDetailScreen` 直译，第十一批）。
 *
 * **为什么是「对话」单节**：手机详情页聚合 对话/笔记/记忆 三节，但桌面数据层只有
 * `chat_sessions` 挂了 `project` 字段（第七批加的契约增量）——`notes.json` 与
 * `memories.json` **没有 projectId**。按假旋钮纪律，缺数据链的节**不画**，
 * 画了就等于告诉用户「这个项目没有笔记/记忆」，那是假话。挂账：notes/memories 补 project 字段
 * （需与 Electron 契约同步），补齐后再开那两节。
 *
 * 手机构图：顶栏 项目图标 + 名字 + 副行统计 → 分节标题（labelMedium primary）→ 行卡
 * （14dp 圆角 surfaceContainer，标题 + 副行）→ 空节整节不渲染。
 */
@Composable
fun ProjectDetailPane(
    project: JSONObject,
    sessions: List<ChatSessionsLedger.Meta>,
    onBack: () -> Unit,
    onOpenSession: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    // 该项目名下的会话（倒序按更新时间，与「管理全部会话」页同序）
    val mine = sessions.filter { it.project == project.optString("id") }
        .sortedByDescending { it.updatedAt }

    Surface(
        modifier = modifier.fillMaxSize(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column {
            BoardSubHeader(
                // 副行 = 手机顶栏第二行的统计（桌面板头没有副行槽，放进标题里用分隔表达）
                title = project.optString("name").ifBlank { "未命名项目" },
                backIcon = Icons.AutoMirrored.Rounded.ArrowBack,
                onBack = onBack,
            )
            Text(
                "对话 ${mine.size}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, bottom = 6.dp),
            )
            if (mine.isEmpty()) {
                PaneEmptyBlock(
                    "这个项目还没有会话\n在工作台新建对话并挂到它名下",
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    item {
                        Text(
                            "对话", style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp, start = 16.dp),
                        )
                    }
                    items(mine, key = { it.id }) { s ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 3.dp)
                                .pressScale()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { onOpenSession(s.id) }
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                        ) {
                            Icon(
                                Icons.Rounded.Folder, null,
                                Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    s.title.ifBlank { "新对话" },
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    formatSessionTime(s.updatedAt),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 会话时间（与 SessionsPane/树板同格式）。 */
private fun formatSessionTime(millis: Long): String =
    SimpleDateFormat("M-d HH:mm", Locale.CHINA).format(Date(millis))
