package io.github.m0use001.planability.ui.info

import android.annotation.SuppressLint
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.m0use001.planability.ai.office.ExportStore
import io.github.m0use001.planability.core.RemoteImage
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 视觉组件卡：```image（JSON）/ ```svg / ```html（原文）三种围栏的渲染。
 *
 * 安全口径（与 DocxHtmlPreview 一致并再加一条）：
 *  - 气泡内的 HTML/SVG 一律跑在**硬沙盒** WebView：禁 file/content 访问、禁网络、
 *    禁 DOM 存储；JS 只保留一个 onHeight 桥（量高度用，别无其它方法）；
 *  - 「全屏」把原文落到当前会话目录再走既有 HtmlDocScreen/ImageViewerScreen——
 *    用户主动点开，才允许同目录资源加载；
 *  - 远程图片经 [RemoteImage]（公网闸+IP 校验+逐跳重定向复检）下载到会话目录。
 */
@Composable
fun VisualCard(seg: ChatSegment, sessionId: Long, onOpenFile: (String) -> Unit) {
    when (seg) {
        is ChatSegment.Card -> if (seg.type == "image") ImageCard(seg.json, sessionId, onOpenFile)
        is ChatSegment.RawCard -> when (seg.type) {
            "svg" -> SvgCard(seg.body, sessionId, onOpenFile)
            "html" -> HtmlCard(seg.body, sessionId, onOpenFile)
        }
        else -> {}
    }
}

// ---------- 共用：会话目录落盘与 exports 路径换算 ----------

private fun sha8(s: String): String =
    MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }.take(12)

/** 把文本落到当前会话目录，返回 `exports/...` 虚拟路径（openFilePreview 只认这个前缀）。 */
private suspend fun saveSessionText(
    context: android.content.Context, sessionId: Long, sub: String, name: String, body: String
): String {
    val dir = File(ExportStore.dirFor(context, sessionId), sub).apply { mkdirs() }
    File(dir, name).writeText(body)
    return "exports/$sub/$name"
}

/** 已在会话目录里的文件 → exports 相对路径；不在的（外部绝对路径）拷一份进去。 */
private suspend fun toExportsPath(
    context: android.content.Context, sessionId: Long, file: File
): String = withContext(Dispatchers.IO) {
    val dir = ExportStore.dirFor(context, sessionId)
    val rel = runCatching { file.relativeTo(dir).path }.getOrNull()
    if (rel != null && !rel.startsWith("..")) {
        "exports/" + rel.replace(File.separatorChar, '/')
    } else {
        val media = File(dir, "media").apply { mkdirs() }
        val dst = File(media, file.name)
        if (!dst.exists()) runCatching { file.copyTo(dst) }
        "exports/media/${file.name}"
    }
}

// ---------- 图片卡（```image {"url"|"path","title"}） ----------

private class ImgLoad(val file: File? = null, val error: String? = null)

@Composable
private fun ImageCard(json: JSONObject, sessionId: Long, onOpenFile: (String) -> Unit) {
    val ctx = LocalContext.current
    val title = json.optString("title").trim()
    val url = json.optString("url").trim()
    val path = json.optString("path").trim()
    if (url.isBlank() && path.isBlank()) return

    val load = produceState(ImgLoad(), url, path, sessionId) {
        value = runCatching {
            val f = when {
                url.isNotBlank() -> RemoteImage.fetch(ctx, sessionId, url)
                path.startsWith("exports/") -> ExportStore.resolveExisting(ctx, sessionId, path)
                // 用户附件主通道（相册选图就复制在 filesDir/attachments/）
                path.startsWith("attachments/") -> File(ctx.filesDir, path).takeIf { it.isFile }
                // 绝对路径：应用私有目录可读；/sdcard 公共区无「所有文件访问」权限时
                // 会在解码期失败——ImageCard 的报错文案已区分这两种情况
                else -> File(path).takeIf { it.isFile }
            } ?: error("找不到图片文件")
            ImgLoad(file = f)
        }.getOrElse { ImgLoad(error = it.message ?: "加载失败") }
    }.value

    CompCard(icon = Icons.Rounded.Image, label = title.ifBlank { "图片" }, status = null, onCopyAll = null) {
        val f = load.file
        when {
            f != null && f.extension.equals("svg", true) ->
                SvgFilePreview(f, onOpen = {
                    kotlinx.coroutines.MainScope().launch {
                        onOpenFile(toExportsPath(ctx, sessionId, f))
                    }
                })
            f != null -> BitmapImage(f, onOpen = {
                kotlinx.coroutines.MainScope().launch {
                    onOpenFile(toExportsPath(ctx, sessionId, f))
                }
            })
            else -> Text(
                load.error ?: "加载中…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun BitmapImage(file: File, onOpen: () -> Unit) {
    val bmp = produceState<ImageBitmap?>(null, file) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                var sample = 1
                val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
                while (maxDim / (sample * 2) >= 2048) sample *= 2
                BitmapFactory.decodeFile(
                    file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample }
                )?.asImageBitmap()
            }.getOrNull()
        }
    }.value
    if (bmp != null) {
        Image(
            bitmap = bmp,
            contentDescription = file.name,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 320.dp)
                .clip(RoundedCornerShape(10.dp))
                .clickable(onClick = onOpen)
        )
    } else {
        Text(
            "无法读取或解码（格式不支持，或该路径需要存储权限）",
            style = MaterialTheme.typography.bodySmall
        )
    }
}

