package io.github.m0use001.planability.core

import android.content.Context
import io.github.m0use001.planability.ai.office.ExportStore
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 图片卡（```image {"url":…}```）的远程取图器。
 *
 * 与 `web_fetch` 的区别：这里拿的是**二进制图片**，要落盘缓存给 Compose 解码，
 * 所以除了 [SafeUrl] 的字面闸，还多两道：
 *  ① 连接前把 host 解析成 IP，拒环回/私网/链路本地/组播——字面闸管不了
 *    「域名解析到内网」这种 DNS rebinding（[SafeUrl] 注释里明示的局限，这里补上）；
 *  ② 重定向**不交给 OkHttp 自动跟**，逐跳人工处理，每一跳重新过两道闸——
 *    公网图床 302 到内网地址是常见逃逸路径。
 *
 * 其余约束：Content-Type 必须 image 系、≤10MB、15s 超时、写 `.part` 成功后改名。
 * 缓存按 url 的 SHA-256 落在 `ExportStore.dirFor()/media/`，同图不重复下载。
 */
object RemoteImage {

    private const val MAX_BYTES = 10L * 1024 * 1024
    private const val MAX_HOPS = 3

    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /** 取图成功返回本地文件；任何闸不通过/网络失败都以异常信息说明原因（UI 显示失败占位）。 */
    suspend fun fetch(context: Context, sessionId: Long, url: String): File = withContext(Dispatchers.IO) {
        val dir = File(ExportStore.dirFor(context, sessionId), "media").apply { mkdirs() }
        val key = md5(url)
        // 命中缓存直接回（同 URL 不重复下载；.part 是半成品不算）
        dir.listFiles()?.firstOrNull {
            it.isFile && it.name.startsWith("$key.") && !it.name.endsWith(".part")
        }?.let { return@withContext it }

        var current = url
        for (hop in 0..MAX_HOPS) {
            require(SafeUrl.isAllowed(current)) { "地址未通过安全校验（仅允许公网 http/https）" }
            requirePublicHost(current)
            client.newCall(Request.Builder().url(current).build()).execute().use { resp ->
                if (resp.code in 300..399) {
                    val next = resp.header("Location") ?: error("重定向缺少 Location")
                    current = URI(current).resolve(next).toString()
                    return@use
                }
                require(resp.isSuccessful) { "HTTP ${resp.code}" }
                val ct = resp.header("Content-Type").orEmpty()
                    .substringBefore(';').trim().lowercase()
                require(ct.startsWith("image/")) { "目标不是图片（Content-Type: $ct）" }
                val body = resp.body ?: error("响应没有内容")
                require(body.contentLength() <= MAX_BYTES) { "图片超过 10MB，未下载" }
                val dst = File(dir, "$key.${extOf(ct, current)}")
                val part = File(dst.absolutePath + ".part")
                body.byteStream().use { input ->
                    FileOutputStream(part).use { os ->
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            require(total <= MAX_BYTES) { "图片超过 10MB，已中止" }
                            os.write(buf, 0, n)
                        }
                    }
                }
                check(part.renameTo(dst)) { "保存失败（${dst.name}）" }
                return@withContext dst
            }
        }
        error("重定向超过 $MAX_HOPS 次，已放弃")
    }

    /** host 解析成 IP 后仍必须是公网地址；解析失败按 fail-closed 拒绝。 */
    internal fun requirePublicHost(url: String) {
        val host = URI(url).host?.lowercase()?.trim('[', ']')
            ?: throw IllegalArgumentException("地址缺少 host")
        val ips = runCatching { InetAddress.getAllByName(host) }.getOrNull()
            ?: throw IllegalArgumentException("无法解析主机：$host")
        for (ip in ips) {
            require(
                !ip.isLoopbackAddress && !ip.isSiteLocalAddress && !ip.isLinkLocalAddress &&
                    !ip.isAnyLocalAddress && !ip.isMulticastAddress
            ) { "主机解析到内网/保留地址，已拒绝：$host" }
        }
    }

    private fun extOf(contentType: String, url: String): String = when (contentType) {
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        "image/svg+xml" -> "svg"
        "image/avif" -> "avif"
        else -> URI(url).path?.substringAfterLast('.', "")?.lowercase()
            ?.takeIf { it.length in 2..4 && it.all { c -> c.isLetterOrDigit() } } ?: "img"
    }

    private fun md5(s: String): String {
        // 只作缓存键，不做完整性保护；仍用 SHA-256 避免弱哈希
        val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }
}
