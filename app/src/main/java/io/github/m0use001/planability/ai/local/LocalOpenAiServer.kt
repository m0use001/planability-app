package io.github.m0use001.planability.ai.local

import android.content.Context
import android.util.Log
import com.geniex.sdk.bean.ChatMessage
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.InputStream
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/**
 * 极简 OpenAI 兼容 server（阶段 1 防腐层）——只实现 AiClient 需要的端点：
 *   GET  /v1/models
 *   POST /v1/chat/completions   （stream=true 走 SSE：`data:{chunk}` / `data:[DONE]`，与 AiStream.kt 对齐）
 * 绑 127.0.0.1（network_security_config 已放行 loopback cleartext），进程内无鉴权。
 * 并发：全局互斥——llama.cpp 一次只跑一路，第二路排队等待（worker 槽调用本来低频串行）。
 * 阶段 1 不支持：tool_calls / cancel / /v1/completions（AiClient 当前不发这些）。
 */
object LocalOpenAiServer {
    private const val TAG = "LocalOpenAiServer"
    const val PORT = 18181

    private var serverSocket: ServerSocket? = null
    private var appContext: Context? = null
    private val genMutex = Mutex()
    private val reqIds = AtomicInteger(0)

    // 阶段 1 验收用：模型拉取状态（GET /v1/local/status 可查）
    private val pullStatus = java.util.concurrent.atomic.AtomicReference("idle")

    val running: Boolean get() = serverSocket?.isClosed == false

    /** HTTP 请求里的 GBNF → GenieX SamplerConfig.grammarString（12-16 真机探针后加）。
     *  兼容 llama.cpp 的 "grammar" 与 GenieX 的 "grammar_string"；空串→null=不启用。 */
    internal fun parseGrammar(json: JSONObject): String? =
        json.optString("grammar", "")
            .ifBlank { json.optString("grammar_string", "") }
            .takeIf { it.isNotBlank() }


