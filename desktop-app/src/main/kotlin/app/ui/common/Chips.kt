package app.ui.common

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableChipColors
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * 筛选胶囊与连体分段的统一口径（手机端 `ui/common/Ui.kt filterChipColors` +
 * `ui/common/AppButtonGroup.kt` 的桌面等价；phone-c 2026-12-19）。
 *
 * 为什么必须收口：桌面此前用 `FilterChip` 默认色，选中态落 **secondaryContainer**
 * （经典绿方案下是暗梅红）——真机平板上筛选胶囊选中是 primaryContainer 绿。
 * 手机端的颜色分工原则随行：**可交互控件统一主色族**，第二/三色只用于非交互点缀。
 */

/** 与手机同源：透明底 + onSurfaceVariant 文字；选中 primaryContainer + onPrimaryContainer。 */
@Composable
fun filterChipColors(): SelectableChipColors = SelectableChipColors(
    containerColor = Color.Transparent,
    labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
    leadingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
    trailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
    disabledContainerColor = Color.Transparent,
    disabledLabelColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
    disabledLeadingIconColor = Color.Transparent,
    disabledTrailingIconColor = Color.Transparent,
    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
    disabledSelectedContainerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
    selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
    selectedTrailingIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
)

/**
 * 标准筛选胶囊（32dp 高、内容居中、左右内缩 6）——手机端 `filterChipColors()` +
 * `Modifier.height(32.dp)` + `horizontalArrangement = Center` 的组合收成一个调用点。
 */
@Composable
fun AppFilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: String,
    modifier: Modifier = Modifier,
) {
    FilterChip(
        colors = filterChipColors(),
        selected = selected,
        onClick = onClick,
        horizontalArrangement = Arrangement.Center,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp),
        label = { Text(label, maxLines = 1) },
        // 按压缩放（手机 PlanScreen/NotesScreen 同款：胶囊 32dp + pressScale）
        modifier = modifier.height(32.dp).pressScale(),
    )
}

/** 带前置图标的筛选胶囊（手机 TodoEditScreen「有日期/无时间」FilterChip + filterChipColors 同口径）。 */
@Composable
fun AppIconFilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    modifier: Modifier = Modifier,
) {
    FilterChip(
        colors = filterChipColors(),
        selected = selected,
        onClick = onClick,
        label = { Text(label, maxLines = 1) },
        leadingIcon = { Icon(icon, null, Modifier.size(16.dp)) },
        modifier = modifier.height(32.dp).pressScale(),
    )
}

/**
 * 连体分段按钮组（手机 `ui/common/AppButtonGroup.kt` v53.2 直译，第八批动画补齐）：
 * 选中态=**独立滑动指示胶囊**在按钮层下滑动（standard 弹簧、轻过冲），按钮恒透明；
 * 内容色走 effects 档渐变过渡；✓ 用 expandHorizontally/shrinkHorizontally 弹性进出
 * （旧桌面版瞬时切底色+瞬间插勾，用户「切换全是瞬时」点名）。
 * 桌面无触感体系（手机 Select 振动不适用）；段数 ≥3 时省略勾（手机同口径）。
 */
@Composable
fun AppButtonGroup(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val height = 40.dp
    val gap = 2.dp
    BoxWithConstraints(
        modifier
            .widthIn(max = 260.dp)
            .fillMaxWidth()
            .height(height)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
    ) {
        val cellW = (maxWidth - gap * (options.size - 1)) / options.size
        // 动画用 Float 索引而不是 Dp 坐标：几何公式 (cellW+gap)×索引 只有一处，不漂移
        val animIndex by animateFloatAsState(
            targetValue = selectedIndex.toFloat(),
            animationSpec = Motion.standard(),
            label = "segIndicatorIndex",
        )
        val lastIndex = (options.size - 1).coerceAtLeast(0).toFloat()
        val slideIndex = animIndex.coerceIn(0f, lastIndex)
        // 指示胶囊（按钮层下）：primaryContainer + 32dp 全圆角，滑到哪段哪段亮
        Box(
            Modifier
                .offset(x = (cellW + gap) * slideIndex)
                .width(cellW)
                .fillMaxHeight()
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
        )
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val showCheck = options.size < 3
            options.forEachIndexed { i, label ->
                val selected = i == selectedIndex
                val animContent by animateColorAsState(
                    if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    animationSpec = Motion.effects(),
                    label = "segContent",
                )
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .pressScale()
                        .clickable { if (!selected) onSelect(i) },
                    contentAlignment = Alignment.Center,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AnimatedVisibility(
                            visible = selected && showCheck,
                            enter = fadeIn(Motion.standardEffects()) + expandHorizontally(Motion.standardSpatial()),
                            exit = fadeOut(Motion.quickEffects()) + shrinkHorizontally(Motion.quickSpatial()),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Check, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                            }
                        }
                        Text(label, style = MaterialTheme.typography.labelLarge, color = animContent, maxLines = 1)
                    }
                }
            }
        }
    }
}

/** 分段/筛选行的通用间距（手机端控制行贴板头、不浮起）。 */
val controlRowPadding: Modifier = Modifier.padding(horizontal = BoardLayout.Padding)

/**
 * 选择下拉胶囊（手机 `SelectDropdownChip` 桌面等价，2026-12-21 第二十批 Top5）。
 *
 * 手机在笔记本网格板内用单个下拉胶囊替掉横滑标签行（"可滑动项不要碰框边缘"定案），
 * 摘要=当前选择；选中项带 Check 图标。桌面用 AppFilterChip 触发器 + DropdownMenu 供选，
 * 同一份材质，不另起一套视觉。
 */
@Composable
fun SelectDropdownChip(
    summary: String,
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        AppFilterChip(
            selected = selectedIndex != 0,
            onClick = { expanded = true },
            label = "$summary ▾",
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
        ) {
            options.forEachIndexed { i, opt ->
                DropdownMenuItem(
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (i == selectedIndex) {
                                Icon(Icons.Rounded.Check, null, Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(opt, style = MaterialTheme.typography.bodyMedium,
                                color = if (i == selectedIndex) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface)
                        }
                    },
                    onClick = { expanded = false; onSelect(i) },
                )
            }
        }
    }
}
