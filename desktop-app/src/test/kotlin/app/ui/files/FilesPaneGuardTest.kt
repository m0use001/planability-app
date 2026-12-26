package app.ui.files

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 第十二批门：文件库写面 + 文档预览族（手机 FilesScreen / TextEditorScreen /
 * FileLibraryScreen / FileViewerRoute 源码为构图真源）。
 *
 * 每条都做过植入故障验证（见 ◆/phone-c.md 第十二批记录）：
 * 删 GBK 兜底 → 编辑断言红；删 routeOf 的 OFFICE 分支 → 路由断言红；
 * 划掉文本集合的任一项 → 与手机 FileKinds 对账红；撤掉外层双板头判断 → 双板头断言红。
 */
class FilesPaneGuardTest {

    private fun repoFile(vararg candidates: String): File {
        for (c in candidates) {
            val f = File(c)
            if (f.isFile) return f
        }
        throw AssertionError("源码不在了（候选：${candidates.joinToString(" / ")}）")
    }

    private val src: String by lazy {
        repoFile(
            "src/main/kotlin/app/ui/files/FilesPane.kt",
            "desktop-app/src/main/kotlin/app/ui/files/FilesPane.kt",
        ).readText(Charsets.UTF_8).replace("\r\n", "\n")
    }

    private val profileSrc: String by lazy {
        repoFile(
            "src/main/kotlin/app/ui/profile/ProfilePane.kt",
            "desktop-app/src/main/kotlin/app/ui/profile/ProfilePane.kt",
        ).readText(Charsets.UTF_8).replace("\r\n", "\n")
    }

    // ---------- 1. 写面（手机 FilesScreen：新建/重命名/删除/复制/剪切/粘贴/详情）----------

    @Test
    fun `write face mirrors phone file manager (batch 12)`() {
        // 新建对话框 = 手机 showNew（AppButtonGroup 文件/文件夹 + 名称）
        assertTrue("AppButtonGroup(" in src && "listOf(\"文件\", \"文件夹\")" in src, "新建对话框缺文件/文件夹分段（手机 showNew 同构）")
        assertTrue("createNewFile()" in src && "mkdirs()" in src, "新建要真建文件/目录")
        // 重命名
        assertTrue("renameTo(target)" in src, "重命名必须真 renameTo")
        assertTrue("\"文件名（含扩展名）\"" in src, "重命名对话框标签与手机同源")
        // 删除 = 二次确认 + 手机原文案（不可恢复）
        assertTrue("deleteRecursive(" in src, "删除必须递归删目录")
        assertTrue("此操作不可恢复" in src, "删除确认必须明说不可恢复（手机同文案）")
        assertTrue("删除文件夹" in src && "删除文件" in src, "目录/文件删除确认标题与手机同构")
        // 剪贴板：复制/剪切/粘贴 + 板头粘贴键（手机 FilesScreen 顶栏同构）
        assertTrue("doPaste()" in src && "copyRecursive(" in src, "粘贴必须真拷贝（手机 doPaste 同构）")
        assertTrue("Icons.Rounded.ContentPaste" in src && "Icons.Rounded.ContentCopy" in src, "剪贴板图标缺失")
        assertTrue("enabled = clipboard != null" in src, "无内容可粘贴时键必须禁用")
        // 详情 = 路径/类型/大小/修改时间（手机 showDetails 同构）
        assertTrue("\"路径：" in src && "\"类型：" in src && "\"大小：" in src && "\"修改时间：" in src, "详情对话框缺字段")
        // 所有对话框必须挂进场动效（第十二批新增的 4 个 AlertDialog 同 MotionParity 纪律）
        assertEquals(4, Regex("""modifier = Modifier\.motionEnter\(\)""").findAll(src).count(), "新对话框必须都挂 motionEnter（4 处）")
        // 写面是用户直操作，不许挂审批执行面（AI 工具写面才走 ApprovalBroker）。
        // 钉调用形态（构造性判据）而不是类名：KDoc 里会提到 LibraryFsTools/ApprovalBroker 作对照。
        assertTrue("ToolExecutor" !in src && "ApprovalBroker(" !in src && "ex.register(" !in src, "UI 直写不许走 AI 工具执行面（审批卡链）")
    }

    @Test
    fun `file names are confined to the library root (batch 12)`() {
        // 纯函数行为门：库根 confine 第一道闸
        assertTrue(safeFileName("笔记.md"))
        assertTrue(safeFileName("报告2026.docx"))
        for (bad in listOf("", " ", ".", "..", "../evil", "a/b", "a\\b", "x..y")) {
            assertTrue(!safeFileName(bad), "非法名必须拒：$bad")
        }
        // 新建/重命名都过这道闸（构造性判据：调用点存在）
        assertTrue(src.contains("if (!safeFileName(name))"), "新建没走 safeFileName")
        assertTrue(src.contains("safeFileName(renameText.trim())"), "重命名没走 safeFileName")
    }

    // ---------- 2. 文本编辑器（手机 TextEditorScreen 同构）----------

