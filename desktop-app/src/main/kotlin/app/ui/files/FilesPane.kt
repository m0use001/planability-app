package app.ui.files

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.Slideshow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.decodeToImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ai.ShellWiring
import app.ui.common.AppButtonGroup
import app.ui.common.BoardHeader
import app.ui.common.BoardRowDivider
import app.ui.common.MasterDetail
import app.ui.common.SplitBoards
import app.ui.common.canSplit
import app.ui.common.motionEnter
import app.ui.common.pressScale
import app.ui.common.subPageTransitionSpec
import app.ui.common.winSizeOf
import app.ui.theme.ShapeTokens
import io.github.m0use001.planability.desktop.core.tools.DocumentReadTools
import io.github.m0use001.planability.shared.TextWindows
import java.io.File
import java.nio.charset.Charset
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 文件库页（第十二批「文件库写面 + 文档预览族」，手机 FilesScreen / FileLibraryScreen 同构）。
 *
 * ## 写面为什么现在可以做了
 * 旧注释说写/删要过 LibraryFsTools 的 CONFIRM/DANGER 审批卡（卡活在 ChatPane 的
 * ApprovalBroker 链上）——那是 **AI 发起**的写面。用户在本页点「新建/重命名/删除」
 * 是**用户自己的操作**（手机端 FilesScreen 就是 UI 直写 File API + 确认框，不走工具执行面），
 * 不需要 AI 审批。本页写面全部是库根 confine 内的直写 + 删除二次确认。
 *
 * ## 预览族（手机 TextEditorScreen / FileViewerRoute / OfficeFilePreview 口径）
 * - 文本 → 右板编辑器（等宽 14sp/22sp、UTF-8 读 + GBK 兜底、保存/已保存/保存中… 三态）
 * - 图片 → 右板显示（decodeToImageBitmap）
 * - docx/xlsx/pptx → 文本抽取预览（DocumentReadTools.officeText，与 file_read_document 同一解析）
 * - PDF → 桌面无内置渲染（挂账），给「用系统应用打开」真能力按钮（java.awt.Desktop）
 * - 其他二进制 → 明确原因 + 系统打开（不装看不见）
 *
 * 挂账：PDF 内置渲染（需引渲染库）、复制/剪切/粘贴以外的默认路径书签（桌面无该设置项）、
 * 桌面无 toast 系统外的操作音效等平台差异。
 */

/** 右板打开路由（纯函数，门）。 */
enum class FileRoute { EDITOR, IMAGE, OFFICE, PDF, UNSUPPORTED }

/** 图片扩展名（手机 TextEditorScreen.IMAGE_EXTS 同源）。 */
val IMAGE_EXTS: Set<String> = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp")

/** Office 扩展名（手机 TextEditorScreen.OFFICE_EXTS 同源）。 */
val OFFICE_EXTS: Set<String> = setOf("docx", "xlsx", "pptx")

/** 编辑器可编辑的文本扩展名（与手机 core/FileKinds.TEXT_EXTS 逐项同源；守卫对账）。 */
val EDITOR_TEXT_EXTS: Set<String> = setOf(
    // 文档/笔记
    "txt", "md", "markdown", "mdx", "rst", "org", "adoc", "tex", "bib",
    // 网页
    "htm", "html", "xhtml", "css", "scss", "sass", "less", "js", "mjs", "cjs", "jsx", "ts", "tsx", "vue", "svelte",
    // 数据/配置
    "json", "jsonl", "ndjson", "xml", "yaml", "yml", "toml", "ini", "conf", "cfg", "properties", "env",
    "csv", "tsv", "ics", "vcf", "sql", "proto", "graphql", "gql",
    // 代码
    "kt", "kts", "java", "gradle", "groovy", "py", "rb", "php", "go", "rs", "swift", "lua", "dart",
    "c", "h", "cc", "cpp", "hpp", "cs", "m", "r", "pl", "vb", "asm", "s", "sh", "bash", "zsh",
    "bat", "cmd", "ps1",
    // 其它纯文本
    "log", "diff", "patch", "svg", "gitignore", "dockerignore", "editorconfig",
)

