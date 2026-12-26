package app.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions

/**
 * 启动锁门（第二十二批，手机 `MainActivity` 里 AppLockGate 的桌面直译）：
 * config.json `lockEnabled` 且 `lockPin` 非空时，主窗内容先渲染本门，PIN 输对才进 MainPage。
 *
 * 与手机的差异（诚实边界）：桌面没有生物识别这一层（Android BiometricPrompt 独有），
 * 设置页也不摆「生物识别解锁」开关；PIN 比对每敲一键即判（手机同语义，输完最后一位即解锁）。
 * 出图（TabletShot）与测试走独立入口直渲 MainPage，不经本门。
 */
@Composable
fun AppLockGate(pin: String, onUnlocked: () -> Unit) {
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf(false) }
    Box(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                Icons.Rounded.Lock, null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(44.dp),
            )
            Text(
                "Planability 已锁定",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(vertical = 12.dp),
            )
            OutlinedTextField(
                value = input,
                onValueChange = {
                    input = it.filter { c -> c.isDigit() }.take(6)
                    error = false
                    if (input == pin) onUnlocked()
                    // 输到与 PIN 等长仍不匹配即报错（短于 PIN 长度时逐键比对与手机同语义）
                    else if (input.length >= pin.length && pin.isNotEmpty()) error = true
                },
                label = { Text("输入 PIN") },
                isError = error,
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                modifier = Modifier.width(200.dp),
            )
            if (error) {
                Text("PIN 错误", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