    @Test
    fun `text editor mirrors phone TextEditorScreen (batch 12)`() {
        assertTrue("Charset.forName(\"GBK\")" in src, "GBK 兜底没了（手机 TextEditorScreen 同源）")
        assertTrue("contains('\\uFFFD')" in src, "替换符判定没了（GBK 回退的触发条件）")
        assertTrue("\"保存中…\"" in src && "\"已保存\"" in src, "保存三态文案与手机同源（保存中…/保存/已保存）")
        assertTrue("writeText(snap, Charsets.UTF_8)" in src, "保存必须统一 UTF-8 落盘")
        assertTrue("FontFamily.Monospace" in src && "fontSize = 14.sp" in src && "lineHeight = 22.sp" in src, "等宽 14/22 排版与手机同源")
        assertTrue("\"文件为空，输入内容后点「保存」\"" in src, "空文件占位符与手机逐字同源")
    }

    @Test
    fun `readTextCompat falls back to GBK on mojibake (batch 12)`() {
        val dir = java.nio.file.Files.createTempDirectory("gbk").toFile()
        val gbk = File(dir, "gbk.txt")
        gbk.writeBytes("中文笔记".toByteArray(charset("GBK")))
        assertEquals("中文笔记", readTextCompat(gbk), "GBK 文件必须能读回中文（UTF-8 解码出替换符 → 回退 GBK）")
        val utf = File(dir, "utf.txt")
        utf.writeText("正常 UTF-8 文本", Charsets.UTF_8)
        assertEquals("正常 UTF-8 文本", readTextCompat(utf))
        assertEquals("", readTextCompat(File(dir, "missing.txt")), "读失败必须空串兜底不抛")
        dir.deleteRecursively()
    }

    // ---------- 3. 预览族路由与诚实性 ----------

    @Test
    fun `preview family routes honestly (batch 12)`() {
        val dir = java.nio.file.Files.createTempDirectory("route").toFile()
        fun f(name: String) = File(dir, name).apply { writeText("x", Charsets.UTF_8) }
        assertEquals(FileRoute.EDITOR, routeOf(f("a.md")))
        assertEquals(FileRoute.EDITOR, routeOf(f("a.kt")))
        assertEquals(FileRoute.IMAGE, routeOf(f("a.png")))
        assertEquals(FileRoute.OFFICE, routeOf(f("a.docx")))
        assertEquals(FileRoute.OFFICE, routeOf(f("a.xlsx")))
        assertEquals(FileRoute.OFFICE, routeOf(f("a.pptx")))
        assertEquals(FileRoute.PDF, routeOf(f("a.pdf")))
        assertEquals(FileRoute.UNSUPPORTED, routeOf(f("a.zip")))
        assertTrue("file_read_document" in (openVerdict(f("a.zip")) ?: ""))
        // 实现接线（构造性判据）：office 复用 core 同一解析、图片真解码、PDF 给真系统打开而不是假渲染
        assertTrue("DocumentReadTools.officeText(file)" in src, "Office 预览必须复用 file_read_document 同一解析（单一真源）")
        assertTrue("decodeToImageBitmap()" in src, "图片预览必须真解码")
        assertTrue("Desktop.getDesktop().open(file)" in src, "PDF/二进制必须给系统打开的真能力")
        assertTrue("PdfRenderer" !in src, "桌面没有 PdfRenderer，不许假装内置 PDF 渲染")
        assertEquals("application/pdf", mimeOf("x.PDF"), "mime 判定大小写不敏感")
        assertEquals("text/markdown", mimeOf("readme.md"))
        dir.deleteRecursively()
    }

    // ---------- 4. 文本扩展名与手机 FileKinds 逐项对账 ----------

    @Test
    fun `EDITOR_TEXT_EXTS matches phone FileKinds TEXT_EXTS (batch 12)`() {
        val phone = repoFile(
            "../app/src/main/java/io/github/m0use001/planability/core/FileKinds.kt",
            "app/src/main/java/io/github/m0use001/planability/core/FileKinds.kt",
        ).readText(Charsets.UTF_8)
        fun parse(srcText: String, decl: String): Set<String> {
            val start = srcText.indexOf(decl)
            assertTrue(start >= 0, "找不到集合声明：$decl")
            val body = srcText.substring(start).substringAfter("setOf(").substringBefore(")")
            return Regex("\"([^\"]+)\"").findAll(body).map { it.groupValues[1] }.toSet()
        }
        val phoneExts = parse(phone, "val TEXT_EXTS: Set<String> = setOf(")
        assertTrue(phoneExts.size > 80, "手机 TEXT_EXTS 解析异常（只有 ${phoneExts.size} 项）")
        assertEquals(phoneExts, EDITOR_TEXT_EXTS, "桌面可编辑扩展名必须与手机 FileKinds.TEXT_EXTS 逐项一致")
    }

    // ---------- 5. 「我的 → 文件库」双板头修复 ----------

    @Test
    fun `profile entry avoids double header (batch 12)`() {
        assertTrue(
            "if (sub != ProfileSub.FileLibrary)" in profileSrc,
            "「我的 → 文件库」外层 BoardSubHeader 没让位——双板头回来了",
        )
        assertTrue("FilesPane(wiring, Modifier.fillMaxSize(), onBack = onBack)" in profileSrc, "文件库板头没接返回回调")
        assertTrue("onBack: (() -> Unit)? = null" in src, "FilesPane 缺 onBack 参数")
    }
}