/** 路由判定（纯函数，门）：点一个文件右板给谁。 */
fun routeOf(file: File): FileRoute {
    if (!file.isFile) return FileRoute.UNSUPPORTED
    val ext = file.extension.lowercase()
    return when {
        ext in IMAGE_EXTS -> FileRoute.IMAGE
        ext in OFFICE_EXTS -> FileRoute.OFFICE
        ext == "pdf" -> FileRoute.PDF
        ext in EDITOR_TEXT_EXTS -> FileRoute.EDITOR
        else -> FileRoute.UNSUPPORTED
    }
}

/**
 * 打开前拦截原因（纯函数，门）：null = 可打开；非 null = 明确原因（绝不返回空白）。
 * 上限：编辑器 1MB（整个文件读进输入框）、图片 24MB、其它无上限。
 */
fun openVerdict(
    file: File,
    maxEditBytes: Long = 1024 * 1024,
    maxImageBytes: Long = 24 * 1024 * 1024,
): String? = when (routeOf(file)) {
    FileRoute.UNSUPPORTED -> if (file.isDirectory) "（目录）" else
        "「.${file.extension}」不是可直接打开的类型——可让 AI 用 file_read_document 读，或用「用系统应用打开」"
    FileRoute.EDITOR -> if (file.length() > maxEditBytes)
        "文件 ${humanSize(file.length())} 超过编辑上限 ${humanSize(maxEditBytes)}（可用 file_read_document 类工具处理大文件）" else null
    FileRoute.IMAGE -> if (file.length() > maxImageBytes)
        "图片 ${humanSize(file.length())} 超过预览上限 ${humanSize(maxImageBytes)}" else null
    else -> null
}

/** 新建/重命名的名字校验（纯函数，门）：库根 confine 第一道闸——不许带路径分隔符与 ..。 */
fun safeFileName(name: String): Boolean =
    name.isNotBlank() && name != "." && !name.contains('/') && !name.contains('\\') && !name.contains("..")

/** 目录行（纯函数，门）：目录在前按名排，文件按名排；大小人类可读。 */
fun fileRows(dir: File, maxEntries: Int = 300): List<FileRow> {
    val kids = runCatching { dir.listFiles()?.toList() }.getOrNull() ?: return emptyList()
    val sorted = kids.filter { it.name != "Thumbs.db" }
        .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
    return sorted.take(maxEntries).map {
        FileRow(it.name, it.isDirectory, if (it.isFile) humanSize(it.length()) else "")
    }
}

data class FileRow(val name: String, val dir: Boolean, val size: String)

fun humanSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> "%.1f MB".format(bytes / 1048576.0)
}

/** 文本读取：UTF-8 优先，出现替换符（\uFFFD）回退 GBK（手机 TextEditorScreen 同款兜底）。 */
fun readTextCompat(file: File): String = runCatching {
    val bytes = file.readBytes()
    var s = String(bytes, Charsets.UTF_8)
    if (s.contains('\uFFFD')) {
        s = runCatching { String(bytes, Charset.forName("GBK")) }.getOrDefault(s)
    }
    s
}.getOrDefault("")

/** MIME（手机 FilesScreen.mimeOf 的桌面零依赖同口径；无系统 MimeTypeMap 时表驱动）。 */
fun mimeOf(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "md", "markdown", "mdx" -> "text/markdown"
        "htm", "html" -> "text/html"
        "csv" -> "text/csv"
        "tsv" -> "text/tab-separated-values"
        "json", "jsonl", "ndjson" -> "application/json"
        "xml" -> "text/xml"
        "yaml", "yml" -> "text/yaml"
        "log", "txt" -> "text/plain"
        "ics" -> "text/calendar"
        "vcf" -> "text/vcard"
        "svg" -> "image/svg+xml"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "pdf" -> "application/pdf"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        else -> "application/octet-stream"
    }
}