// ---------- SVG 卡（```svg 原文） ----------

/**
 * 从 SVG 源码取**固有宽高比**（优先 viewBox 的 w/h，退而求其次用 width/height 属性），
 * 用于让预览卡的高度贴着图走。2026-12-03 用户「矢量图显示太糟糕了」：原来固定 240dp 高
 * 的框塞一张 720×230 的宽图，图上边一小条、下边一大片空白。取不到就按 16:9 兜底，并
 * 把比例收敛到 [0.4, 4]，避免病态比例把卡片拉成奇怪形状。纯函数，单测见 VisualCardParseTest。
 */
internal fun svgAspectRatio(svg: String): Float {
    // 只在 <svg ...> 开标签里找尺寸，避免误取子元素上的 stroke-width 之类
    val tag = Regex("""<svg\b[^>]*>""", RegexOption.IGNORE_CASE).find(svg)?.value ?: svg.take(400)
    // viewBox="minX minY w h"（最可靠，SVG 一般都有）
    val vb = Regex("""viewBox\s*=\s*["']\s*[-+0-9.eE]+\s+[-+0-9.eE]+\s+([-+0-9.eE]+)[\s,]+([-+0-9.eE]+)""")
        .find(tag)
    var w = vb?.groupValues?.getOrNull(1)?.toFloatOrNull()
    var h = vb?.groupValues?.getOrNull(2)?.toFloatOrNull()
    if (w == null || h == null || w <= 0f || h <= 0f) {
        w = Regex("""\bwidth\s*=\s*["']\s*([0-9.]+)""").find(tag)?.groupValues?.getOrNull(1)?.toFloatOrNull()
        h = Regex("""\bheight\s*=\s*["']\s*([0-9.]+)""").find(tag)?.groupValues?.getOrNull(1)?.toFloatOrNull()
    }
    val ratio = if (w != null && h != null && h > 0f) w / h else 16f / 9f
    return ratio.coerceIn(0.4f, 4f)
}

@Composable
private fun SvgCard(body: String, sessionId: Long, onOpenFile: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val ratio = remember(body) { svgAspectRatio(body) }
    CompCard(icon = Icons.Rounded.Image, label = "矢量图", status = null, onCopyAll = null) {
        // 按图本身比例定高（不再固定 240dp），宽图不会被压成一小条 + 留白
        StaticSvg(body, Modifier.fillMaxWidth().aspectRatio(ratio))
        Spacer(Modifier.height(4.dp))
        Row {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = {
                scope.launch {
                    onOpenFile(saveSessionText(ctx, sessionId, "media", "visual-${sha8(body)}.svg", body))
                }
            }) { Text("全屏查看", style = MaterialTheme.typography.labelMedium) }
        }
    }
}

@Composable
private fun SvgFilePreview(file: File, onOpen: () -> Unit) {
    val body = remember(file) { runCatching { file.readText() }.getOrDefault("") }
    val ratio = remember(body) { svgAspectRatio(body) }
    Column {
        StaticSvg(body, Modifier.fillMaxWidth().aspectRatio(ratio))
        Row {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onOpen) { Text("全屏查看", style = MaterialTheme.typography.labelMedium) }
        }
    }
}

