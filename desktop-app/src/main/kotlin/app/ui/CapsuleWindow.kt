package app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import app.shell.TaskbarHider
import java.io.File
import java.util.Properties

/**
 * 置顶悬浮胶囊（P0 门 1）：对标 Electron `index.ts:1099` CapsuleSpec ——
 * 180×64、frameless、transparent、alwaysOnTop、**skipTaskbar**、focusable:false、位置持久化。
 *
 * skipTaskbar 在 AWT 没有直给 API（`setType(UTILITY)` 在 displayable 后必抛异常）
 * → 走 [TaskbarHider] 改 Win32 扩展样式。探针实证的唯一可行路径，别换。
 */
@Composable
fun CapsuleWindow(
    onClose: () -> Unit,
    persistFile: File,
) {
    val saved = remember { loadPos(persistFile) }
    val winState = rememberWindowState(
        size = DpSize(180.dp, 64.dp),
        position = saved?.let { WindowPosition.Absolute(it.first.dp, it.second.dp) }
            ?: WindowPosition.Absolute(1200.dp, 100.dp),
    )
    var dragStart by remember { mutableStateOf<WindowPosition.Absolute?>(null) }

    Window(
        onCloseRequest = onClose,
        state = winState,
        undecorated = true,
        transparent = true,
        resizable = false,
        alwaysOnTop = true,
        focusable = false,
        title = "Planability 胶囊",
    ) {
        val awt = window
        DisposableEffect(Unit) {
            awt.setAlwaysOnTop(true)
            onDispose {
                val p = awt.locationOnScreen
                savePos(persistFile, p.x, p.y)
            }
        }
        SideEffect {
            // displayable 之后才拿得到 peer hwnd；首帧可能还没 displayable，重试直到成功
            TaskbarHider.hide(awt)
        }

        Box(
            Modifier.fillMaxSize()
                .clip(RoundedCornerShape(32.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = {
                            dragStart = winState.position as? WindowPosition.Absolute
                                ?: WindowPosition.Absolute(0.dp, 0.dp)
                        },
                        onDrag = { _, drag ->
                            val s = dragStart ?: return@detectDragGestures
                            winState.position = WindowPosition.Absolute(s.x + drag.x.toDp(), s.y + drag.y.toDp())
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                // P2 专注联动：读 FocusCapsule 单例（专注页写、胶囊读；进程内同源）
                Text(app.ui.focus.FocusCapsule.timeText, color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleMedium)
                Text(app.ui.focus.FocusCapsule.subText, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 2.dp))
            }
        }
    }
}

private fun loadPos(f: File): Pair<Int, Int>? = runCatching {
    if (!f.exists()) return null
    val p = Properties().apply { f.inputStream().use { load(it) } }
    val x = p.getProperty("x")?.toIntOrNull() ?: return null
    val y = p.getProperty("y")?.toIntOrNull() ?: return null
    x to y
}.getOrNull()

private fun savePos(f: File, x: Int, y: Int) = runCatching {
    f.parentFile?.mkdirs()
    f.writeText("x=$x\ny=$y\n")
}