private fun deleteRecursive(f: File): Boolean {
    if (f.isDirectory) f.listFiles()?.forEach { deleteRecursive(it) }
    return f.delete()
}

private fun copyRecursive(src: File, dst: File) {
    if (src.isDirectory) {
        dst.mkdirs()
        src.listFiles()?.forEach { copyRecursive(it, File(dst, it.name)) }
    } else {
        src.inputStream().use { input -> dst.outputStream().use { output -> input.copyTo(output) } }
    }
}

/** 出图钩子（初值式）：TABLETSHOT_OPEN_FILE=文件名 开该文件；=1 开第一个可编辑文本文件。 */
private fun shotOpenFile(root: File?): File? {
    val want = System.getenv("TABLETSHOT_OPEN_FILE")
    if (want.isNullOrBlank()) return null
    root ?: return null
    if (!root.isDirectory) return null
    val all = root.walkTopDown().filter { it.isFile }.toList()
    return all.firstOrNull { it.name == want }
        ?: all.filter { routeOf(it) == FileRoute.EDITOR }.minByOrNull { it.absolutePath }
}

private fun iconFor(file: File, isDir: Boolean): ImageVector = when {
    isDir -> Icons.Rounded.Folder
    file.extension.lowercase() in IMAGE_EXTS -> Icons.Rounded.Image
    file.extension.lowercase() == "pptx" -> Icons.Rounded.Slideshow
    file.extension.lowercase() == "pdf" -> Icons.Rounded.PictureAsPdf
    else -> Icons.Rounded.Description
}

private fun rowSub(file: File, r: FileRow): String =
    if (r.dir) "${runCatching { file.listFiles()?.size }.getOrNull() ?: 0} 项"
    else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(file.lastModified())) + " · " + r.size

