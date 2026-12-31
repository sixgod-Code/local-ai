package com.sixgod.localai.network

import android.os.SystemClock
import com.sixgod.localai.data.AppSettings
import com.sixgod.localai.data.ChatMessage
import com.sixgod.localai.data.ChatSession
import com.sixgod.localai.data.MessageRole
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
import java.util.UUID
import java.util.concurrent.TimeUnit

data class OpenWebUiModelsResult(
    val models: List<String>,
    val toolIdsByModel: Map<String, List<String>>,
    val refreshedToken: String? = null,
    val latencyMs: Long = 0L,
    val error: String? = null
)

data class RemoteChatSummary(
    val id: String,
    val title: String,
    val updatedAtSec: Long
)

/**
 * Native Open WebUI backend client (v0.14+ compatible).
 * Supports JWT auto-signin, /api/models + server-side MCP toolIds discovery,
 * /api/chat/completions streaming with server-side MCP execution, and cross-device chat sync.
 */
class OpenWebUiClient {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    companion object {
        fun normalizeOrigin(raw: String): String {
            var s = raw.trim().trimEnd('/')
            if (s.isEmpty()) return ""
            if (!s.startsWith("http://") && !s.startsWith("https://")) {
                s = "https://$s"
            }
            for (suffix in listOf("/ollama/v1", "/api/v1", "/api", "/v1")) {
                if (s.endsWith(suffix, ignoreCase = true)) {
                    s = s.dropLast(suffix.length).trimEnd('/')
                }
            }
            return s
        }

        private fun JSONObject.optNonNullString(key: String): String =
            if (isNull(key)) "" else optString(key, "")

        private val detailsToolRegex = Regex(
            """<details\s+type="tool_calls"([^>]*)>([\s\S]*?)</details>""",
            RegexOption.IGNORE_CASE
        )

        private fun extractAttr(attrs: String, name: String): String {
            val m = Regex("""$name="([^"]*)"""").find(attrs)
            return m?.groupValues?.getOrNull(1)
                ?.replace("&quot;", "\"")
                ?.replace("&amp;", "&")
                ?.replace("&lt;", "<")
                ?.replace("&gt;", ">")
                .orEmpty()
        }

        /**
         * Strips Open WebUI's inline <details type="tool_calls" ...> HTML tags from assistant text
         * and converts them into structured ToolCallTrace cards.
         */
        internal fun parseServerToolBlocks(raw: String, serverName: String): Pair<String, List<ToolCallTrace>> {
            val traces = mutableListOf<ToolCallTrace>()
            val cleaned = detailsToolRegex.replace(raw) { m ->
                val attrs = m.groupValues[1]
                val name = extractAttr(attrs, "name").ifBlank { "server_tool" }
                val args = extractAttr(attrs, "arguments").ifBlank { "{}" }
                val result = extractAttr(attrs, "result")
                val done = extractAttr(attrs, "done").equals("true", ignoreCase = true)
                traces.add(
                    ToolCallTrace(
                        id = extractAttr(attrs, "id").ifBlank { "owui_${traces.size}_$name" },
                        serverName = serverName,
                        toolName = name,
                        argumentsJson = args,
                        resultText = result,
                        status = if (done || result.isNotBlank()) "done" else "running"
                    )
                )
                ""
            }.trimStart('\n', ' ')
            return cleaned to traces
        }
    }

