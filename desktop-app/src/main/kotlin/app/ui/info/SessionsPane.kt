package app.ui.info

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ui.ChatSessionsLedger
import app.ui.common.pressScale

/**
 * 「管理全部会话」页（手机右板「管理全部会话 →」的桌面落点：全部会话列表，点行开对话）。
 *
 * 右板项目胶囊行只挂**已挂项目**的会话（与手机 WorkbenchDrawer 同构）；
 * 未归类会话与置顶会话的统一入口在这里（账本 list 已 pinned 优先 + updatedAt 倒序）。
 */
@Composable
fun SessionsPane(
    ledger: ChatSessionsLedger,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val sessions = remember { ledger.list() }
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        if (sessions.isEmpty()) {
            Text(
                "还没有会话，写一句就开一个",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 16.dp),
            )
        }
        sessions.forEach { s ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 3.dp)
                    .background(
                        MaterialTheme.colorScheme.surfaceContainerHigh,
                        RoundedCornerShape(10.dp),
                    )
                    .pressScale()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { onOpen(s.id) }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text(
                    (if (s.pinned) "📌 " else "") + s.title.ifBlank { "新对话" },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    java.time.Instant.ofEpochMilli(s.updatedAt)
                        .atZone(java.time.ZoneId.systemDefault())
                        .format(java.time.format.DateTimeFormatter.ofPattern("M-d HH:mm")),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(6.dp))
        }
    }
}