@Composable
fun FilesPane(
    wiring: ShellWiring,
    modifier: Modifier = Modifier,
    /** 「我的 → 文件库」路径：外层 ProfileSubPage 不再画 BoardSubHeader，由本页板头承担返回（修双板头）。 */
    onBack: (() -> Unit)? = null,
) {
    val root = remember(wiring.dataDir) { wiring.dataDir?.let { File(it, "library") } }
    val scope = rememberCoroutineScope()
    var stack by remember { mutableStateOf<List<File>>(listOfNotNull(root)) }
    var tick by remember { mutableIntStateOf(0) }
    // 出图钩子（初值式）：无头场景下必须在 remember 初值里就位，事后改态截不到
    var selected by remember { mutableStateOf(shotOpenFile(root)) }
    // 注：AlertDialog 在无头 ImageComposeScene 里不渲染（独立窗口层），对话框形态由守卫源码断言覆盖
    var showNew by remember { mutableStateOf(false) }
    var newKindFolder by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<File?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<File?>(null) }
    var detailsTarget by remember { mutableStateOf<File?>(null) }
    var clipboard by remember { mutableStateOf<Pair<File, Boolean>?>(null) }
    var toast by remember { mutableStateOf<String?>(null) }
    var err by remember { mutableStateOf<String?>(null) }

    // 编辑器状态（TextEditorScreen 同构：dirty / saving / loaded）
    var editText by remember { mutableStateOf("") }
    var editDirty by remember { mutableStateOf(false) }
    var editSaving by remember { mutableStateOf(false) }
    var editLoaded by remember { mutableStateOf(false) }

    val cwd = stack.last()

    LaunchedEffect(toast) {
        if (toast != null) {
            delay(2200)
            toast = null
        }
    }

    fun saveEdit() {
        val f = selected ?: return
        if (!editDirty || editSaving) return
        val snap = editText
        editSaving = true
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { f.writeText(snap, Charsets.UTF_8) } }
            editSaving = false
            if (selected == f) editDirty = false
        }
    }

    fun openFile(f: File) {
        if (editDirty) saveEdit()
        selected = f
        editDirty = false
        editLoaded = false
    }

    fun descend(f: File) {
        if (editDirty) saveEdit()
        selected = null
        editDirty = false
        editLoaded = false
        stack = stack + f
    }

    fun doDelete(f: File) {
        scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { deleteRecursive(f) }.getOrDefault(false) }
            val cur = selected
            if (cur != null && (cur == f || cur.absolutePath.startsWith(f.absolutePath + File.separator))) {
                selected = null
                editDirty = false
                editLoaded = false
            }
            tick++
            toast = if (ok) "已删除 ${f.name}" else "删除失败：${f.name}"
        }
    }

    fun doPaste() {
        val clip = clipboard ?: return
        val (src, cut) = clip
        val target = File(cwd, src.name)
        if (target.absolutePath == src.absolutePath) {
            toast = "源与目标相同"
            return
        }
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    copyRecursive(src, target)
                    if (cut) deleteRecursive(src)
                }.isSuccess
            }
            if (ok) {
                if (cut) clipboard = null
                tick++
                toast = if (cut) "已移动" else "已粘贴"
            } else {
                toast = "操作失败"
            }
        }
    }

    LaunchedEffect(selected) {
        val f = selected ?: return@LaunchedEffect
        if (routeOf(f) == FileRoute.EDITOR) {
            val content = withContext(Dispatchers.IO) { readTextCompat(f) }
            editText = content
            editDirty = false
            editLoaded = true
        }
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val wide = winSizeOf(maxWidth).canSplit()
        SplitBoards(
            twoPane = wide,
            detailWidth = MasterDetail.detailWidthFor(maxWidth, content = true),
            primary = {
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize()) {
                        BoardHeader(
                            title = if (cwd == root) "文件库" else cwd.name,
                            subtitle = if (cwd == root) "library/（项目文件树根）"
                            else root?.let { "library/" + cwd.absolutePath.removePrefix(it.absolutePath).trimStart('\\', '/') } ?: "（未接线）",
                            leading = when {
                                stack.size > 1 -> {
                                    { IconButton(onClick = { stack = stack.dropLast(1) }) { Icon(Icons.Rounded.ArrowBack, "上一级") } }
                                }
                                onBack != null -> {
                                    { IconButton(onClick = onBack) { Icon(Icons.Rounded.ArrowBack, "返回") } }
                                }
                                else -> null
                            },
                            actions = {
                                // v19.44：三颗图标同一常量 tint（粘贴无内容时也同亮度，状态由 enabled 表达）
                                val headerIcon = MaterialTheme.colorScheme.onSurface
                                IconButton(
                                    onClick = { doPaste() },
                                    enabled = clipboard != null,
                                    modifier = Modifier.pressScale(),
                                ) {
                                    Icon(Icons.Rounded.ContentPaste, "粘贴", tint = headerIcon)
                                }
                                IconButton(
                                    onClick = { newName = ""; newKindFolder = false; showNew = true },
                                    modifier = Modifier.pressScale(),
                                ) {
                                    Icon(Icons.Rounded.CreateNewFolder, "新建", tint = headerIcon)
                                }
                            },
                        )
                        BoardRowDivider()
                        if (err != null) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    err!!,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { err = null }) { Text("知道了") }
                            }
                        }
                        if (root == null) {
                            Text("数据目录未接线", Modifier.padding(16.dp))
                        } else {
                            val rows = remember(cwd, tick) { fileRows(cwd) }
                            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                                if (rows.isEmpty()) {
                                    item(key = "empty") {
                                        Text(
                                            if (cwd.exists()) "（空目录）" else "（目录不存在——library/ 会在首次 AI 写文件时创建）",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(16.dp),
                                        )
                                    }
                                }
                                items(rows, key = { it.name }) { r ->
                                    val f = File(cwd, r.name)
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 4.dp)
                                            .pressScale()
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(MaterialTheme.colorScheme.surfaceContainer)
                                            .clickable { if (r.dir) descend(f) else openFile(f) }
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                    ) {
                                        Icon(
                                            iconFor(f, r.dir),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                r.name,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                rowSub(f, r),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        Box {
                                            var menuOpen by remember { mutableStateOf(false) }
                                            IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(32.dp)) {
                                                Icon(
                                                    Icons.Rounded.MoreVert,
                                                    "更多",
                                                    Modifier.size(17.dp),
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                                DropdownMenuItem(
                                                    modifier = Modifier.clip(RoundedCornerShape(10.dp)),
                                                    text = { Text(if (r.dir) "进入" else "打开", maxLines = 1) },
                                                    onClick = { menuOpen = false; if (r.dir) descend(f) else openFile(f) },
                                                    leadingIcon = {
                                                        Icon(if (r.dir) Icons.Rounded.Folder else Icons.Rounded.OpenInNew, null, Modifier.size(17.dp))
                                                    },
                                                )
                                                DropdownMenuItem(
                                                    modifier = Modifier.clip(RoundedCornerShape(10.dp)),
                                                    text = { Text("重命名", maxLines = 1) },
                                                    onClick = { menuOpen = false; renameText = f.name; renameTarget = f },
                                                    leadingIcon = { Icon(Icons.Rounded.DriveFileRenameOutline, null, Modifier.size(17.dp)) },
                                                )
                                                DropdownMenuItem(
                                                    modifier = Modifier.clip(RoundedCornerShape(10.dp)),
                                                    text = { Text("复制", maxLines = 1) },
                                                    onClick = {
                                                        menuOpen = false
                                                        clipboard = f to false
                                                        toast = "已复制，选择粘贴"
                                                    },
                                                    leadingIcon = { Icon(Icons.Rounded.ContentCopy, null, Modifier.size(17.dp)) },
                                                )
                                                DropdownMenuItem(
                                                    modifier = Modifier.clip(RoundedCornerShape(10.dp)),
                                                    text = { Text("剪切", maxLines = 1) },
                                                    onClick = {
                                                        menuOpen = false
                                                        clipboard = f to true
                                                        toast = "已剪切，选择粘贴"
                                                    },
                                                    leadingIcon = { Icon(Icons.Rounded.ContentPaste, null, Modifier.size(17.dp)) },
                                                )
                                                DropdownMenuItem(
                                                    modifier = Modifier.clip(RoundedCornerShape(10.dp)),
                                                    text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                                                    onClick = { menuOpen = false; deleteTarget = f },
                                                    leadingIcon = {
                                                        Icon(Icons.Rounded.Delete, null, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.error)
                                                    },
                                                )
                                                DropdownMenuItem(
                                                    modifier = Modifier.clip(RoundedCornerShape(10.dp)),
                                                    text = { Text("详情", maxLines = 1) },
                                                    onClick = { menuOpen = false; detailsTarget = f },
                                                    leadingIcon = { Icon(Icons.Rounded.Info, null, Modifier.size(17.dp)) },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    // 手机 FilesScreen 的 toast 胶囊（inverseSurface 底、2.2s 自动消失）
                    toast?.let { msg ->
                        Surface(
                            color = MaterialTheme.colorScheme.inverseSurface,
                            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                            shape = ShapeTokens.card,
                            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp),
                        ) {
                            Text(
                                msg,
                                Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            },
            secondary = {
                // 右板预览/编辑器切换走子页推入动画（手机文件库板内钻入预览瓦片同构；第十四批）
                AnimatedContent(
                    targetState = selected,
                    transitionSpec = { subPageTransitionSpec(targetState != null) },
                    label = "files-viewer-push",
                    modifier = Modifier.fillMaxSize(),
                ) { file ->
                    if (file == null) {
                        Column(
                            Modifier.fillMaxSize().padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                "选一个文件预览或编辑；新建 / 重命名 / 删除在左侧列表的 ⋮ 菜单。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        val verdict = openVerdict(file)
                        when {
                            verdict != null -> SystemOpenBoard(file, verdict)
                            routeOf(file) == FileRoute.EDITOR -> TextEditorBoard(
                                file = file,
                                text = editText,
                                dirty = editDirty,
                                saving = editSaving,
                                loaded = editLoaded,
                                onTextChange = { editText = it; editDirty = true },
                                onSave = { saveEdit() },
                            )
                            routeOf(file) == FileRoute.IMAGE -> ImageBoard(file)
                            routeOf(file) == FileRoute.OFFICE -> OfficeBoard(file)
                            else -> SystemOpenBoard(file, "桌面版暂无内置 PDF 渲染（挂账）；可用系统默认阅读器打开。")
                        }
                    }
                }
            },
        )
    }

    // ---------- 对话框（手机 FilesScreen 同构；全部挂 motionEnter 进场）----------

    if (showNew) {
        AlertDialog(
            onDismissRequest = { showNew = false },
            modifier = Modifier.motionEnter(),
            title = { Text("新建") },
            text = {
                Column {
                    // 手机 FilesScreen showNew：M3E 连体分段（文件 / 文件夹）
                    AppButtonGroup(
                        options = listOf("文件", "文件夹"),
                        selectedIndex = if (newKindFolder) 1 else 0,
                        onSelect = { newKindFolder = it == 1 },
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it },
                        singleLine = true,
                        label = { Text("名称") },
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = newName.isNotBlank(),
                    onClick = {
                        val name = newName.trim()
                        showNew = false
                        if (!safeFileName(name)) {
                            err = "名称不合法（不能含路径分隔符或 ..）：$name"
                        } else {
                            val target = File(cwd, name)
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    runCatching {
                                        if (newKindFolder) target.mkdirs() else target.createNewFile()
                                    }.getOrDefault(false)
                                }
                                if (ok) {
                                    tick++
                                    if (!newKindFolder && routeOf(target) == FileRoute.EDITOR) openFile(target)
                                } else {
                                    err = "创建失败：$name（可能同名已存在）"
                                }
                            }
                        }
                    },
                ) { Text("创建") }
            },
            dismissButton = { TextButton(onClick = { showNew = false }) { Text("取消") } },
        )
    }

    renameTarget?.let { f ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            modifier = Modifier.motionEnter(),
            title = { Text("重命名") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    label = { Text("文件名（含扩展名）") },
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = renameText.isNotBlank() && safeFileName(renameText.trim()),
                    onClick = {
                        val name = renameText.trim()
                        val target = File(f.parentFile, name)
                        renameTarget = null
                        if (name.isNotBlank() && target.absolutePath != f.absolutePath) {
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) { runCatching { f.renameTo(target) }.getOrDefault(false) }
                                if (ok) {
                                    if (selected == f) selected = target
                                    tick++
                                } else {
                                    err = "重命名失败：名称非法或同名文件已存在"
                                }
                            }
                        }
                    },
                ) { Text("重命名") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("取消") } },
        )
    }

    deleteTarget?.let { f ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            modifier = Modifier.motionEnter(),
            title = { Text(if (f.isDirectory) "删除文件夹" else "删除文件") },
            text = {
                Text(
                    if (f.isDirectory) "确定删除「${f.name}」及其全部内容吗？此操作不可恢复。"
                    else "确定删除「${f.name}」吗？此操作不可恢复。",
                )
            },
            confirmButton = {
                TextButton(onClick = { deleteTarget = null; doDelete(f) }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("取消") } },
        )
    }

    detailsTarget?.let { f ->
        AlertDialog(
            onDismissRequest = { detailsTarget = null },
            modifier = Modifier.motionEnter(),
            title = { Text("详情") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("路径：${f.absolutePath}", style = MaterialTheme.typography.bodySmall)
                    Text("类型：${if (f.isDirectory) "目录" else mimeOf(f.name)}", style = MaterialTheme.typography.bodySmall)
                    if (!f.isDirectory) Text("大小：${humanSize(f.length())}", style = MaterialTheme.typography.bodySmall)
                    Text(
                        "修改时间：" + SimpleDateFormat("yyyy年M月d日 HH:mm", Locale.getDefault()).format(Date(f.lastModified())),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = { TextButton(onClick = { detailsTarget = null }) { Text("知道了") } },
        )
    }
}

/** 文本编辑器右板（手机 TextEditorScreen embedded 同构：等宽 14sp/22sp + 保存三态）。 */
@Composable
private fun TextEditorBoard(
    file: File,
    text: String,
    dirty: Boolean,
    saving: Boolean,
    loaded: Boolean,
    onTextChange: (String) -> Unit,
    onSave: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        BoardHeader(
            title = file.name,
            subtitle = if (dirty) "有未保存修改（UTF-8 保存；GBK 读取兜底）" else "UTF-8 编码 · 已读取",
            actions = {
                TextButton(onClick = onSave) {
                    Text(if (saving) "保存中…" else if (dirty) "保存" else "已保存")
                }
            },
        )
        BoardRowDivider()
        if (loaded) {
            OutlinedTextField(
                value = text,
                onValueChange = onTextChange,
                modifier = Modifier.fillMaxSize().padding(12.dp),
                textStyle = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                    lineHeight = 22.sp,
                ),
                placeholder = { Text("文件为空，输入内容后点「保存」") },
            )
        }
    }
}

