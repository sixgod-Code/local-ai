package com.sixgod.localai.network

import android.os.SystemClock
import com.sixgod.localai.core.RustCore
import com.sixgod.localai.data.AppSettings
import com.sixgod.localai.data.ServerNode
import com.sixgod.localai.data.ToolCallTrace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class ModelsFetchResult(
    val models: List<String>,
    val latencyMs: Long,
    val error: String? = null
)

data class StreamProgress(
    val content: String,
    val thinking: String,
    val statusText: String,
    val tokensPerSec: Double,
    val tokenCount: Int,
    val elapsedMs: Long
)

data class ApiMessage(
    val role: String,
    val content: String,
    val imageBase64: String? = null,
    val imageMimeType: String = "image/jpeg"
)

internal class ThinkTagStreamParser {
    private val contentBuf = StringBuilder()
    private val thinkingBuf = StringBuilder()
    private val tagBuffer = StringBuilder()
    private var insideThinkTag = false

    fun appendReasoning(text: String) {
        if (text.isNotEmpty()) thinkingBuf.append(text)
    }

    fun appendContent(deltaText: String) {
        if (deltaText.isEmpty()) return
        tagBuffer.append(deltaText)
        while (tagBuffer.isNotEmpty()) {
            if (!insideThinkTag) {
                val openIdx = tagBuffer.indexOf("<think>")
                if (openIdx >= 0) {
                    if (openIdx > 0) contentBuf.append(tagBuffer.substring(0, openIdx))
                    tagBuffer.delete(0, openIdx + "<think>".length)
                    insideThinkTag = true
                } else {
                    val keep = trailingPartialTagLen(tagBuffer, "<think>")
                    val flushLen = tagBuffer.length - keep
                    if (flushLen > 0) {
                        contentBuf.append(tagBuffer.substring(0, flushLen))
                        tagBuffer.delete(0, flushLen)
                    }
                    break
                }
            } else {
                val closeIdx = tagBuffer.indexOf("</think>")
                if (closeIdx >= 0) {
                    if (closeIdx > 0) thinkingBuf.append(tagBuffer.substring(0, closeIdx))
                    tagBuffer.delete(0, closeIdx + "</think>".length)
                    insideThinkTag = false
                } else {
                    val keep = trailingPartialTagLen(tagBuffer, "</think>")
                    val flushLen = tagBuffer.length - keep
                    if (flushLen > 0) {
                        thinkingBuf.append(tagBuffer.substring(0, flushLen))
                        tagBuffer.delete(0, flushLen)
                    }
                    break
                }
            }
        }
    }

    fun flush() {
        if (tagBuffer.isNotEmpty()) {
            if (insideThinkTag) thinkingBuf.append(tagBuffer) else contentBuf.append(tagBuffer)
            tagBuffer.clear()
        }
    }

    fun currentContent(): String = contentBuf.toString()
    fun currentThinking(): String = thinkingBuf.toString()

    companion object {
        fun trailingPartialTagLen(buf: StringBuilder, tag: String): Int {
            val maxCheck = minOf(buf.length, tag.length - 1)
            for (len in maxCheck downTo 1) {
                var match = true
                for (i in 0 until len) {
                    if (buf[buf.length - len + i] != tag[i]) {
                        match = false
                        break
                    }
                }
                if (match) return len
            }
            return 0
        }
    }
}

private data class PendingToolCall(
    var id: String = "",
    var name: String = "",
    val argsBuf: StringBuilder = StringBuilder()
)

