package com.sixgod.localai.network

import android.os.SystemClock
import com.sixgod.localai.data.AppSettings
import com.sixgod.localai.data.ChatMessage
import com.sixgod.localai.data.ChatSession
import com.sixgod.localai.data.MessageRole
import com.sixgod.localai.data.ServerNode
import com.sixgod.localai.data.ToolCallTrace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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

data class ParsedOpenWebUiContent(
    val content: String,
    val thinking: String,
    val traces: List<ToolCallTrace>
)

/**
 * Native Open WebUI backend client (v0.14+ compatible).
 * Handles BOTH Open WebUI v0.14+ async background task execution (`run_ids` + live chat polling,
 * required for server-side MCP tools like 127.0.0.1 root-mcp) AND classic HTTP SSE streams.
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

        private val detailsReasoningRegex = Regex(
            """<details\s+type="reasoning"([^>]*)>([\s\S]*?)</details>""",
            RegexOption.IGNORE_CASE
        )

        private val summaryTagRegex = Regex("""<summary>[\s\S]*?</summary>""", RegexOption.IGNORE_CASE)

        private fun htmlUnescape(raw: String): String = raw
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")

        private fun extractAttr(attrs: String, name: String): String {
            val m = Regex("""$name="([^"]*)"""").find(attrs)
            return htmlUnescape(m?.groupValues?.getOrNull(1).orEmpty())
        }

        internal fun parseServerToolBlocks(raw: String, serverName: String): Pair<String, List<ToolCallTrace>> {
            val parsed = parseRichOpenWebUiContent(raw, serverName)
            return parsed.content to parsed.traces
        }

        /**
         * Parses Open WebUI's rich HTML blocks (`<details type="tool_calls">`, `<details type="reasoning">`,
         * and `<think>...</think>`) into clean markdown content, collapsible thinking text, and MCP tool traces.
         */
        internal fun parseRichOpenWebUiContent(raw: String, serverName: String): ParsedOpenWebUiContent {
            val traces = mutableListOf<ToolCallTrace>()
            val thinkParts = mutableListOf<String>()

            var working = detailsToolRegex.replace(raw) { m ->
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
            }

            working = detailsReasoningRegex.replace(working) { m ->
                val inner = summaryTagRegex.replace(m.groupValues[2], "")
                    .lines()
                    .joinToString("\n") { it.removePrefix("> ").removePrefix(">") }
                    .trim()
                if (inner.isNotBlank()) thinkParts.add(htmlUnescape(inner))
                ""
            }

            val parser = ThinkTagStreamParser()
            parser.appendContent(working)
            parser.flush()
            if (parser.currentThinking().isNotBlank()) {
                thinkParts.add(parser.currentThinking().trim())
            }

            return ParsedOpenWebUiContent(
                content = parser.currentContent().trimStart('\n', ' '),
                thinking = thinkParts.joinToString("\n\n").trim(),
                traces = traces
            )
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
                    var token = JSONObject(body).optNonNullString("token")
                    if (token.isBlank()) {
                        for (cookie in resp.headers("Set-Cookie")) {
                            val m = Regex("""token=([^;]+)""").find(cookie)
                            val candidate = m?.groupValues?.getOrNull(1)?.trim('"').orEmpty()
                            if (candidate.length > 20) {
                                token = candidate
                                break
                            }
                        }
                    }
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

    /**
     * Prepares the remote Open WebUI chat with full history + an empty assistant placeholder (`done=false`)
     * so Open WebUI v0.14+ async MCP task pipeline writes live progress and final output right into it.
     * Automatically handles 401 token refresh AND falls back to /api/v1/chats/new if existingChatId was deleted.
     * Returns Pair(remoteChatId, refreshedTokenOrNull).
     */
    private suspend fun prepareRemoteChatWithPlaceholder(
        origin: String,
        node: ServerNode,
        initialToken: String,
        existingChatId: String,
        title: String,
        modelId: String,
        history: List<ApiMessage>,
        assistantMsgId: String
    ): Pair<String, String?> {
        var token = initialToken
        var refreshedToken: String? = null
        val historyMsgsObj = JSONObject()
        val msgListArr = JSONArray()
        var parentId: String? = null
        val nowSec = System.currentTimeMillis() / 1000L

        history.forEachIndexed { idx, m ->
            val mid = "m_${idx}_${UUID.randomUUID().toString().take(8)}"
            val obj = JSONObject().apply {
                put("id", mid)
                put("parentId", parentId ?: JSONObject.NULL)
                put("childrenIds", JSONArray())
                put("role", m.role)
                put("content", m.content)
                put("timestamp", nowSec)
                if (m.role == "assistant") {
                    put("model", modelId)
                    put("done", true)
                }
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
            put("content", "")
            put("model", modelId)
            put("modelName", modelId)
            put("done", false)
            put("timestamp", nowSec)
        }
        if (parentId != null) {
            historyMsgsObj.optJSONObject(parentId)?.optJSONArray("childrenIds")?.put(assistantMsgId)
        }
        historyMsgsObj.put(assistantMsgId, asstObj)
        msgListArr.put(asstObj)

        val payloadStr = JSONObject().apply {
            put("chat", JSONObject().apply {
                put("title", title.ifBlank { "Local AI 对话" })
                put("models", JSONArray().apply { put(modelId) })
                put("history", JSONObject().apply {
                    put("messages", historyMsgsObj)
                    put("currentId", assistantMsgId)
                })
                put("messages", msgListArr)
            })
        }.toString()

        fun postChat(url: String, tok: String): Pair<Int, String> {
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $tok")
                .post(payloadStr.toRequestBody(jsonType))
                .build()
            return runCatching {
                client.newCall(req).execute().use { resp ->
                    resp.code to resp.body?.string().orEmpty()
                }
            }.getOrDefault(0 to "")
        }

        if (existingChatId.isNotBlank()) {
            var (code, body) = postChat("$origin/api/v1/chats/$existingChatId", token)
            if (code == 401 && node.email.isNotBlank() && node.password.isNotBlank()) {
                val (newTok, _) = signIn(origin, node.email, node.password)
                if (newTok != null) {
                    token = newTok
                    refreshedToken = newTok
                    val retry = postChat("$origin/api/v1/chats/$existingChatId", token)
                    code = retry.first
                    body = retry.second
                }
            }
            if (code in 200..299) {
                val id = runCatching { JSONObject(body).optNonNullString("id") }.getOrDefault("")
                if (id.isNotBlank()) return id to refreshedToken
                return existingChatId to refreshedToken
            }
            // Existing remote chat was deleted or inaccessible (401/404): fall through to create a fresh chat
        }

        var (newCode, newBody) = postChat("$origin/api/v1/chats/new", token)
        if (newCode == 401 && node.email.isNotBlank() && node.password.isNotBlank()) {
            val (newTok, _) = signIn(origin, node.email, node.password)
            if (newTok != null) {
                token = newTok
                refreshedToken = newTok
                val retry = postChat("$origin/api/v1/chats/new", token)
                newCode = retry.first
                newBody = retry.second
            }
        }
        val createdId = if (newCode in 200..299) {
            runCatching { JSONObject(newBody).optNonNullString("id") }.getOrDefault("")
        } else ""
        return createdId to refreshedToken
    }

    /**
     * Streams chat via Open WebUI /api/chat/completions.
     * Automatically detects Open WebUI v0.14+ async `run_ids` background task mode and polls
     * `GET /api/v1/chats/{chat_id}` for real-time content, thinking, and server-side MCP tool execution!
     */
    suspend fun streamChat(
        node: ServerNode,
        modelId: String,
        session: ChatSession,
        history: List<ApiMessage>,
        settings: AppSettings,
        onTokenRefreshed: suspend (String) -> Unit,
        onRemoteChatLinked: suspend (String) -> Unit,
        onRemoteMessageCreated: (suspend (String, String) -> Unit)? = null,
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
            messagesArr.put(JSONObject().apply {
                put("role", msg.role)
                put("content", msg.content)
            })
        }

        val assistantMsgId = UUID.randomUUID().toString()
        val existingRemoteId = if (session.remoteNodeId == node.id) session.remoteChatId else ""
        val (remoteChatId, prepNewToken) = prepareRemoteChatWithPlaceholder(
            origin = origin,
            node = node,
            initialToken = token,
            existingChatId = existingRemoteId,
            title = session.title,
            modelId = modelId,
            history = history,
            assistantMsgId = assistantMsgId
        )
        if (prepNewToken != null) {
            token = prepNewToken
            withContext(Dispatchers.Main.immediate) { onTokenRefreshed(prepNewToken) }
        }
        if (remoteChatId.isNotBlank() && remoteChatId != session.remoteChatId) {
            withContext(Dispatchers.Main.immediate) { onRemoteChatLinked(remoteChatId) }
        }
        if (remoteChatId.isNotBlank() && onRemoteMessageCreated != null) {
            withContext(Dispatchers.Main.immediate) { onRemoteMessageCreated(remoteChatId, assistantMsgId) }
        }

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

        val serverLabel = "${node.name} · 服务端MCP"
        val emittedTraces = linkedMapOf<String, ToolCallTrace>()
        var finalProgress = StreamProgress("", "", "", 0.0, 0, 1L)

        suspend fun syncTraces(traces: List<ToolCallTrace>) {
            if (traces.isEmpty() || onToolTraceUpdate == null) return
            for (tr in traces) {
                val prev = emittedTraces[tr.id]
                if (prev == null || prev.status != tr.status || prev.resultText != tr.resultText) {
                    emittedTraces[tr.id] = tr
                    withContext(Dispatchers.Main.immediate) { onToolTraceUpdate(tr) }
                }
            }
        }

        try {
            val initMsg = if (serverToolIds.isNotEmpty()) {
                "连接 Open WebUI (${serverToolIds.size} 服务端 MCP 就绪)…"
            } else {
                "连接 Open WebUI…"
            }
            withContext(Dispatchers.Main.immediate) {
                onProgress(StreamProgress("", "", initMsg, 0.0, 0, 1L))
            }

            fun buildReq(tok: String): Request = Request.Builder()
                .url("$origin/api/chat/completions")
                .header("Authorization", "Bearer $tok")
                .header("Accept", "text/event-stream, application/json")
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

            var isAsyncRunMode = false
            val sseParser = ThinkTagStreamParser()
            var firstTokenAt = 0L
            var chunkCount = 0
            var serverTokPerSec = 0.0
            var serverTokenCount = 0
            var lastEmitAt = 0L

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
                    val raw = body.string().trim()
                    if (raw.startsWith("{")) {
                        val obj = JSONObject(raw)
                        if (obj.has("run_ids") || (obj.optBoolean("status", false) && obj.has("chat_id"))) {
                            isAsyncRunMode = true
                        } else {
                            // Classic synchronous JSON completion
                            val choice = obj.optJSONArray("choices")?.optJSONObject(0)
                            val msg = choice?.optJSONObject("message") ?: choice?.optJSONObject("delta")
                            msg?.let {
                                sseParser.appendReasoning(it.optNonNullString("reasoning_content"))
                                sseParser.appendContent(it.optNonNullString("content"))
                            }
                            sseParser.flush()
                        }
                    }
                } else {
                    val source = body.source()
                    while (!source.exhausted()) {
                        val line = source.readUtf8Line() ?: break
                        val trimmed = line.trim()
                        if (trimmed.isEmpty() || trimmed.startsWith(":")) continue
                        val data = if (trimmed.startsWith("data:")) trimmed.removePrefix("data:").trim() else trimmed
                        if (data == "[DONE]") break
                        if (data.startsWith("{")) {
                            runCatching {
                                val chunk = JSONObject(data)
                                if (chunk.has("run_ids")) {
                                    isAsyncRunMode = true
                                } else {
                                    chunk.optJSONObject("timings")?.let { t ->
                                        val pps = t.optDouble("predicted_per_second", 0.0)
                                        if (pps > 0.0) serverTokPerSec = pps
                                        val pn = t.optInt("predicted_n", 0)
                                        if (pn > 0) serverTokenCount = pn
                                    }
                                    val choice = chunk.optJSONArray("choices")?.optJSONObject(0)
                                    val delta = choice?.optJSONObject("delta") ?: choice?.optJSONObject("message")
                                    if (delta != null) {
                                        val rText = delta.optNonNullString("reasoning_content")
                                            .ifEmpty { delta.optNonNullString("reasoning") }
                                        if (rText.isNotEmpty()) {
                                            if (firstTokenAt == 0L) firstTokenAt = SystemClock.elapsedRealtime()
                                            chunkCount++
                                            sseParser.appendReasoning(rText)
                                        }
                                        val cText = delta.optNonNullString("content")
                                        if (cText.isNotEmpty()) {
                                            if (firstTokenAt == 0L) firstTokenAt = SystemClock.elapsedRealtime()
                                            chunkCount++
                                            sseParser.appendContent(cText)
                                        }
                                    }
                                }
                            }
                            val now = SystemClock.elapsedRealtime()
                            if (!isAsyncRunMode && now - lastEmitAt >= 65L) {
                                lastEmitAt = now
                                val parsed = parseRichOpenWebUiContent(sseParser.currentContent(), serverLabel)
                                syncTraces(parsed.traces)
                                val elapsed = (now - overallStart).coerceAtLeast(1L)
                                val snap = StreamProgress(
                                    content = parsed.content,
                                    thinking = listOf(sseParser.currentThinking(), parsed.thinking)
                                        .filter { it.isNotBlank() }.joinToString("\n\n"),
                                    statusText = if (serverTokPerSec > 0.0) String.format("%.1f tok/s", serverTokPerSec) else "生成中…",
                                    tokensPerSec = serverTokPerSec,
                                    tokenCount = if (serverTokenCount > 0) serverTokenCount else chunkCount,
                                    elapsedMs = elapsed
                                )
                                finalProgress = snap
                                withContext(Dispatchers.Main.immediate) { onProgress(snap) }
                            }
                        }
                    }
                    sseParser.flush()
                }
            }

            if (isAsyncRunMode && remoteChatId.isNotBlank()) {
                // Poll Open WebUI chat record until server-side MCP + LLM pipeline sets done=true
                val pollMaxAttempts = 600 // up to ~10 minutes for multi-turn MCP / scraping tasks
                var lastRawContent = ""
                var lastStatusDesc = if (serverToolIds.isNotEmpty()) "服务端 Root MCP 执行中…" else "云端推理中…"
                var completed = false

                for (attempt in 1..pollMaxAttempts) {
                    if (!isActive) return@withContext
                    delay(if (attempt <= 4) 700L else 1000L)
                    if (!isActive) return@withContext

                    fun execPoll(tok: String): Pair<Int, String> {
                        val pollReq = Request.Builder()
                            .url("$origin/api/v1/chats/$remoteChatId")
                            .header("Authorization", "Bearer $tok")
                            .get()
                            .build()
                        val pollCall = client.newCall(pollReq)
                        onCallCreated(pollCall)
                        return runCatching {
                            pollCall.execute().use { pr ->
                                pr.code to pr.body?.string().orEmpty()
                            }
                        }.getOrDefault(0 to "")
                    }

                    var (pCode, pBody) = execPoll(token.orEmpty())
                    if (pCode == 401 && node.email.isNotBlank() && node.password.isNotBlank()) {
                        val (newTok, _) = signIn(origin, node.email, node.password)
                        if (newTok != null) {
                            token = newTok
                            withContext(Dispatchers.Main.immediate) { onTokenRefreshed(newTok) }
                            val retry = execPoll(newTok)
                            pCode = retry.first
                            pBody = retry.second
                        }
                    }

                    var msgObj: JSONObject? = null
                    if (pCode in 200..299 && pBody.isNotBlank()) {
                        runCatching {
                            val root = JSONObject(pBody)
                            val chatObj = root.optJSONObject("chat")
                            val histMsgs = chatObj?.optJSONObject("history")?.optJSONObject("messages")
                            msgObj = histMsgs?.optJSONObject(assistantMsgId)
                            if (msgObj == null) {
                                val arr = chatObj?.optJSONArray("messages")
                                if (arr != null) {
                                    for (k in arr.length() - 1 downTo 0) {
                                        val candidate = arr.optJSONObject(k)
                                        if (candidate?.optNonNullString("id") == assistantMsgId ||
                                            candidate?.optNonNullString("role") == "assistant"
                                        ) {
                                            msgObj = candidate
                                            break
                                        }
                                    }
                                }
                            }
                        }
                    }

                    val m = msgObj ?: continue
                    val rawContent = m.optNonNullString("content")
                    val doneFlag = m.optBoolean("done", false)
                    val errObj = m.optJSONObject("error")
                    val errMsg = errObj?.optNonNullString("content").orEmpty()
                        .ifBlank { m.optNonNullString("error") }

                    val statusHistory = m.optJSONArray("statusHistory")
                    if (statusHistory != null && statusHistory.length() > 0) {
                        val lastSt = statusHistory.optJSONObject(statusHistory.length() - 1)
                        val desc = lastSt?.optNonNullString("description").orEmpty()
                        if (desc.isNotBlank()) lastStatusDesc = desc
                    }

                    if (rawContent.isNotEmpty() && firstTokenAt == 0L) {
                        firstTokenAt = SystemClock.elapsedRealtime()
                    }

                    val parsed = parseRichOpenWebUiContent(rawContent, serverLabel)
                    syncTraces(parsed.traces)

                    val elapsed = (SystemClock.elapsedRealtime() - overallStart).coerceAtLeast(1L)
                    val estTokens = (parsed.content.length / 2).coerceAtLeast(if (rawContent.isNotEmpty()) 1 else 0)
                    val genSec = if (firstTokenAt > 0L) ((SystemClock.elapsedRealtime() - firstTokenAt).coerceAtLeast(500L)) / 1000.0 else 0.0
                    val estTps = if (genSec > 0.0 && estTokens > 2) estTokens / genSec else 0.0
                    val liveStatus = when {
                        doneFlag && estTps > 0.0 -> String.format("%.1f tok/s", estTps)
                        doneFlag -> "完成"
                        parsed.traces.any { it.status == "running" } -> "⚙️ 执行服务端 MCP 工具…"
                        rawContent.isEmpty() -> lastStatusDesc
                        parsed.content.isEmpty() && parsed.thinking.isNotEmpty() -> "💭 深度思考中…"
                        else -> "流式接收中…"
                    }

                    val snap = StreamProgress(
                        content = parsed.content,
                        thinking = parsed.thinking,
                        statusText = liveStatus,
                        tokensPerSec = estTps,
                        tokenCount = estTokens,
                        elapsedMs = elapsed
                    )
                    finalProgress = snap
                    if (rawContent != lastRawContent || attempt % 2 == 0 || doneFlag) {
                        lastRawContent = rawContent
                        withContext(Dispatchers.Main.immediate) { onProgress(snap) }
                    }

                    if (errMsg.isNotBlank()) {
                        withContext(Dispatchers.Main.immediate) { onError("Open WebUI: $errMsg") }
                        return@withContext
                    }
                    if (doneFlag) {
                        completed = true
                        break
                    }
                }

                if (!completed && finalProgress.content.isBlank() && finalProgress.thinking.isBlank()) {
                    withContext(Dispatchers.Main.immediate) {
                        onError("Open WebUI 后台任务超时未返回内容")
                    }
                    return@withContext
                }
                withContext(Dispatchers.Main.immediate) { onComplete(finalProgress) }
                return@withContext
            }

            // Classic non-async SSE finish
            val parsed = parseRichOpenWebUiContent(sseParser.currentContent(), serverLabel)
            syncTraces(parsed.traces)
            val elapsed = (SystemClock.elapsedRealtime() - overallStart).coerceAtLeast(1L)
            val genElapsedSec = if (firstTokenAt > 0L) ((SystemClock.elapsedRealtime() - firstTokenAt).coerceAtLeast(100L)) / 1000.0 else 0.0
            val finalTps = when {
                serverTokPerSec > 0.0 -> serverTokPerSec
                genElapsedSec > 0.0 && chunkCount > 0 -> chunkCount / genElapsedSec
                else -> 0.0
            }
            finalProgress = StreamProgress(
                content = parsed.content,
                thinking = listOf(sseParser.currentThinking(), parsed.thinking).filter { it.isNotBlank() }.joinToString("\n\n"),
                statusText = if (finalTps > 0.0) String.format("%.1f tok/s", finalTps) else "完成",
                tokensPerSec = finalTps,
                tokenCount = if (serverTokenCount > 0) serverTokenCount else chunkCount,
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
     * Resumes polling an existing in-flight or already-completed Open WebUI remote message
     * after the Android app process was killed or restarted.
     */
    suspend fun pollExistingRemoteMessage(
        node: ServerNode,
        remoteChatId: String,
        assistantMsgId: String,
        onTokenRefreshed: suspend (String) -> Unit,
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

        val serverLabel = "${node.name} · 服务端MCP"
        val emittedTraces = linkedMapOf<String, ToolCallTrace>()
        var lastRawContent = ""
        var finalProgress = StreamProgress("", "", "续接云端回复…", 0.0, 0, 1L)
        var completed = false

        try {
            for (attempt in 1..600) {
                if (!isActive) return@withContext
                if (attempt > 1) delay(1000L)
                if (!isActive) return@withContext

                fun execPoll(tok: String): Pair<Int, String> {
                    val req = Request.Builder()
                        .url("$origin/api/v1/chats/$remoteChatId")
                        .header("Authorization", "Bearer $tok")
                        .get()
                        .build()
                    val call = client.newCall(req)
                    onCallCreated(call)
                    return runCatching {
                        call.execute().use { r -> r.code to r.body?.string().orEmpty() }
                    }.getOrDefault(0 to "")
                }

                var (code, body) = execPoll(token.orEmpty())
                if (code == 401 && node.email.isNotBlank() && node.password.isNotBlank()) {
                    val (newTok, _) = signIn(origin, node.email, node.password)
                    if (newTok != null) {
                        token = newTok
                        withContext(Dispatchers.Main.immediate) { onTokenRefreshed(newTok) }
                        val retry = execPoll(newTok)
                        code = retry.first
                        body = retry.second
                    }
                }
                if (code == 404) {
                    withContext(Dispatchers.Main.immediate) { onError("云端会话已不存在") }
                    return@withContext
                }
                if (code !in 200..299 || body.isBlank()) continue

                val msgObj = runCatching {
                    val root = JSONObject(body)
                    val chatObj = root.optJSONObject("chat")
                    val histMsgs = chatObj?.optJSONObject("history")?.optJSONObject("messages")
                    var found = histMsgs?.optJSONObject(assistantMsgId)
                    if (found == null) {
                        val arr = chatObj?.optJSONArray("messages")
                        if (arr != null) {
                            for (k in arr.length() - 1 downTo 0) {
                                val cand = arr.optJSONObject(k)
                                if (cand?.optNonNullString("id") == assistantMsgId ||
                                    cand?.optNonNullString("role") == "assistant"
                                ) {
                                    found = cand
                                    break
                                }
                            }
                        }
                    }
                    found
                }.getOrNull() ?: continue

                val rawContent = msgObj.optNonNullString("content")
                val doneFlag = msgObj.optBoolean("done", false)
                val errObj = msgObj.optJSONObject("error")
                val errMsg = errObj?.optNonNullString("content").orEmpty()
                    .ifBlank { msgObj.optNonNullString("error") }

                val parsed = parseRichOpenWebUiContent(rawContent, serverLabel)
                if (parsed.traces.isNotEmpty() && onToolTraceUpdate != null) {
                    for (tr in parsed.traces) {
                        val prev = emittedTraces[tr.id]
                        if (prev == null || prev.status != tr.status || prev.resultText != tr.resultText) {
                            emittedTraces[tr.id] = tr
                            withContext(Dispatchers.Main.immediate) { onToolTraceUpdate(tr) }
                        }
                    }
                }

                val elapsed = (SystemClock.elapsedRealtime() - overallStart).coerceAtLeast(1L)
                val snap = StreamProgress(
                    content = parsed.content,
                    thinking = parsed.thinking,
                    statusText = if (doneFlag) "云端已续接完成" else "云端后台生成中…",
                    tokensPerSec = 0.0,
                    tokenCount = (parsed.content.length / 2).coerceAtLeast(if (rawContent.isNotEmpty()) 1 else 0),
                    elapsedMs = elapsed
                )
                finalProgress = snap
                if (rawContent != lastRawContent || doneFlag) {
                    lastRawContent = rawContent
                    withContext(Dispatchers.Main.immediate) { onProgress(snap) }
                }
                if (errMsg.isNotBlank()) {
                    withContext(Dispatchers.Main.immediate) { onError("Open WebUI: $errMsg") }
                    return@withContext
                }
                if (doneFlag) {
                    completed = true
                    break
                }
            }
            if (!completed && finalProgress.content.isBlank() && finalProgress.thinking.isBlank()) {
                withContext(Dispatchers.Main.immediate) { onError("云端后台任务超时未返回内容") }
                return@withContext
            }
            withContext(Dispatchers.Main.immediate) { onComplete(finalProgress) }
        } catch (e: Exception) {
            withContext(Dispatchers.Main.immediate) { onError("云端续接失败: ${e.message ?: e.javaClass.simpleName}") }
        }
    }

    /**
     * Pulls recent cloud chat sessions from Open WebUI so conversations started on PC browser
     * can be inspected and continued natively on the phone.
     */
    suspend fun pullRecentSessions(
        node: ServerNode,
        limit: Int = 12,
        onTokenRefreshed: (suspend (String) -> Unit)? = null
    ): Pair<List<ChatSession>, String?> = withContext(Dispatchers.IO) {
        val origin = normalizeOrigin(node.baseUrl)
        var (token, err) = resolveToken(node, forceRefresh = node.apiKey.isBlank())
        if (token == null) return@withContext emptyList<ChatSession>() to (err ?: "认证失败")
        if (token != node.apiKey.trim() && onTokenRefreshed != null) {
            withContext(Dispatchers.Main.immediate) { onTokenRefreshed(token) }
        }

        try {
            fun callList(tok: String) = client.newCall(
                Request.Builder()
                    .url("$origin/api/v1/chats/?page=1")
                    .header("Authorization", "Bearer $tok")
                    .get()
                    .build()
            ).execute()

            val summaries = mutableListOf<RemoteChatSummary>()
            var listResp = callList(token)
            if (listResp.code == 401 && node.email.isNotBlank() && node.password.isNotBlank()) {
                listResp.close()
                val (newTok, reloginErr) = signIn(origin, node.email, node.password)
                if (newTok == null) {
                    return@withContext emptyList<ChatSession>() to (reloginErr ?: "登录过期且自动重登失败")
                }
                token = newTok
                if (onTokenRefreshed != null) {
                    withContext(Dispatchers.Main.immediate) { onTokenRefreshed(newTok) }
                }
                listResp = callList(token)
            }
            listResp.use { resp ->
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
                        val orderedRaw = mutableListOf<JSONObject>()
                        val histObj = chatObj.optJSONObject("history")
                        val histMap = histObj?.optJSONObject("messages")
                        if (histMap != null && histMap.length() > 0) {
                            val chain = mutableListOf<JSONObject>()
                            val seen = HashSet<String>()
                            var curId = histObj.optNonNullString("currentId")
                            while (curId.isNotBlank() && histMap.has(curId) && seen.add(curId)) {
                                val nodeObj = histMap.optJSONObject(curId) ?: break
                                chain.add(nodeObj)
                                curId = nodeObj.optNonNullString("parentId")
                            }
                            if (chain.isNotEmpty()) {
                                orderedRaw.addAll(chain.reversed())
                            } else {
                                val all = mutableListOf<JSONObject>()
                                val keys = histMap.keys()
                                while (keys.hasNext()) {
                                    histMap.optJSONObject(keys.next())?.let { all.add(it) }
                                }
                                all.sortBy { it.optLong("timestamp", 0L) }
                                orderedRaw.addAll(all)
                            }
                        }
                        if (orderedRaw.isEmpty()) {
                            val rawMsgs = chatObj.optJSONArray("messages")
                            if (rawMsgs != null) {
                                for (j in 0 until rawMsgs.length()) {
                                    rawMsgs.optJSONObject(j)?.let { orderedRaw.add(it) }
                                }
                            }
                        }
                        for (m in orderedRaw) {
                            val roleStr = m.optNonNullString("role")
                            val rawContent = m.optNonNullString("content")
                            if (roleStr == "user") {
                                msgs.add(ChatMessage(role = MessageRole.USER, content = rawContent))
                            } else if (roleStr == "assistant") {
                                val parsed = parseRichOpenWebUiContent(rawContent, "${node.name} · 服务端MCP")
                                msgs.add(
                                    ChatMessage(
                                        role = MessageRole.ASSISTANT,
                                        content = parsed.content,
                                        thinking = parsed.thinking,
                                        modelId = m.optNonNullString("model").ifBlank { modelId },
                                        nodeName = node.name,
                                        toolTraces = parsed.traces.toMutableList()
                                    )
                                )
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

    /**
     * Permanently deletes a cloud-synced chat from Open WebUI (DELETE /api/v1/chats/{id})
     * so deleted chats never resurrect on the next cloud sync.
     */
    suspend fun deleteRemoteChat(
        node: ServerNode,
        remoteChatId: String,
        onTokenRefreshed: (suspend (String) -> Unit)? = null
    ): Pair<Boolean, String?> = withContext(Dispatchers.IO) {
        if (remoteChatId.isBlank()) return@withContext true to null
        val origin = normalizeOrigin(node.baseUrl)
        var (token, err) = resolveToken(node, forceRefresh = node.apiKey.isBlank())
        if (token == null) return@withContext false to (err ?: "认证失败")

        try {
            fun callDelete(tok: String) = client.newCall(
                Request.Builder()
                    .url("$origin/api/v1/chats/$remoteChatId")
                    .header("Authorization", "Bearer $tok")
                    .delete()
                    .build()
            ).execute()

            var resp = callDelete(token)
            if (resp.code == 401 && node.email.isNotBlank() && node.password.isNotBlank()) {
                resp.close()
                val (newTok, reloginErr) = signIn(origin, node.email, node.password)
                if (newTok == null) return@withContext false to (reloginErr ?: "重登失败")
                token = newTok
                if (onTokenRefreshed != null) {
                    withContext(Dispatchers.Main.immediate) { onTokenRefreshed(newTok) }
                }
                resp = callDelete(token)
            }
            resp.use { r ->
                if (r.isSuccessful || r.code == 404) true to null
                else false to "云端删除失败 HTTP ${r.code}"
            }
        } catch (e: Exception) {
            false to (e.message ?: e.javaClass.simpleName)
        }
    }
}