    fun start(context: Context) {
        if (running) return
        appContext = context.applicationContext
        try {
            val ss = ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            Thread({
                while (running) {
                    runCatching { ss.accept() }.onSuccess { sock ->
                        Thread({ handle(sock) }, "local-oai-conn").start()
                    }.onFailure { if (running) Log.e(TAG, "accept failed", it) }
                }
            }, "local-oai-accept").apply { isDaemon = true; start() }
            Log.i(TAG, "started 127.0.0.1:$PORT pid=" + android.os.Process.myPid())
        } catch (t: Throwable) {
            Log.e(TAG, "start failed", t)
        }
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    // ---------- 请求处理 ----------

    private fun handle(sock: Socket) {
        Log.i(TAG, "conn accepted from " + sock.inetAddress.hostAddress + ":" + sock.port)
        sock.use { s ->
            // 生成可能很长；AiClient 侧 readTimeout=120s，这里放宽到 10min 兜底
            s.soTimeout = 600_000
            val raw = runCatching { s.getInputStream() }.getOrNull() ?: return
            val output = runCatching {
                OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8).buffered()
            }.getOrNull() ?: return
            val requestLine = readAsciiLine(raw) ?: return
            Log.i(TAG, "request line: $requestLine")
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore("?")
            val headers = mutableMapOf<String, String>()
            var headerLines = 0
            while (true) {
                val line = readAsciiLine(raw)
                if (line == null) {
                    Log.w(TAG, "header read EOF after $headerLines lines")
                    return
                }
                if (line.isEmpty()) break
                headerLines++
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] =
                    line.substring(idx + 1).trim()
            }
            // Content-Length 是**字节数**：必须按字节读再整体解码 UTF-8。
            // （旧实现按 char 读 → body 含中文时字节数>字符数，永远等不满 → 死锁；
            //  英文 body 字节==字符，所以 curl 测试正常、App 一发中文系统提示词就卡。）
            val n = headers["content-length"]?.toIntOrNull()?.takeIf { it in 1..4_000_000 } ?: 0
            val body = if (n > 0) {
                val bytes = ByteArray(n)
                var off = 0
                while (off < n) {
                    val r = runCatching { raw.read(bytes, off, n - off) }.getOrNull() ?: break
                    if (r < 0) break
                    off += r
                }
                String(bytes, 0, off, Charsets.UTF_8)
            } else ""
            runCatching {
                when {
                    method == "GET" && path == "/v1/models" -> respondJson(output, modelsJson())
                    method == "POST" && path == "/v1/chat/completions" -> handleChat(output, body)
                    method == "GET" && path == "/v1/local/status" -> respondJson(output, currentStatusJson())
                    method == "POST" && path == "/v1/local/pull" -> { handlePull(); respondJson(output, currentStatusJson()) }
                    method == "POST" && path == "/v1/local/remove" -> { handleRemove(); respondJson(output, currentStatusJson()) }
                    method == "POST" && path == "/v1/local/select" -> handleSelect(output, body)
                    method == "POST" && path == "/v1/local/profile" -> handleProfile(output, body)
                    else -> respondError(output, 404, "not found: $path")
                }
            }.onFailure { Log.e(TAG, "handle $method $path failed", it) }
        }
    }

    /** 逐字节读一行 ASCII（请求行/头）。不用 BufferedReader：它会预读并吃掉 body 首字节。 */
    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 16_384) return null
        }
        return sb.toString()
    }

    private fun handleChat(out: BufferedWriter, body: String) {        val ctx = appContext ?: return respondError(out, 503, "engine not started")
        val json = runCatching { JSONObject(body) }
            .getOrElse { return respondError(out, 400, "bad json: ${it.message}") }
        val stream = json.optBoolean("stream", false)
        // 2026-12-26：缺省 512→4096（引擎自身封顶 4096）。App 的 OpenAI 分支此前不发
        // max_tokens，所有端侧回答实际被 512 token 静默掐断（真机 hub 实锤：正文停在
        // 「### 2.」、finish 却报 stop——「说一半断」主根因）。
        val maxTokens = json.optInt("max_tokens", 4096)
        val model = json.optString("model", LocalEngine.DEFAULT_MODEL)
        // 2026-11-04 部署组合：请求的 model 名若命中本地目录就按名加载那档
        // （worker 槽跑轻量档、压缩槽跑 4B——引擎单实例，按请求名热切）；
        // 未命中目录的名字（如 provider 表里的旧名）回退引擎当前选择，行为同旧版。
        val pick = LocalEngine.CATALOG.firstOrNull { it.pullName == model }
        // compute 可选：gpu/npu/hybrid/cpu——GPU 路 A/B 与 NPU 忙时降级用
        val compute = json.optString("compute", "").takeIf { it.isNotBlank() }
        // 客户端的非 effort 思考档已退化为 disabled/enabled；
        // 缺省由当前 LocalProfile 决定。
        val thinking = LocalEngine.thinkingOverride(json.optJSONObject("thinking"))
        // 2026-12-26：出口剥离思考段必须知道**实际生效**的思考开关（请求未给时由 LocalProfile 决定）
        val thinkingOn = thinking
            ?: runCatching { LocalEngine.activeProfile(appContext!!, LocalEngine.specFor(pick?.pullName)).thinking }
                .getOrDefault(false)
        val msgsArr = json.optJSONArray("messages")
            ?: return respondError(out, 400, "messages required")
        // 2026-12-15：采样温度。此前**整个链路恒为 SDK 默认（≈t=1.0）**，
        // 端侧 1.7B 每次输出都不一样 → 15 场景 pass⁵ 只有 0.53（贪心口径是 0.93）。
        // 现在请求可显式给 temperature（缺省 0.01 ≈ 贪心），LocalEngine 默认也已是贪心。
        // ⚠ GenieX 把 temperature=0 当成「未设置」→ 仍走默认高温，必须用 0.01 或 top_k=1。
        val temperature = json.optDouble("temperature", 0.01).toFloat().coerceIn(0.001f, 2f)
        // 12-16：GBNF 透传。GenieX SDK 的 SamplerConfig 有 grammarString/grammarPath，
        // 此前 HTTP 层没读 → grammar 字段被静默吞掉（真机反答探针实锤）。
        // 兼容 llama.cpp 字段名 "grammar" 与 GenieX 字段名 "grammar_string"；
        // 空串不传（SDK 的 null = 不启用 grammar）。
        val grammar = parseGrammar(json)
        val sampler = com.geniex.sdk.bean.SamplerConfig(
            temperature = temperature,
            topP = json.optDouble("top_p", 1.0).toFloat().coerceIn(0f, 1f),
            topK = json.optInt("top_k", 1),
            minP = json.optDouble("min_p", 0.0).toFloat().coerceIn(0f, 1f),
            repetitionPenalty = json.optDouble("repetition_penalty", 1.1).toFloat(),
            presencePenalty = json.optDouble("presence_penalty", 0.0).toFloat(),
            frequencyPenalty = json.optDouble("frequency_penalty", 0.0).toFloat(),
            seed = json.optInt("seed", 0),
            grammarString = grammar
        )
        val messages = buildList {
            for (i in 0 until msgsArr.length()) {
                val m = msgsArr.optJSONObject(i) ?: continue
                val content = m.opt("content")
                // OpenAI content 可能是字符串或分段数组；阶段 1 只取纯文本
                val text = when (content) {
                    is JSONArray -> (0 until content.length()).joinToString("") { j ->
                        content.optJSONObject(j)?.optString("text") ?: ""
                    }
                    else -> content?.toString() ?: ""
                }
                var role = m.optString("role", "user")
                var body = text
                // 2026-12-09 工具循环回填：assistant 的 tool_calls 序列化回模板可读文本
                // （GenieX ChatMessage 只有 role+content）；tool 结果原样按 role="tool" 透传。
                if (role == "assistant") {
                    m.optJSONArray("tool_calls")?.let { tcs ->
                        if (tcs.length() > 0) {
                            body = body + serializeToolCallsForTemplate(tcs.toString())
                        }
                    }
                }
                add(ChatMessage(role, body))
            }
        }
        if (messages.isEmpty()) return respondError(out, 400, "messages empty")
        // 2026-12-09：工具定义透传（此前整条链路恒为 null → 端侧模型收不到工具表）。
        // GenieX applyChatTemplate 第二参吃 OpenAI 兼容的 tools 数组 JSON 字符串。
        val toolsArr = json.optJSONArray("tools")
        val toolsJson = toolsArr?.takeIf { it.length() > 0 }?.toString()

        val locked = runBlocking { runCatching { genMutex.tryLock() }.getOrDefault(false) }
        if (!locked) return respondError(out, 503, "engine busy (another generation running)")
        val id = "chatcmpl-local-" + reqIds.incrementAndGet()
        val created = System.currentTimeMillis() / 1000
        Log.i(TAG, "chat request id=$id model=$model stream=$stream msgs=${messages.size} maxTokens=$maxTokens thinking=$thinking")
        try {
            if (!stream) {
                val gen = runBlocking {
                    LocalEngine.chat(ctx, messages, maxTokens, null, pick?.pullName, compute, thinking, toolsJson, sampler)
                }
                val raw = gen.text
                // 2026-12-09：剥出工具调用 → OpenAI tool_calls 结构 + finish_reason=tool_calls
                val (reasoning, clean, calls) = splitGeneration(raw, thinkingOn)
                respondJson(out, chatResponseJson(id, created, model, clean, calls, reasoning,
                    finishOf(calls, raw, reasoning, clean, gen.truncated)))
            } else if (toolsJson != null) {
                // 带 tools 的流式请求：**内部走非流式**生成（先算完再合成 SSE）——工具调用
                // 标记混在正文里，边流边发没法回收；无 tools 的请求保持逐 token 流式不变。
                out.write(
                    "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: text/event-stream; charset=utf-8\r\n" +
                        "Cache-Control: no-cache\r\nConnection: close\r\n\r\n"
                )
                val gen = runBlocking {
                    LocalEngine.chat(ctx, messages, maxTokens, null, pick?.pullName, compute, thinking, toolsJson, sampler)
                }
                val raw = gen.text
                val (reasoning, clean, calls) = splitGeneration(raw, thinkingOn)
                // 思考段与正文按小块补流（体验≈流式）；调用帧整段发（AiStream 按增量拼）
                reasoning.chunked(64).forEach { tok ->
                    out.write("data: " + reasoningChunkJson(id, created, model, tok) + "\n\n")
                }
                clean.chunked(64).forEach { tok ->
                    out.write("data: " + chunkJson(id, created, model, tok) + "\n\n")
                }
                calls.forEachIndexed { ci, c ->
                    out.write("data: " + toolCallChunkJson(id, created, model, ci, c) + "\n\n")
                }
                val finish = finishOf(calls, raw, reasoning, clean, gen.truncated)
                out.write("data: " + finishChunkJson(id, created, model, finish) + "\n\n")
                out.write("data: [DONE]\n\n")
                out.flush()
                Log.i(TAG, "stream(tools) done chars=${clean.length} reasoning=${reasoning.length} calls=${calls.size} finish=$finish")
            } else {
                out.write(
                    "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: text/event-stream; charset=utf-8\r\n" +
                        "Cache-Control: no-cache\r\nConnection: close\r\n\r\n"
                )
                // 2026-12-26：逐 token 流式也要把思考段与回答段分开（状态机处理跨 chunk 的 </think>）
                val splitter = LocalThinkSplitter.Stream(thinkingOn)
                var contentChars = 0
                var reasoningChars = 0
                val gen = runBlocking {
                    LocalEngine.chat(ctx, messages, maxTokens, { tok ->
                        val f = splitter.feed(tok)
                        if (f.reasoning.isNotEmpty()) {
                            reasoningChars += f.reasoning.length
                            out.write("data: " + reasoningChunkJson(id, created, model, f.reasoning) + "\n\n")
                        }
                        if (f.content.isNotEmpty()) {
                            contentChars += f.content.length
                            out.write("data: " + chunkJson(id, created, model, f.content) + "\n\n")
                        }
                        out.flush()
                    }, pick?.pullName, compute, thinking, null, sampler)
                }
                val raw = gen.text
                val tail = splitter.finish()
                if (tail.reasoning.isNotEmpty()) {
                    reasoningChars += tail.reasoning.length
                    out.write("data: " + reasoningChunkJson(id, created, model, tail.reasoning) + "\n\n")
                }
                if (tail.content.isNotEmpty()) {
                    contentChars += tail.content.length
                    out.write("data: " + chunkJson(id, created, model, tail.content) + "\n\n")
                }
                // 截断如实报 length（2026-12-26）：以前打满 max_tokens 也报 stop，
                // 用户看到「说一半断」却没有任何提示。
                val finish = when {
                    raw.isNotBlank() && contentChars == 0 -> LocalThinkSplitter.NO_ANSWER
                    gen.truncated -> "length"
                    else -> "stop"
                }
                out.write("data: " + finishChunkJson(id, created, model, finish) + "\n\n")
                out.write("data: [DONE]\n\n")
                out.flush()
                Log.i(TAG, "stream done chars=$contentChars reasoning=$reasoningChars finish=$finish")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "chat failed", t)
            if (stream) {
                // SSE 已发头，只能用流内错误兜底后收尾
                runCatching {
                    out.write("data: {\"error\":{\"message\":${JSONObject.quote(t.message ?: "engine error")}}}\n\n")
                    out.write("data: [DONE]\n\n")
                    out.flush()
                }
            } else {
                respondError(out, 503, "engine error: ${t.message}")
            }
        } finally {
            runCatching { genMutex.unlock() }
        }
    }

    // ---------- 阶段 1 验收：模型拉取 ----------

    private fun handlePull() {
        val cur = pullStatus.get()
        // 只拦"正在下载"；"done" 必须允许重新拉——切换模型后要能下新模型，
        // 而 pullStatus 是进程级静态值，不会因为换模型自动复位。
        if (cur == "running") return
        val ctx = appContext ?: return
        pullStatus.set("running")
        Thread({
            runBlocking {
                runCatching { LocalEngine.pullModel(ctx) { msg -> pullStatus.set("pull: $msg") } }
                    .onSuccess { pullStatus.set("done") }
                    .onFailure { pullStatus.set("error: ${it.message}") }
            }
        }, "local-model-pull").start()
    }

    private fun handleRemove() {
        val ctx = appContext ?: return
        Thread({
            runBlocking {
                runCatching { LocalEngine.removeModel(ctx) }
                    .onSuccess { pullStatus.set("idle") }
                    .onFailure { pullStatus.set("error: ${it.message}") }
            }
        }, "local-model-remove").start()
    }

    private fun statusJson(model: String, downloaded: Boolean, present: List<String>, nCtx: Int = 0): String {
        val spec = LocalEngine.specFor(model)
        val active = appContext?.let { LocalEngine.activeProfile(it, spec) }
            ?: LocalProfile.NON_REASONING
        val current = appContext?.let { LocalEngine.currentProfile(it, spec) }
        return JSONObject()
            .put("status", pullStatus.get())
            .put("ready", LocalEngine.isReady())
            .put("downloaded", downloaded)
            .put("present", JSONArray(present))
            .put("model", model)
            .put("nCtx", nCtx)
            .put("profile", current?.id ?: "custom")
            .put("thinking", active.thinking)
            .put("supportedProfiles", JSONArray(LocalEngine.availableProfiles(model).map { it.id }))
            .toString()
    }

    /** 当前选中模型 + 该模型是否已落盘（每 2s 被 UI 轮询，getPaths 很轻） */
    private fun currentStatusJson(): String {
        val ctx = appContext
        val model = ctx?.let { LocalEngine.selectedName(it) } ?: LocalEngine.DEFAULT_MODEL
        val present = ctx?.let { presentModels(it) } ?: emptyList()
        val nCtx = ctx?.let { LocalEngine.effectiveNCtx(it, LocalEngine.specFor(LocalEngine.selectedName(it))) } ?: 0
        return statusJson(model, present.contains(model), present, nCtx)
    }

    /** 目录里每个模型是否已落盘（列表逐行状态） */
    private fun presentModels(ctx: Context): List<String> =
        LocalEngine.CATALOG.mapNotNull { s ->
            if (runBlocking { LocalEngine.isModelPresent(ctx, s.pullName) }) s.pullName else null
        }

    private fun handleSelect(out: BufferedWriter, body: String) {
        val ctx = appContext ?: return respondError(out, 503, "engine not started")
        val name = runCatching { JSONObject(body).optString("model") }.getOrDefault("")
        if (name.isBlank()) return respondError(out, 400, "model required")
        val spec = LocalEngine.select(ctx, name)
        Log.i(TAG, "select model -> ${spec.pullName} (${spec.runtime})")
        val present = presentModels(ctx)
        val nCtx = LocalEngine.effectiveNCtx(ctx, spec)
        respondJson(out, statusJson(spec.pullName, present.contains(spec.pullName), present, nCtx))
    }

    /** 设置端侧统一档位；不支持显式 400，不静默把高档位截成低配置。 */
    private fun handleProfile(out: BufferedWriter, body: String) {
        val ctx = appContext ?: return respondError(out, 503, "engine not started")
        val id = runCatching { JSONObject(body).optString("profile") }.getOrDefault("")
        val profile = LocalProfile.of(id)
            ?: return respondError(out, 400, "unknown profile: $id")
        val currentName = LocalEngine.selectedName(ctx)
        val spec = LocalEngine.specFor(currentName)
        val resolved = resolveLocalProfile(spec, profile)
        if (!resolved.supported) {
            return respondError(out, 400,
                "profile ${profile.id} not supported by ${spec.pullName} " +
                    "(thinking=${spec.thinkingSupported}, maxContext=${spec.maxContextTokens})")
        }
        val before = LocalEngine.effectiveNCtx(ctx, spec)
        LocalEngine.setProfile(ctx, profile)
        val after = LocalEngine.effectiveNCtx(ctx, spec)
        // 思考变化只需改 applyChatTemplate；只有 nCtx 改变才值得卸模型重载。
        if (before != after || !LocalEngine.isReady()) {
            LocalEngine.select(ctx, currentName)
        }
        Log.i(TAG, "profile -> ${profile.id}, nCtx $before -> $after")
        respondJson(out, currentStatusJson())
    }

    // ---------- 响应构造 ----------

    private fun chunkJson(id: String, created: Long, model: String, token: String): String =
        JSONObject()
            .put("id", id).put("object", "chat.completion.chunk")
            .put("created", created).put("model", model)
            .put("choices", JSONArray().put(JSONObject().apply {
                put("index", 0)
                put("delta", JSONObject().put("content", token))
                put("finish_reason", JSONObject.NULL)
            }))
            .toString()

    private fun chatResponseJson(
        id: String, created: Long, model: String, text: String,
        calls: List<LocalToolCall> = emptyList(),
        reasoning: String = "",
        finishReason: String = if (calls.isEmpty()) "stop" else "tool_calls",
    ): String =
        JSONObject()
            .put("id", id).put("object", "chat.completion")
            .put("created", created).put("model", model)
            .put("choices", JSONArray().put(JSONObject().apply {
                put("index", 0)
                val msg = JSONObject().put("role", "assistant").put("content", text)
                // 2026-12-26：思考段走标准 reasoning_content，不再混进正文
                if (reasoning.isNotBlank()) msg.put("reasoning_content", reasoning)
                if (calls.isNotEmpty()) {
                    msg.put("tool_calls", JSONArray().apply {
                        calls.forEachIndexed { i, c ->
                            put(JSONObject()
                                .put("id", "call_$i")
                                .put("type", "function")
                                .put("function", JSONObject()
                                    .put("name", c.name)
                                    .put("arguments", c.argumentsJson)))
                        }
                    })
                }
                put("message", msg)
                put("finish_reason", finishReason)
            }))
            .toString()

    /** 思考增量帧（与正文帧分开，AiStream 解析成 StreamEvent.Reasoning） */
    private fun reasoningChunkJson(id: String, created: Long, model: String, token: String): String =
        JSONObject()
            .put("id", id).put("object", "chat.completion.chunk")
            .put("created", created).put("model", model)
            .put("choices", JSONArray().put(JSONObject().apply {
                put("index", 0)
                put("delta", JSONObject().put("reasoning_content", token))
                put("finish_reason", JSONObject.NULL)
            }))
            .toString()

    /**
     * 2026-12-26：生成文本 → (思考, 回答, 工具调用)。工具调用只在**回答段**里解析——
     * 思考文本里出现的伪调用样例不能被当成真调用。只有思考没有回答 ⇒ [LocalThinkSplitter.NO_ANSWER]。
     */
    private fun splitGeneration(raw: String, thinking: Boolean): Triple<String, String, List<LocalToolCall>> {
        val parts = LocalThinkSplitter.split(raw, thinking)
        val (clean, calls) = parseLocalToolCalls(parts.content)
        return Triple(parts.reasoning, clean, calls)
    }

    private fun finishOf(
        calls: List<LocalToolCall>, raw: String, reasoning: String, content: String,
        /** 2026-12-26：Token 数打满有效上限 ⇒ 截断要如实报 length，不许谎称 stop */
        truncated: Boolean = false,
    ): String = when {
        calls.isNotEmpty() -> "tool_calls"
        // 原文非空却没有回答段：不许静默当成功
        raw.isNotBlank() && content.isBlank() -> LocalThinkSplitter.NO_ANSWER
        truncated -> "length"
        else -> "stop"
    }

    /** 带 tools 的流式请求：工具调用增量帧（整段 arguments 一次给全，AiStream 按增量拼）。 */
    private fun toolCallChunkJson(
        id: String, created: Long, model: String, index: Int, c: LocalToolCall,
    ): String =
        JSONObject()
            .put("id", id).put("object", "chat.completion.chunk")
            .put("created", created).put("model", model)
            .put("choices", JSONArray().put(JSONObject().apply {
                put("index", 0)
                put("delta", JSONObject().put(
                    "tool_calls",
                    JSONArray().put(JSONObject()
                        .put("index", index)
                        .put("id", "call_$index")
                        .put("type", "function")
                        .put("function", JSONObject()
                            .put("name", c.name)
                            .put("arguments", c.argumentsJson)))
                ))
                put("finish_reason", JSONObject.NULL)
            }))
            .toString()

    /** 收尾帧（finish_reason=tool_calls/stop）。 */
    private fun finishChunkJson(id: String, created: Long, model: String, reason: String): String =
        JSONObject()
            .put("id", id).put("object", "chat.completion.chunk")
            .put("created", created).put("model", model)
            .put("choices", JSONArray().put(JSONObject().apply {
                put("index", 0)
                put("delta", JSONObject())
                put("finish_reason", reason)
            }))
            .toString()

    /**
     * 可用模型清单（OpenAI 兼容语义）。
     *
     * 2026-12-08 用户「为什么只显示几个旧端侧模型」：原只报**当前选中**的单个模型——
     * 「模型与智能体」的「扫描模型」就是 GET 这里再写 ai_models 表，于是表里只有
     * 历史上分别选中并扫描过的那几个（两个 Qwen），LFM3/Spark/MiniCPM 等从未扫进去。
     * 改成报**已落盘的全部**（引擎单实例一次只加载一个，不代表别的不可切）。
     */
    private fun modelsJson(): String {
        val names = buildList {
            appContext?.let { LocalEngine.selectedName(it) } ?: LocalEngine.DEFAULT_MODEL
            appContext?.let { presentModels(it) }?.forEach { add(it) }
        }.distinct()
        return modelsListJson(names)
    }

    /** 纯函数（单测钉）：与 [modelsJson] 同一序列化。 */
    internal fun modelsListJson(names: List<String>): String =
        JSONObject().put("object", "list").put("data", JSONArray().apply {
            names.forEach { n ->
                put(JSONObject().apply {
                    put("id", n)
                    put("object", "model")
                    put("owned_by", "qualcomm-geniex")
                })
            }
        }).toString()

    private fun respondJson(out: BufferedWriter, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n")
        out.write("Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
        out.write(json)
        out.flush()
    }

    private fun respondError(out: BufferedWriter, code: Int, msg: String) {
        val body = JSONObject().put("error", JSONObject().put("message", msg).put("type", "server_error"))
            .toString()
        val status = if (code == 404) "404 Not Found" else if (code == 400) "400 Bad Request" else "503 Service Unavailable"
        val bytes = body.toByteArray(Charsets.UTF_8)
        out.write("HTTP/1.1 $status\r\nContent-Type: application/json; charset=utf-8\r\n")
        out.write("Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
        out.write(body)
        out.flush()
    }
}
