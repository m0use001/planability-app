package io.github.m0use001.planability.desktop.core.rag

import io.github.m0use001.planability.desktop.core.model.SsrfGuard
import io.github.m0use001.planability.desktop.core.store.JsonStore
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 向量模型的存放、按需下载与「当前生效模型」选择（桌面版），对齐手机端 `ai/embed/ModelStore.kt`。
 *
 * - 模型**不进仓库**：`dataDir/kb/<modelId>/model.onnx`（+vocab.txt），按需下载；
 * - 安全三闸逐条照抄：仅 https、host 必须在白名单、解析形状过 [SsrfGuard.isPrivateHost]
 *   拒绝环回/私网（防以后 url 改成可配置项时被指向内网）；
 * - 大文件断点续传：写 `xxx.part`，重下带 `Range` 接着传（手机 590MB 的教训，桌面 24MB 也照做）；
 * - 「当前模型」走 JsonStore kv `kb.model`（壳层设置页写入口即接热生效口 b26a7922）；
 *   `off` = 明确关闭语义路，kb_ask 退回纯词面并**如实标注**，不静默。
 */
/** 测试注入口：子类覆写 [isReady]/[dir] 即可在无真模型文件时驱动 SemanticKb 全链路（单测不背 22MB 假权重）。 */
open class ModelStore(private val store: JsonStore, private val dataDir: File) {

	companion object {
		const val KEY = "kb.model"
		private val ALLOWED_HOSTS = setOf("hf-mirror.com", "huggingface.co")

		/** 体积达标才算可用：不同源的量化版本略有出入，允许 15% 误差（手机同款判据）。 */
		fun minBytes(model: EmbeddingModel): Long = (model.approxMb.toLong() * 1_048_576L * 0.85).toLong()

		/** 下载 URL 安全校验：https + 白名单 host + 非私网 + 拒点分/数字/0x 变形。抛 IllegalArgumentException。 */
		fun assertAllowedUrl(raw: String): URI {
			val uri = runCatching { URI(raw) }.getOrElse { throw IllegalArgumentException("模型源 URL 不合法：$raw") }
			if (!uri.scheme.equals("https", ignoreCase = true)) throw IllegalArgumentException("模型源只允许 https：$raw")
			val host = (uri.host ?: "").lowercase().trimEnd('.')
			if (host.isEmpty() || host.all { it.isDigit() } || host.startsWith("0x")) {
				throw IllegalArgumentException("模型源 host 写法可疑：$host")
			}
			if (host !in ALLOWED_HOSTS) throw IllegalArgumentException("模型源不在白名单（hf-mirror.com / huggingface.co）：$host")
			if (SsrfGuard.isPrivateHost(host)) throw IllegalArgumentException("模型源指向本机/私网：$host")
			return uri
		}
	}

	private val client by lazy {
		OkHttpClient.Builder()
			.connectTimeout(20, TimeUnit.SECONDS)
			.readTimeout(180, TimeUnit.SECONDS)
			.build()
	}

	fun dir(model: EmbeddingModel): File = File(dataDir, "kb/" + model.id).apply { mkdirs() }
	fun modelFile(model: EmbeddingModel): File = File(dir(model), "model.onnx")

	/** 全部附加文件的本地落点（词表随模型走：bge 是 vocab.txt，Qwen3 是 vocab.json+merges.txt）。 */
	fun localFiles(model: EmbeddingModel): List<File> = model.extraFiles.map { File(dir(model), it.second) }

	/**
	 * 测试可覆写：单测不背 22MB 假权重。判据 = 主权重达标 + **每个**附加文件在场
	 * （≥1KB 防半截；WordPiece 词表残缺由 BertWordPiece 的行数下限再兜一道）。
	 */
	open fun isReady(model: EmbeddingModel): Boolean {
		val f = modelFile(model)
		return f.exists() && f.length() >= minBytes(model) &&
			model.extraFiles.all { (_, name) -> File(dir(model), name).let { it.isFile && it.length() >= 1024 } }
	}

	/** 用户选的模型 id；null/`off` = 语义路关闭。 */
	fun selectedId(): String? = store.kvGet(KEY)?.trim()?.takeIf { it.isNotEmpty() && !it.equals("off", true) }

	open fun selected(): EmbeddingModel? = selectedId()?.let { EmbeddingModels.byId(it) }

	fun select(model: EmbeddingModel?) {
		if (model == null) store.kvPut(KEY, "off") else store.kvPut(KEY, model.id)
	}

	/** 下载一个文件（断点续传 + 白名单校验 + 5xx 有限重试）；失败抛异常带 HTTP 码。 */
	fun downloadFile(url: String, dst: File) {
		assertAllowedUrl(url)
		dst.parentFile?.mkdirs()
		val part = File(dst.absolutePath + ".part")
		if (dst.isFile && dst.length() >= 1024) return   // 已有达标副本就不重下
		// 5xx 是镜像（hf-mirror）的常见瞬时病：590MB 大文件值得原地重试三次再喊失败
		var lastCode = -1
		repeat(3) { attempt ->
			if (dst.isFile && dst.length() >= 1024) return
			var from = if (part.isFile) part.length() else 0L
			if (from > 0 && from >= dst.length()) {
				// part 比目标还大 = 上次异常残留，重头来
				part.delete(); from = 0
			}
			val req = Request.Builder().url(url)
				.apply { if (from > 0) header("Range", "bytes=$from-") }
				.header("User-Agent", "Planability-Desktop/1.0")
				.build()
			client.newCall(req).execute().use { resp ->
				if (resp.code in 500..599) { lastCode = resp.code; return@use }   // 落到下轮重试
				if (!resp.isSuccessful && !(from > 0 && resp.code == 206)) {
					throw RuntimeException("下载失败 HTTP ${resp.code}：$url")
				}
				if (from > 0 && resp.code != 206) { from = 0; part.delete() }   // 源不支持 Range → 重头
				val body = resp.body ?: throw RuntimeException("空响应体：$url")
				FileOutputStream(part, from > 0).use { out ->
					body.byteStream().use { input ->
						val buf = ByteArray(64 * 1024)
						while (true) {
							val n = input.read(buf)
							if (n < 0) break
							out.write(buf, 0, n)
						}
					}
				}
				if (!part.renameTo(dst)) throw RuntimeException("落地失败（目标被占用？）：${dst.name}")
			}
			if (dst.isFile && dst.length() >= 1024) return           // 本轮已下完，不再退避
			if (attempt < 2) Thread.sleep((2L shl attempt) * 1000)   // 2s, 4s 退避
		}
		throw RuntimeException("下载失败 HTTP $lastCode（重试 3 次仍 5xx）：$url")
	}

	/** 下齐一个模型（词表 + 主权重）。[onLabel] 给设置页报当前在下什么。 */
	fun download(model: EmbeddingModel, onLabel: (String) -> Unit = {}) {
		model.extraFiles.forEach { (url, name) ->
			val f = File(dir(model), name)
			if (!f.isFile || f.length() < 1024) {
				onLabel("分词器 $name")
				downloadFile(url, f)
			}
		}
		if (!isReady(model)) {
			onLabel("模型 ${model.label}")
			downloadFile(model.modelUrl, modelFile(model))
		}
		require(isReady(model)) { "下载完成但体积不达标（${modelFile(model).length()} < ${minBytes(model)}）——源不对或传输被截断" }
	}
}