class OpenAiClient {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(240, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    companion object {
        fun normalizeBaseUrl(raw: String): String = RustCore.normalizeBaseUrl(raw)
        private const val MAX_TOOL_ROUNDS = 6

        private fun JSONObject.optNonNullString(key: String): String =
            if (isNull(key)) "" else optString(key, "")
    }

    suspend fun fetchModels(node: ServerNode): ModelsFetchResult = withContext(Dispatchers.IO) {
        val base = normalizeBaseUrl(node.baseUrl)
        val url = "$base/models"
        val reqBuilder = Request.Builder().url(url).get()
        if (node.apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${node.apiKey.trim()}")
        }
        val start = SystemClock.elapsedRealtime()
        try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val latency = SystemClock.elapsedRealtime() - start
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext ModelsFetchResult(
                        models = emptyList(),
                        latencyMs = latency,
                        error = "HTTP ${resp.code}: ${bodyStr.take(180)}"
                    )
                }
                val root = JSONObject(bodyStr)
                val data = root.optJSONArray("data") ?: JSONArray()
                val ids = mutableListOf<String>()
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    val id = item.optNonNullString("id")
                    if (id.isNotBlank()) ids.add(id)
                }
                ModelsFetchResult(
                    models = ids.distinct().sorted(),
                    latencyMs = latency
                )
            }
        } catch (e: Exception) {
            ModelsFetchResult(
                models = emptyList(),
                latencyMs = SystemClock.elapsedRealtime() - start,
                error = e.message ?: e.javaClass.simpleName
            )
        }
    }

    private fun buildInitialMessages(history: List<ApiMessage>, settings: AppSettings): JSONArray {
        val messagesArr = JSONArray()
        if (settings.systemPrompt.isNotBlank()) {
            messagesArr.put(JSONObject().apply {
                put("role", "system")
                put("content", settings.systemPrompt.trim())
            })
        }
        history.forEach { msg ->
            if (!msg.imageBase64.isNullOrBlank() && msg.role == "user") {
                val parts = JSONArray().apply {
                    put(JSONObject().apply {
                        put("type", "text")
                        put("text", msg.content.ifBlank { "请描述并分析这张图片。" })
                    })
                    put(JSONObject().apply {
                        put("type", "image_url")
                        put("image_url", JSONObject().apply {
                            put("url", "data:${msg.imageMimeType};base64,${msg.imageBase64}")
                        })
                    })
                }
                messagesArr.put(JSONObject().apply {
                    put("role", "user")
                    put("content", parts)
                })
            } else {
                messagesArr.put(JSONObject().apply {
                    put("role", msg.role)
                    put("content", msg.content)
                })
            }
        }
        return messagesArr
    }

    /**
     * Streams chat completions over SSE with full Multimodal Vision + multi-turn MCP tool calling support.
     */
    suspend fun streamChat(
        node: ServerNode,
        modelId: String,
        history: List<ApiMessage>,
        settings: AppSettings,
        mcpTools: List<McpToolSpec> = emptyList(),
        mcpClient: McpClient? = null,
        onToolApproval: (suspend (McpToolSpec, String) -> Boolean)? = null,
        onToolTraceUpdate: (suspend (ToolCallTrace) -> Unit)? = null,
        onCallCreated: (Call) -> Unit,
        onProgress: suspend (StreamProgress) -> Unit,
        onComplete: suspend (StreamProgress) -> Unit,
        onError: suspend (String) -> Unit
    ) = withContext(Dispatchers.IO) {
        val base = normalizeBaseUrl(node.baseUrl)
        val url = "$base/chat/completions"
        val messagesArr = buildInitialMessages(history, settings)
        val toolsByQualifiedName = mcpTools.associateBy { it.qualifiedName }
        val toolsJsonArray = if (mcpTools.isNotEmpty() && mcpClient != null) {
            JSONArray().apply { mcpTools.forEach { put(it.toOpenAiToolJson()) } }
        } else null

        val overallStart = SystemClock.elapsedRealtime()
        var finalProgress = StreamProgress("", "", "", 0.0, 0, 1L)
        val cumulativeThinking = StringBuilder()

        try {
            for (round in 0 until MAX_TOOL_ROUNDS) {
                val payload = JSONObject().apply {
                    put("model", modelId)
                    put("messages", messagesArr)
                    put("stream", true)
                    put("temperature", settings.temperature)
                    put("max_tokens", settings.maxTokens)
                    if (!settings.enableThinking) {
                        put("chat_template_kwargs", JSONObject().apply {
                            put("enable_thinking", false)
                        })
                    }
                    if (toolsJsonArray != null) {
                        put("tools", toolsJsonArray)
                        put("tool_choice", "auto")
                    }
                }

                val reqBuilder = Request.Builder()
                    .url(url)
                    .post(payload.toString().toRequestBody(jsonMediaType))
                    .header("Accept", "text/event-stream")
                    .header("Accept-Encoding", "identity")
                    .header("Cache-Control", "no-cache")
                if (node.apiKey.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${node.apiKey.trim()}")
                }

                val call = client.newCall(reqBuilder.build())
                onCallCreated(call)

                var firstTokenAt = 0L
                var chunkCount = 0
                var serverTokPerSec = 0.0
                var serverTokenCount = 0
                var lastEmitAt = 0L
                val parser = ThinkTagStreamParser()
                val pendingToolCalls = linkedMapOf<Int, PendingToolCall>()

                suspend fun emitProgress(force: Boolean = false, status: String? = null) {
                    val now = SystemClock.elapsedRealtime()
                    if (!force && now - lastEmitAt < 55L) return
                    lastEmitAt = now
                    val elapsed = (now - overallStart).coerceAtLeast(1L)
                    val genElapsedSec = if (firstTokenAt > 0L) {
                        ((now - firstTokenAt).coerceAtLeast(100L)) / 1000.0
                    } else 0.0
                    val liveTps = when {
                        serverTokPerSec > 0.0 -> serverTokPerSec
                        genElapsedSec > 0.0 && chunkCount > 1 -> chunkCount / genElapsedSec
                        else -> 0.0
                    }
                    val displayTokens = if (serverTokenCount > 0) serverTokenCount else chunkCount
                    val curContent = parser.currentContent()
                    val roundThinking = parser.currentThinking()
                    val mergedThinking = buildString {
                        if (cumulativeThinking.isNotEmpty()) append(cumulativeThinking)
                        if (roundThinking.isNotEmpty()) {
                            if (isNotEmpty()) append("\n\n")
                            append(roundThinking)
                        }
                    }
                    val computedStatus = status ?: when {
                        pendingToolCalls.isNotEmpty() -> "准备调用工具…"
                        curContent.isEmpty() && roundThinking.isNotEmpty() -> "思考中…"
                        liveTps > 0.0 -> String.format("%.1f tok/s", liveTps)
                        else -> "生成中…"
                    }
                    val snapshot = StreamProgress(
                        content = curContent,
                        thinking = mergedThinking,
                        statusText = computedStatus,
                        tokensPerSec = liveTps,
                        tokenCount = displayTokens,
                        elapsedMs = elapsed
                    )
                    finalProgress = snapshot
                    withContext(Dispatchers.Main.immediate) { onProgress(snapshot) }
                }

                fun ingestJsonChunk(chunk: JSONObject) {
                    chunk.optJSONObject("timings")?.let { timings ->
                        val pps = timings.optDouble("predicted_per_second", 0.0)
                        if (pps > 0.0) serverTokPerSec = pps
                        val pn = timings.optInt("predicted_n", 0)
                        if (pn > 0) serverTokenCount = pn
                    }
                    chunk.optJSONObject("usage")?.let { usage ->
                        val ct = usage.optInt("completion_tokens", 0)
                        if (ct > 0) serverTokenCount = ct
                    }
                    val choices = chunk.optJSONArray("choices") ?: return
                    if (choices.length() == 0) return
                    val choice = choices.optJSONObject(0) ?: return
                    val delta = choice.optJSONObject("delta") ?: choice.optJSONObject("message") ?: return

                    val reasoning = delta.optNonNullString("reasoning_content")
                        .ifEmpty { delta.optNonNullString("reasoning") }
                    if (reasoning.isNotEmpty()) {
                        if (firstTokenAt == 0L) firstTokenAt = SystemClock.elapsedRealtime()
                        chunkCount++
                        parser.appendReasoning(reasoning)
                    }
                    val text = delta.optNonNullString("content")
                    if (text.isNotEmpty()) {
                        if (firstTokenAt == 0L) firstTokenAt = SystemClock.elapsedRealtime()
                        chunkCount++
                        parser.appendContent(text)
                    }
                    val tcArr = delta.optJSONArray("tool_calls")
                    if (tcArr != null) {
                        for (i in 0 until tcArr.length()) {
                            val tc = tcArr.optJSONObject(i) ?: continue
                            val idx = tc.optInt("index", i)
                            val entry = pendingToolCalls.getOrPut(idx) { PendingToolCall() }
                            val id = tc.optNonNullString("id")
                            if (id.isNotEmpty()) entry.id = id
                            val fn = tc.optJSONObject("function")
                            if (fn != null) {
                                val fnName = fn.optNonNullString("name")
                                if (fnName.isNotEmpty()) entry.name += fnName
                                val fnArgs = fn.optNonNullString("arguments")
                                if (fnArgs.isNotEmpty()) entry.argsBuf.append(fnArgs)
                            }
                        }
                    }
                }

                emitProgress(force = true, status = if (round == 0) "连接节点 / 模型就绪中…" else "工具执行完成，继续推理…")

                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val errBody = resp.body?.string().orEmpty().take(300)
                        withContext(Dispatchers.Main.immediate) {
                            onError("HTTP ${resp.code}: ${errBody.ifBlank { resp.message }}")
                        }
                        return@withContext
                    }
                    val body = resp.body ?: run {
                        withContext(Dispatchers.Main.immediate) { onError("服务端返回空响应") }
                        return@withContext
                    }
                    val contentType = resp.header("Content-Type").orEmpty()
                    if (contentType.contains("application/json", ignoreCase = true)) {
                        val raw = body.string()
                        if (raw.isNotBlank()) ingestJsonChunk(JSONObject(raw))
                        parser.flush()
                    } else {
                        val source = body.source()
                        while (!source.exhausted()) {
                            val line = source.readUtf8Line() ?: break
                            val trimmed = line.trim()
                            if (trimmed.isEmpty() || trimmed.startsWith(":")) continue
                            if (trimmed.startsWith("data:")) {
                                val data = trimmed.removePrefix("data:").trim()
                                if (data == "[DONE]") break
                                if (data.startsWith("{")) {
                                    runCatching { ingestJsonChunk(JSONObject(data)) }
                                    emitProgress(force = false)
                                }
                            } else if (trimmed.startsWith("{")) {
                                runCatching { ingestJsonChunk(JSONObject(trimmed)) }
                                emitProgress(force = false)
                            }
                        }
                        parser.flush()
                    }
                }

                val roundThink = parser.currentThinking()
                if (roundThink.isNotEmpty()) {
                    if (cumulativeThinking.isNotEmpty()) cumulativeThinking.append("\n\n")
                    cumulativeThinking.append(roundThink)
                }

                // If model emitted tool calls and MCP is enabled, execute tools and loop!
                if (pendingToolCalls.isNotEmpty() && mcpClient != null && toolsByQualifiedName.isNotEmpty()) {
                    val assistantToolCallsJson = JSONArray()
                    val orderedCalls = pendingToolCalls.entries.sortedBy { it.key }.map { it.value }
                    orderedCalls.forEachIndexed { idx, tc ->
                        val callId = tc.id.ifBlank { "call_${round}_$idx" }
                        tc.id = callId
                        assistantToolCallsJson.put(JSONObject().apply {
                            put("id", callId)
                            put("type", "function")
                            put("function", JSONObject().apply {
                                put("name", tc.name)
                                put("arguments", tc.argsBuf.toString().ifBlank { "{}" })
                            })
                        })
                    }
                    messagesArr.put(JSONObject().apply {
                        put("role", "assistant")
                        put("content", parser.currentContent())
                        put("tool_calls", assistantToolCallsJson)
                    })

                    for (tc in orderedCalls) {
                        val spec = toolsByQualifiedName[tc.name]
                        val argsStr = tc.argsBuf.toString().ifBlank { "{}" }
                        val trace = ToolCallTrace(
                            id = tc.id,
                            serverName = spec?.server?.name ?: "MCP",
                            toolName = spec?.originalName ?: tc.name,
                            argumentsJson = argsStr,
                            status = "running"
                        )
                        withContext(Dispatchers.Main.immediate) {
                            onToolTraceUpdate?.invoke(trace)
                        }
                        emitProgress(force = true, status = "执行工具 ${trace.toolName}…")

                        val toolOutputText: String = if (spec == null) {
                            trace.status = "error"
                            trace.resultText = "未找到工具: ${tc.name}"
                            trace.resultText
                        } else {
                            val approved = if (spec.server.requireApproval && onToolApproval != null) {
                                withContext(Dispatchers.Main.immediate) {
                                    onToolApproval(spec, argsStr)
                                }
                            } else {
                                true
                            }
                            if (!approved) {
                                trace.status = "denied"
                                trace.resultText = "用户已拒绝执行该工具调用。"
                                trace.resultText
                            } else {
                                val res = mcpClient.callTool(spec, argsStr)
                                trace.durationMs = res.durationMs
                                trace.status = if (res.isError) "error" else "done"
                                trace.resultText = res.text
                                res.text
                            }
                        }
                        withContext(Dispatchers.Main.immediate) {
                            onToolTraceUpdate?.invoke(trace)
                        }
                        messagesArr.put(JSONObject().apply {
                            put("role", "tool")
                            put("tool_call_id", tc.id)
                            put("content", toolOutputText)
                        })
                    }
                    continue
                }

                // Final turn finished
                val elapsed = (SystemClock.elapsedRealtime() - overallStart).coerceAtLeast(1L)
                val genElapsedSec = if (firstTokenAt > 0L) {
                    ((SystemClock.elapsedRealtime() - firstTokenAt).coerceAtLeast(100L)) / 1000.0
                } else 0.0
                val finalTps = when {
                    serverTokPerSec > 0.0 -> serverTokPerSec
                    genElapsedSec > 0.0 && chunkCount > 0 -> chunkCount / genElapsedSec
                    else -> 0.0
                }
                val finalTokens = if (serverTokenCount > 0) serverTokenCount else chunkCount
                finalProgress = StreamProgress(
                    content = parser.currentContent(),
                    thinking = cumulativeThinking.toString(),
                    statusText = if (finalTps > 0.0) String.format("%.1f tok/s", finalTps) else "完成",
                    tokensPerSec = finalTps,
                    tokenCount = finalTokens,
                    elapsedMs = elapsed
                )
                withContext(Dispatchers.Main.immediate) { onComplete(finalProgress) }
                return@withContext
            }

            withContext(Dispatchers.Main.immediate) { onComplete(finalProgress) }
        } catch (e: IOException) {
            if (e.message?.contains("Canceled", ignoreCase = true) == true) {
                withContext(Dispatchers.Main.immediate) { onComplete(finalProgress.copy(statusText = "已停止")) }
            } else {
                withContext(Dispatchers.Main.immediate) {
                    onError("网络中断: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        } catch (e: Exception) {
            withContext(Dispatchers.Main.immediate) {
                onError("请求失败: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }
}