/** 图片预览右板（手机 ImageViewerScreen 的桌面直译：decodeToImageBitmap + Fit）。 */
@Composable
private fun ImageBoard(file: File) {
    var bmp by remember(file) { mutableStateOf<ImageBitmap?>(null) }
    var problem by remember(file) { mutableStateOf<String?>(null) }
    LaunchedEffect(file) {
        withContext(Dispatchers.IO) { runCatching { file.readBytes().decodeToImageBitmap() } }
            .onSuccess { bmp = it }
            .onFailure { problem = "图片读不出来：${it.message ?: "格式不支持"}" }
    }
    Column(Modifier.fillMaxSize()) {
        BoardHeader(title = file.name, subtitle = humanSize(file.length()))
        BoardRowDivider()
        Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
            val b = bmp
            if (b != null) {
                Image(
                    bitmap = b,
                    contentDescription = file.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Text(
                    problem ?: "读取中…",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Office 文本抽取预览右板（与 file_read_document 同一解析：DocumentReadTools.officeText）。 */
@Composable
private fun OfficeBoard(file: File) {
    var text by remember(file) { mutableStateOf<String?>(null) }
    var problem by remember(file) { mutableStateOf<String?>(null) }
    LaunchedEffect(file) {
        val t = withContext(Dispatchers.IO) { DocumentReadTools.officeText(file) }
        if (t != null) text = TextWindows.page(t, 0, 4000).render(file.name)
        else problem = "这个文档抽不出文本（可能损坏或不是标准 OOXML）"
    }
    Column(Modifier.fillMaxSize()) {
        BoardHeader(title = file.name, subtitle = "Office 文本预览 · ${humanSize(file.length())}")
        BoardRowDivider()
        val p = problem
        val t = text
        when {
            p != null -> Text(
                p,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(16.dp),
            )
            t == null -> Text(
                "读取中…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp),
            )
            else -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                Text(
                    t,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
    }
}

/** 打不开的文件的右板（PDF / 其他二进制）：明确原因 + 「用系统应用打开」（真能力，非假按钮）。 */
@Composable
private fun SystemOpenBoard(file: File, headline: String) {
    Column(Modifier.fillMaxSize()) {
        BoardHeader(title = file.name, subtitle = humanSize(file.length()))
        BoardRowDivider()
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                headline,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = {
                runCatching { java.awt.Desktop.getDesktop().open(file) }
            }) { Text("用系统应用打开") }
        }
    }
}