    suspend fun signIn(origin: String, email: String, password: String): Pair<String?, String?> =
        withContext(Dispatchers.IO) {
            if (email.isBlank() || password.isBlank()) {
                return@withContext null to "请填写 Open WebUI 账号邮箱与密码（或直接填 JWT / API Key）"
            }
            val payload = JSONObject().apply {
                put("email", email.trim())
                put("password", password)
            }
            val req = Request.Builder()
                .url("$origin/api/v1/auths/signin")
                .post(payload.toString().toRequestBody(jsonType))
                .build()
            try {
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@withContext null to "登录失败 HTTP ${resp.code}: ${body.take(180)}"
                    }
                    val token = JSONObject(body).optNonNullString("token")
                    if (token.isBlank()) null to "登录响应未返回 token" else token to null
                }
            } catch (e: Exception) {
                null to (e.message ?: e.javaClass.simpleName)
            }
        }

    private suspend fun resolveToken(node: ServerNode, forceRefresh: Boolean = false): Pair<String?, String?> {
        val origin = normalizeOrigin(node.baseUrl)
        if (!forceRefresh && node.apiKey.isNotBlank()) {
            return node.apiKey.trim() to null
        }
        return signIn(origin, node.email, node.password)
    }

    suspend fun fetchModels(node: ServerNode): OpenWebUiModelsResult = withContext(Dispatchers.IO) {
        val origin = normalizeOrigin(node.baseUrl)
        val start = SystemClock.elapsedRealtime()
        var (token, err) = resolveToken(node, forceRefresh = node.apiKey.isBlank())
        if (token == null) {
            return@withContext OpenWebUiModelsResult(emptyList(), emptyMap(), error = err)
        }
        var refreshed: String? = if (token != node.apiKey.trim()) token else null

        fun callModels(tok: String) = client.newCall(
            Request.Builder()
                .url("$origin/api/models")
                .header("Authorization", "Bearer $tok")
                .get()
                .build()
        ).execute()

        try {
            var resp = callModels(token)
            if (resp.code == 401 && node.email.isNotBlank() && node.password.isNotBlank()) {
                resp.close()
                val (newTok, authErr) = signIn(origin, node.email, node.password)
                if (newTok == null) {
                    return@withContext OpenWebUiModelsResult(
                        emptyList(), emptyMap(),
                        latencyMs = SystemClock.elapsedRealtime() - start,
                        error = authErr
                    )
                }
                token = newTok
                refreshed = newTok
                resp = callModels(token)
            }
            resp.use { r ->
                val latency = SystemClock.elapsedRealtime() - start
                val body = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    return@withContext OpenWebUiModelsResult(
                        emptyList(), emptyMap(), refreshedToken = refreshed,
                        latencyMs = latency,
                        error = "HTTP ${r.code}: ${body.take(180)}"
                    )
                }
                val data = JSONObject(body).optJSONArray("data") ?: JSONArray()
                val ids = mutableListOf<String>()
                val toolMap = mutableMapOf<String, List<String>>()
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    val id = item.optNonNullString("id")
                    if (id.isBlank()) continue
                    ids.add(id)
                    val meta = item.optJSONObject("info")?.optJSONObject("meta")
                    val tArr = meta?.optJSONArray("toolIds")
                    if (tArr != null && tArr.length() > 0) {
                        val list = mutableListOf<String>()
                        for (j in 0 until tArr.length()) {
                            val tid = tArr.optString(j)
                            if (tid.isNotBlank()) list.add(tid)
                        }
                        if (list.isNotEmpty()) toolMap[id] = list
                    }
                }
                OpenWebUiModelsResult(
                    models = ids.distinct(),
                    toolIdsByModel = toolMap,
                    refreshedToken = refreshed,
                    latencyMs = latency
                )
            }
        } catch (e: Exception) {
            OpenWebUiModelsResult(
                emptyList(), emptyMap(),
                latencyMs = SystemClock.elapsedRealtime() - start,
                error = e.message ?: e.javaClass.simpleName
            )
        }
    }

    private fun ensureRemoteChat(
        origin: String,
        token: String,
        existingChatId: String,
        title: String,
        modelId: String
    ): String {
        if (existingChatId.isNotBlank()) return existingChatId
        val payload = JSONObject().apply {
            put("chat", JSONObject().apply {
                put("title", title.ifBlank { "Local AI 对话" })
                put("models", JSONArray().apply { put(modelId) })
                put("history", JSONObject().apply {
                    put("messages", JSONObject())
                    put("currentId", JSONObject.NULL)
                })
                put("messages", JSONArray())
            })
        }
        val req = Request.Builder()
            .url("$origin/api/v1/chats/new")
            .header("Authorization", "Bearer $token")
            .post(payload.toString().toRequestBody(jsonType))
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) "" else JSONObject(resp.body?.string().orEmpty()).optNonNullString("id")
            }
        }.getOrDefault("")
    }

    private fun syncSessionSnapshotToServer(
        origin: String,
        token: String,
        chatId: String,
        title: String,
        modelId: String,
        history: List<ApiMessage>,
        assistantMsgId: String,
        assistantContent: String
    ) {
        if (chatId.isBlank()) return
        val historyMsgsObj = JSONObject()
        val msgListArr = JSONArray()
        var parentId: String? = null
        val nowSec = System.currentTimeMillis() / 1000L

        history.forEachIndexed { idx, m ->
            val mid = "u_${idx}_${UUID.randomUUID().toString().take(8)}"
            val obj = JSONObject().apply {
                put("id", mid)
                put("parentId", parentId ?: JSONObject.NULL)
                put("childrenIds", JSONArray())
                put("role", m.role)
                put("content", m.content)
                put("timestamp", nowSec)
                if (m.role == "assistant") put("model", modelId)
            }
            if (parentId != null) {
                historyMsgsObj.optJSONObject(parentId)?.optJSONArray("childrenIds")?.put(mid)
            }
            historyMsgsObj.put(mid, obj)
            msgListArr.put(obj)
            parentId = mid
        }

        val asstObj = JSONObject().apply {
            put("id", assistantMsgId)
            put("parentId", parentId ?: JSONObject.NULL)
            put("childrenIds", JSONArray())
            put("role", "assistant")
            put("content", assistantContent)
            put("model", modelId)
            put("modelName", modelId)
            put("done", true)
            put("timestamp", nowSec)
        }
        if (parentId != null) {
            historyMsgsObj.optJSONObject(parentId)?.optJSONArray("childrenIds")?.put(assistantMsgId)
        }
        historyMsgsObj.put(assistantMsgId, asstObj)
        msgListArr.put(asstObj)

        val payload = JSONObject().apply {
            put("chat", JSONObject().apply {
                put("title", title.ifBlank { "Local AI 对话" })
                put("models", JSONArray().apply { put(modelId) })
                put("history", JSONObject().apply {
                    put("messages", historyMsgsObj)
                    put("currentId", assistantMsgId)
                })
                put("messages", msgListArr)
            })
        }
        val req = Request.Builder()
            .url("$origin/api/v1/chats/$chatId")
            .header("Authorization", "Bearer $token")
            .post(payload.toString().toRequestBody(jsonType))
            .build()
        runCatching { client.newCall(req).execute().close() }
    }

    /**
     * Streams chat via Open WebUI /api/chat/completions so server-side MCP tools (like 127.0.0.1 root-mcp)
     * execute natively on the server and conversations sync seamlessly with the PC web UI.
     */
    suspend fun streamChat(
        node: ServerNode,
        modelId: String,
        session: ChatSession,
        history: List<ApiMessage>,
        settings: AppSettings,
        onTokenRefreshed: suspend (String) -> Unit,
        onRemoteChatLinked: suspend (String) -> Unit,
        onToolTraceUpdate: (suspend (ToolCallTrace) -> Unit)? = null,
        onCallCreated: (Call) -> Unit,
        onProgress: suspend (StreamProgress) -> Unit,
        onComplete: suspend (StreamProgress) -> Unit,
        onError: suspend (String) -> Unit
    ) = withContext(Dispatchers.IO) {
        val origin = normalizeOrigin(node.baseUrl)
        val overallStart = SystemClock.elapsedRealtime()

        var (token, authErr) = resolveToken(node, forceRefresh = node.apiKey.isBlank())
        if (token == null) {
            withContext(Dispatchers.Main.immediate) { onError(authErr ?: "Open WebUI 认证失败") }
            return@withContext
        }
        if (token != node.apiKey.trim()) {
            withContext(Dispatchers.Main.immediate) { onTokenRefreshed(token) }
        }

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

        val existingRemoteId = if (session.remoteNodeId == node.id) session.remoteChatId else ""
        val remoteChatId = ensureRemoteChat(origin, token, existingRemoteId, session.title, modelId)
        if (remoteChatId.isNotBlank() && remoteChatId != session.remoteChatId) {
            withContext(Dispatchers.Main.immediate) { onRemoteChatLinked(remoteChatId) }
        }

        val assistantMsgId = UUID.randomUUID().toString()
        val sessionId = "localai-${UUID.randomUUID().toString().take(12)}"
        val serverToolIds = node.modelToolIds[modelId].orEmpty()

        val payload = JSONObject().apply {
            put("model", modelId)
            put("messages", messagesArr)
            put("stream", true)
            put("chat_id", remoteChatId)
            put("id", assistantMsgId)
            put("session_id", sessionId)
            put("params", JSONObject().apply {
                put("temperature", settings.temperature)
                put("max_tokens", settings.maxTokens)
            })
            if (serverToolIds.isNotEmpty()) {
                val arr = JSONArray()
                serverToolIds.forEach { arr.put(it) }
                put("tool_ids", arr)
            }
            put("features", JSONObject().apply {
                put("web_search", false)
                put("code_interpreter", false)
                put("image_generation", false)
            })
        }

        val parser = ThinkTagStreamParser()
        var firstTokenAt = 0L
        var chunkCount = 0
        var serverTokPerSec = 0.0
        var serverTokenCount = 0
        var lastEmitAt = 0L
        var finalProgress = StreamProgress("", "", "", 0.0, 0, 1L)
        var liveStatusOverride: String? = null
        val emittedTraces = linkedMapOf<String, ToolCallTrace>()

        suspend fun emitProgress(force: Boolean = false, status: String? = null) {
            val now = SystemClock.elapsedRealtime()
            if (!force && now - lastEmitAt < 65L) return
            lastEmitAt = now
            val elapsed = (now - overallStart).coerceAtLeast(1L)
            val genElapsedSec = if (firstTokenAt > 0L) ((now - firstTokenAt).coerceAtLeast(100L)) / 1000.0 else 0.0
            val liveTps = when {
                serverTokPerSec > 0.0 -> serverTokPerSec
                genElapsedSec > 0.0 && chunkCount > 1 -> chunkCount / genElapsedSec
                else -> 0.0
            }
            val displayTokens = if (serverTokenCount > 0) serverTokenCount else chunkCount
            val (cleanContent, parsedTraces) = parseServerToolBlocks(parser.currentContent(), "${node.name} · 服务端MCP")
            if (parsedTraces.isNotEmpty() && onToolTraceUpdate != null) {
                for (tr in parsedTraces) {
                    val prev = emittedTraces[tr.id]
                    if (prev == null || prev.status != tr.status || prev.resultText != tr.resultText) {
                        emittedTraces[tr.id] = tr
                        withContext(Dispatchers.Main.immediate) { onToolTraceUpdate(tr) }
                    }
                }
            }
            val computedStatus = status ?: liveStatusOverride ?: when {
                cleanContent.isEmpty() && parser.currentThinking().isNotEmpty() -> "思考中…"
                liveTps > 0.0 -> String.format("%.1f tok/s", liveTps)
                else -> "Open WebUI 推理中…"
            }
            val snapshot = StreamProgress(
                content = cleanContent,
                thinking = parser.currentThinking(),
                statusText = computedStatus,
                tokensPerSec = liveTps,
                tokenCount = displayTokens,
                elapsedMs = elapsed
            )
            finalProgress = snapshot
            withContext(Dispatchers.Main.immediate) { onProgress(snapshot) }
        }

        fun ingestJson(chunk: JSONObject) {
            // Open WebUI status event
            chunk.optJSONObject("status")?.let { st ->
                val desc = st.optNonNullString("description")
                if (desc.isNotBlank()) liveStatusOverride = desc
            }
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
                liveStatusOverride = null
                parser.appendReasoning(reasoning)
            }
            val text = delta.optNonNullString("content")
            if (text.isNotEmpty()) {
                if (firstTokenAt == 0L) firstTokenAt = SystemClock.elapsedRealtime()
                chunkCount++
                liveStatusOverride = null
                parser.appendContent(text)
            }
        }

        try {
            val initMsg = if (serverToolIds.isNotEmpty()) {
                "连接 Open WebUI (${serverToolIds.size} 服务端 MCP 就绪)…"
            } else {
                "连接 Open WebUI…"
            }
            emitProgress(force = true, status = initMsg)

            fun buildReq(tok: String): Request = Request.Builder()
                .url("$origin/api/chat/completions")
                .header("Authorization", "Bearer $tok")
                .header("Accept", "text/event-stream")
                .header("Accept-Encoding", "identity")
                .post(payload.toString().toRequestBody(jsonType))
                .build()

            var call = client.newCall(buildReq(token))
            onCallCreated(call)
            var resp = call.execute()
            if (resp.code == 401 && node.email.isNotBlank() && node.password.isNotBlank()) {
                resp.close()
                val (newTok, retryErr) = signIn(origin, node.email, node.password)
                if (newTok == null) {
                    withContext(Dispatchers.Main.immediate) { onError(retryErr ?: "认证过期且重登失败") }
                    return@withContext
                }
                token = newTok
                withContext(Dispatchers.Main.immediate) { onTokenRefreshed(newTok) }
                call = client.newCall(buildReq(token))
                onCallCreated(call)
                resp = call.execute()
            }

            resp.use { r ->
                if (!r.isSuccessful) {
                    val errBody = r.body?.string().orEmpty().take(300)
                    withContext(Dispatchers.Main.immediate) {
                        onError("Open WebUI HTTP ${r.code}: ${errBody.ifBlank { r.message }}")
                    }
                    return@withContext
                }
                val body = r.body ?: run {
                    withContext(Dispatchers.Main.immediate) { onError("Open WebUI 返回空响应") }
                    return@withContext
                }
                val contentType = r.header("Content-Type").orEmpty()
                if (contentType.contains("application/json", ignoreCase = true)) {
                    val raw = body.string()
                    if (raw.isNotBlank()) ingestJson(JSONObject(raw))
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
                                runCatching { ingestJson(JSONObject(data)) }
                                emitProgress(force = false)
                            }
                        } else if (trimmed.startsWith("{")) {
                            runCatching { ingestJson(JSONObject(trimmed)) }
                            emitProgress(force = false)
                        }
                    }
                    parser.flush()
                }
            }

            val (cleanContent, finalTraces) = parseServerToolBlocks(parser.currentContent(), "${node.name} · 服务端MCP")
            if (finalTraces.isNotEmpty() && onToolTraceUpdate != null) {
                for (tr in finalTraces) {
                    withContext(Dispatchers.Main.immediate) { onToolTraceUpdate(tr) }
                }
            }

            // Persist chat snapshot back to Open WebUI so PC browser sees this mobile conversation too
            syncSessionSnapshotToServer(
                origin = origin,
                token = token,
                chatId = remoteChatId,
                title = session.title,
                modelId = modelId,
                history = history,
                assistantMsgId = assistantMsgId,
                assistantContent = parser.currentContent()
            )

            val elapsed = (SystemClock.elapsedRealtime() - overallStart).coerceAtLeast(1L)
            val genElapsedSec = if (firstTokenAt > 0L) ((SystemClock.elapsedRealtime() - firstTokenAt).coerceAtLeast(100L)) / 1000.0 else 0.0
            val finalTps = when {
                serverTokPerSec > 0.0 -> serverTokPerSec
                genElapsedSec > 0.0 && chunkCount > 0 -> chunkCount / genElapsedSec
                else -> 0.0
            }
            val finalTokens = if (serverTokenCount > 0) serverTokenCount else chunkCount
            finalProgress = StreamProgress(
                content = cleanContent,
                thinking = parser.currentThinking(),
                statusText = if (finalTps > 0.0) String.format("%.1f tok/s", finalTps) else "完成",
                tokensPerSec = finalTps,
                tokenCount = finalTokens,
                elapsedMs = elapsed
            )
            withContext(Dispatchers.Main.immediate) { onComplete(finalProgress) }
        } catch (e: IOException) {
            if (e.message?.contains("Canceled", ignoreCase = true) == true) {
                withContext(Dispatchers.Main.immediate) { onComplete(finalProgress.copy(statusText = "已停止")) }
            } else {
                withContext(Dispatchers.Main.immediate) {
                    onError("Open WebUI 网络中断: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        } catch (e: Exception) {
            withContext(Dispatchers.Main.immediate) {
                onError("Open WebUI 请求失败: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /**
     * Pulls recent cloud chat sessions from Open WebUI so conversations started on PC browser
     * can be inspected and continued natively on the phone.
     */
    suspend fun pullRecentSessions(
        node: ServerNode,
        limit: Int = 12
    ): Pair<List<ChatSession>, String?> = withContext(Dispatchers.IO) {
        val origin = normalizeOrigin(node.baseUrl)
        val (token, err) = resolveToken(node, forceRefresh = node.apiKey.isBlank())
        if (token == null) return@withContext emptyList<ChatSession>() to (err ?: "认证失败")

        try {
            val listReq = Request.Builder()
                .url("$origin/api/v1/chats/?page=1")
                .header("Authorization", "Bearer $token")
                .get()
                .build()
            val summaries = mutableListOf<RemoteChatSummary>()
            client.newCall(listReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext emptyList<ChatSession>() to "拉取云端列表失败 HTTP ${resp.code}"
                }
                val arr = JSONArray(resp.body?.string().orEmpty())
                for (i in 0 until minOf(arr.length(), limit)) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optNonNullString("id")
                    if (id.isNotBlank()) {
                        summaries.add(
                            RemoteChatSummary(
                                id = id,
                                title = o.optNonNullString("title").ifBlank { "云端对话" },
                                updatedAtSec = o.optLong("updated_at", System.currentTimeMillis() / 1000L)
                            )
                        )
                    }
                }
            }

            val synced = mutableListOf<ChatSession>()
            for (s in summaries) {
                val detailReq = Request.Builder()
                    .url("$origin/api/v1/chats/${s.id}")
                    .header("Authorization", "Bearer $token")
                    .get()
                    .build()
                runCatching {
                    client.newCall(detailReq).execute().use { resp ->
                        if (!resp.isSuccessful) return@use
                        val root = JSONObject(resp.body?.string().orEmpty())
                        val chatObj = root.optJSONObject("chat") ?: return@use
                        val modelsArr = chatObj.optJSONArray("models")
                        val modelId = modelsArr?.optString(0).orEmpty().ifBlank { node.models.firstOrNull().orEmpty() }
                        val msgs = mutableListOf<ChatMessage>()
                        val rawMsgs = chatObj.optJSONArray("messages")
                        if (rawMsgs != null && rawMsgs.length() > 0) {
                            for (j in 0 until rawMsgs.length()) {
                                val m = rawMsgs.optJSONObject(j) ?: continue
                                val roleStr = m.optNonNullString("role")
                                val rawContent = m.optNonNullString("content")
                                if (roleStr == "user") {
                                    msgs.add(ChatMessage(role = MessageRole.USER, content = rawContent))
                                } else if (roleStr == "assistant") {
                                    val (clean, traces) = parseServerToolBlocks(rawContent, "${node.name} · 服务端MCP")
                                    msgs.add(
                                        ChatMessage(
                                            role = MessageRole.ASSISTANT,
                                            content = clean,
                                            modelId = m.optNonNullString("model").ifBlank { modelId },
                                            nodeName = node.name,
                                            toolTraces = traces.toMutableList()
                                        )
                                    )
                                }
                            }
                        }
                        synced.add(
                            ChatSession(
                                title = "☁️ ${s.title}",
                                updatedAt = s.updatedAtSec * 1000L,
                                selectedNodeId = node.id,
                                selectedModelId = modelId,
                                remoteChatId = s.id,
                                remoteNodeId = node.id,
                                messages = msgs
                            )
                        )
                    }
                }
            }
            synced to null
        } catch (e: Exception) {
            emptyList<ChatSession>() to (e.message ?: e.javaClass.simpleName)
        }
    }
}