/** 静态 SVG：禁 JS 的 WebView，只负责矢量排版，无任何脚本面。 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun StaticSvg(svg: String, modifier: Modifier) {
    val html = remember(svg) {
        // width:100% + height:auto：外层 aspectRatio 已按图比例定好盒子，这样图正好铺满、
        // 有 viewBox 时按 preserveAspectRatio(默认 xMidYMid meet) 居中不变形。
        "<!DOCTYPE html><html><head><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<style>body{margin:0;background:transparent}svg{display:block;width:100%;height:auto}</style></head><body>$svg</body></html>"
    }
    AndroidView(
        modifier = modifier.clip(RoundedCornerShape(10.dp)),
        factory = { c ->
            WebView(c).apply {
                settings.javaScriptEnabled = false
                settings.allowFileAccess = false
                settings.allowFileAccessFromFileURLs = false
                settings.allowUniversalAccessFromFileURLs = false
                settings.blockNetworkLoads = true
                settings.allowContentAccess = false
                settings.domStorageEnabled = false
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
            }
        },
        onRelease = { it.destroy() }
    )
}

// ---------- HTML 交互卡（```html 原文） ----------

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun HtmlCard(body: String, sessionId: Long, onOpenFile: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var heightDp by remember { mutableIntStateOf(220) }
    val doc = remember(body) {
        if (body.contains("<html", ignoreCase = true)) body
        else "<!DOCTYPE html><html><head><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<style>body{margin:8px;font-family:system-ui,sans-serif}</style></head><body>$body</body></html>"
    }
    CompCard(icon = Icons.Rounded.Code, label = "交互页面", status = null, onCopyAll = null) {
        // 硬沙盒：DocxHtmlPreview 同款禁网/禁文件/禁内容/禁存储；唯一 JS 桥只有 onHeight。
        AndroidView(
            modifier = Modifier.fillMaxWidth().height(heightDp.dp).clip(RoundedCornerShape(10.dp)),
            factory = { c ->
                WebView(c).apply {
                    settings.javaScriptEnabled = true
                    settings.allowFileAccess = false
                    settings.allowFileAccessFromFileURLs = false
                    settings.allowUniversalAccessFromFileURLs = false
                    settings.blockNetworkLoads = true
                    settings.allowContentAccess = false
                    settings.domStorageEnabled = false
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    addJavascriptInterface(object : Any() {
                        @JavascriptInterface
                        fun onHeight(h: Int) {
                            Handler(Looper.getMainLooper()).post {
                                heightDp = h.coerceIn(60, 1200)
                            }
                        }
                    }, "AndroidHeight")
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String?) {
                            view.evaluateJavascript(HEIGHT_SCRIPT, null)
                        }

                        // 卡片内一切跳转都不放行（禁网之下本来也加载不了，双保险）
                        override fun shouldOverrideUrlLoading(
                            view: WebView, request: android.webkit.WebResourceRequest
                        ): Boolean = true
                    }
                    loadDataWithBaseURL(null, doc, "text/html", "utf-8", null)
                }
            },
            onRelease = {
                runCatching { it.removeJavascriptInterface("AndroidHeight") }
                it.destroy()
            }
        )
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "离线沙盒运行 · 无网络访问",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.weight(1f))
            TextButton(onClick = {
                scope.launch {
                    onOpenFile(saveSessionText(ctx, sessionId, "html", "visual-${sha8(doc)}.html", doc))
                }
            }) { Text("全屏", style = MaterialTheme.typography.labelMedium) }
        }
    }
}

/** 量高度：首报 + ResizeObserver 跟踪（交互引起的高度变化也能自适应）。 */
private const val HEIGHT_SCRIPT = """
(function(){
  function report(){ try{ AndroidHeight.onHeight(Math.ceil(document.body.getBoundingClientRect().height+8)); }catch(e){} }
  try{ if (window.ResizeObserver) new ResizeObserver(report).observe(document.body); }catch(e){}
  report(); setTimeout(report, 300);
})();
"""
