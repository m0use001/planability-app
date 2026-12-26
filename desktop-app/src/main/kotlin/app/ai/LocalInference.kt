package app.ai

import io.github.m0use001.planability.desktop.core.model.ProviderClient
import io.github.m0use001.planability.desktop.core.model.SlotConfig
import io.github.m0use001.planability.desktop.core.model.SsrfGuard
import io.github.m0use001.planability.desktop.core.model.SseParser
import io.github.m0use001.planability.desktop.core.model.StreamEvent
import io.github.m0use001.planability.desktop.core.model.ToolCall
import io.github.m0use001.planability.desktop.core.model.DualSlotProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * 显式本地推理通道（M1）：127.0.0.1 上的 llama-server 等用户自起服务。
 *
 * 为什么不走内核 ProviderClient：SsrfGuard.requirePublicHttps 是 fail-closed
 * （只放公网 https），127.0.0.1/http 必被拒。这与 Electron `mcp.ts` 对本地 MCP 的
 * 例外同语义——**用户显式配置的本机端点不是 SSRF 外呼面**；SSRF 闸防的是把用户数据
 * 外呼到攻击者内网，而这里的目标地址来自壳层配置、不经模型。
 *
 * SSE 解析复用内核 SseParser（纯函数，与 Electron streamChat 算法一致），
 * 只换传输通道：http + 无 key + 不设读超时（流式长思考不能被砍）。
 */
class LocalInferenceClient(
    private val baseUrl: String,
    /** llama-server --api-key；缺省 sk-local（与 model_control/client.py 的缺省一致）。 */
    private val apiKey: String = "sk-local",
) {
    // 本地通道只收 http + 回环/私网（agentA 12-12 assign#1，内核侧 requireLocalHttp 已备好会红测试）：
    // 误配公网地址 = 本地通道变成绕过 requirePublicHttps 的明文外呼面——构造期即拒，不留到首次请求
    init { SsrfGuard.requireLocalHttp(baseUrl) }

    fun stream(body: JSONObject): Flow<StreamEvent> = flow {
        // SSE 客户端唯一负责流式协议：请求缺 stream 字段时补 true——否则 llama-server 回
        // 非流式纯 JSON，SseParser 只认 `data:` 前缀会把整条响应吞成零事件（finalText 空、
        // RunDone ok=true 假绿；2026-12-09 真模型 e2e 实锤，对照 curl 非流式成功）。
        if (!body.has("stream")) body.put("stream", true)
        val conn = try {
            val url = URL(baseUrl.trimEnd('/') + "/chat/completions")
            (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 0
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $apiKey")
            }
        } catch (e: Exception) {
            emit(StreamEvent.Failed("本地推理端点连不上：${e.message}", retriable = false))
            return@flow
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                emit(StreamEvent.Failed("本地推理 HTTP $code", retriable = false))
                return@flow
            }
            val parser = SseParser()
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                val buf = CharArray(2048)
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    parser.feed(String(buf, 0, n)).forEach { chunk ->
                        when (chunk) {
                            is SseParser.Chunk.Text ->
                                emit(StreamEvent.Text(chunk.value))
                            is SseParser.Chunk.Reasoning ->
                                emit(StreamEvent.Reasoning(chunk.value))
                            is SseParser.Chunk.ToolCall ->
                                emit(StreamEvent.Tools(
                                    listOf(ToolCall(chunk.id, chunk.name, chunk.arguments))))
                        }
                    }
                }
            }
            emit(StreamEvent.Finished(null))
        } catch (e: Exception) {
            emit(StreamEvent.Failed(e.message ?: "本地推理流中断", retriable = true))
        } finally {
            conn.disconnect()
        }
    }.flowOn(Dispatchers.IO)

    /**
     * 非流式单轮（worker 槽：摘要/记忆抽取/命名）。与 Electron `ai/chat.ts` callNonStream 同口径：
     * POST stream=false，取 choices[0].message.content。异常原样抛——调用方
     * （Summarizer.make / MemoryExtractor）各有「失败不炸主链」的兜底。
     */
    suspend fun callNonStream(system: String, user: String): String = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("model", modelName())
            .put("stream", false)
            .put("messages", org.json.JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", user)))
        val url = URL(baseUrl.trimEnd('/') + "/chat/completions")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 5000
            readTimeout = 120_000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Authorization", "Bearer $apiKey")
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) throw java.io.IOException("本地推理 HTTP $code")
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val msg = JSONObject(text).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
            msg?.optString("content", "") ?: ""
        } finally {
            conn.disconnect()
        }
    }

    private fun modelName(): String = "lfm25"
}

/** 本地版双槽：主/worker 都走 [LocalInferenceClient]（worker 未配置回落主槽语义同内核）。 */
class LocalDualSlotProvider(
    private val local: LocalInferenceClient,
    main: SlotConfig,
    worker: SlotConfig? = null,
) : DualSlotProvider(main = main, worker = worker) {
    override fun streamMain(body: JSONObject): Flow<StreamEvent> = local.stream(body)
    override fun streamWorker(body: JSONObject): Flow<StreamEvent> = local.stream(body)

    /**
     * worker 槽非流式（摘要/记忆抽取/命名共用）也必须走本地通道。
     * 曾经漏 override：父类 `summarize` 拿回落后的 remote SlotConfig 调 `callNonStream`，
     * local 模式下必报「尚未配置 API Key」——P3 批2 summarizer 与批4 记忆抽取的 worker
     * 通道在真机链路里从未真正通过过（单测全用 fake summarizer 所以没红）。
     */
    override suspend fun summarize(system: String, user: String): String =
        local.callNonStream(system, user)
}
