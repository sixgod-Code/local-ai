package com.sixgod.localai.network

import android.os.SystemClock
import com.sixgod.localai.data.McpServerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class McpToolSpec(
    val server: McpServerConfig,
    val qualifiedName: String,
    val originalName: String,
    val description: String,
    val inputSchema: JSONObject
) {
    fun toOpenAiToolJson(): JSONObject = JSONObject().apply {
        put("type", "function")
        put("function", JSONObject().apply {
            put("name", qualifiedName)
            put("description", "[${server.name}] $description")
            put("parameters", inputSchema)
        })
    }
}

data class McpDiscoveryResult(
    val tools: List<McpToolSpec>,
    val latencyMs: Long,
    val error: String? = null
)

data class McpCallResult(
    val text: String,
    val isError: Boolean,
    val durationMs: Long
)

/**
 * Lightweight native Streamable HTTP MCP (Model Context Protocol) JSON-RPC 2.0 client.
 * Supports both JSON responses and SSE (`text/event-stream`) framed MCP responses plus optional
 * `Mcp-Session-Id` propagation and Bearer authentication.
 */
class McpClient {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val rpcCounter = AtomicInteger(1)

    suspend fun discoverTools(server: McpServerConfig): McpDiscoveryResult = withContext(Dispatchers.IO) {
        val start = SystemClock.elapsedRealtime()
        try {
            val sessionId = initializeSession(server)
            val listResp = rpcCall(server, sessionId, "tools/list", JSONObject())
            val resultObj = listResp.optJSONObject("result") ?: JSONObject()
            val toolsArr = resultObj.optJSONArray("tools") ?: JSONArray()
            val safePrefix = server.name.replace(Regex("[^a-zA-Z0-9_]"), "_").take(18).ifBlank { "mcp" }
            val specs = mutableListOf<McpToolSpec>()
            for (i in 0 until toolsArr.length()) {
                val t = toolsArr.optJSONObject(i) ?: continue
                val origName = t.optString("name").trim()
                if (origName.isBlank()) continue
                val desc = t.optString("description", origName)
                val schema = t.optJSONObject("inputSchema") ?: JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject())
                }
                specs.add(
                    McpToolSpec(
                        server = server,
                        qualifiedName = "${safePrefix}__${origName}",
                        originalName = origName,
                        description = desc,
                        inputSchema = schema
                    )
                )
            }
            McpDiscoveryResult(
                tools = specs,
                latencyMs = SystemClock.elapsedRealtime() - start
            )
        } catch (e: Exception) {
            McpDiscoveryResult(
                tools = emptyList(),
                latencyMs = SystemClock.elapsedRealtime() - start,
                error = e.message ?: e.javaClass.simpleName
            )
        }
    }

    suspend fun callTool(
        spec: McpToolSpec,
        argumentsJson: String
    ): McpCallResult = withContext(Dispatchers.IO) {
        val start = SystemClock.elapsedRealtime()
        try {
            val argsObj = try {
                if (argumentsJson.isBlank()) JSONObject() else JSONObject(argumentsJson)
            } catch (_: Exception) {
                JSONObject()
            }
            val sessionId = initializeSession(spec.server)
            val params = JSONObject().apply {
                put("name", spec.originalName)
                put("arguments", argsObj)
            }
            val resp = rpcCall(spec.server, sessionId, "tools/call", params)
            val elapsed = SystemClock.elapsedRealtime() - start
            val errObj = resp.optJSONObject("error")
            if (errObj != null) {
                return@withContext McpCallResult(
                    text = "MCP Error ${errObj.optInt("code")}: ${errObj.optString("message")}",
                    isError = true,
                    durationMs = elapsed
                )
            }
            val result = resp.optJSONObject("result") ?: JSONObject()
            val isErr = result.optBoolean("isError", false)
            val contentArr = result.optJSONArray("content")
            val text = if (contentArr != null) {
                buildString {
                    for (i in 0 until contentArr.length()) {
                        val item = contentArr.optJSONObject(i) ?: continue
                        val t = item.optString("text")
                        if (t.isNotEmpty()) {
                            if (isNotEmpty()) append('\n')
                            append(t)
                        }
                    }
                }.ifBlank { result.toString() }
            } else {
                result.toString()
            }
            McpCallResult(
                text = text.take(16000),
                isError = isErr,
                durationMs = elapsed
            )
        } catch (e: Exception) {
            McpCallResult(
                text = "MCP 调用异常: ${e.message ?: e.javaClass.simpleName}",
                isError = true,
                durationMs = SystemClock.elapsedRealtime() - start
            )
        }
    }

    private fun initializeSession(server: McpServerConfig): String? {
        val initParams = JSONObject().apply {
            put("protocolVersion", "2025-03-26")
            put("capabilities", JSONObject())
            put("clientInfo", JSONObject().apply {
                put("name", "LocalAI-Android")
                put("version", "2.0.0")
            })
        }
        val payload = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", rpcCounter.getAndIncrement())
            put("method", "initialize")
            put("params", initParams)
        }
        val req = buildRequest(server, null, payload.toString())
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("MCP initialize HTTP ${resp.code}: ${raw.take(180)}")
            }
            val sessionId = resp.header("Mcp-Session-Id")
            // Send initialized notification (best-effort)
            runCatching {
                val notif = JSONObject().apply {
                    put("jsonrpc", "2.0")
                    put("method", "notifications/initialized")
                }
                client.newCall(buildRequest(server, sessionId, notif.toString())).execute().close()
            }
            return sessionId
        }
    }

    private fun rpcCall(
        server: McpServerConfig,
        sessionId: String?,
        method: String,
        params: JSONObject
    ): JSONObject {
        val payload = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", rpcCounter.getAndIncrement())
            put("method", method)
            put("params", params)
        }
        val req = buildRequest(server, sessionId, payload.toString())
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("MCP $method HTTP ${resp.code}: ${raw.take(180)}")
            }
            return parseMcpBody(raw)
        }
    }

    private fun buildRequest(server: McpServerConfig, sessionId: String?, body: String): Request {
        val builder = Request.Builder()
            .url(server.url.trim())
            .post(body.toRequestBody(jsonType))
            .header("Accept", "application/json, text/event-stream")
            .header("Content-Type", "application/json")
        if (server.bearerToken.isNotBlank()) {
            builder.header("Authorization", "Bearer ${server.bearerToken.trim()}")
        }
        if (!sessionId.isNullOrBlank()) {
            builder.header("Mcp-Session-Id", sessionId)
        }
        return builder.build()
    }

    private fun parseMcpBody(raw: String): JSONObject {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{")) {
            return JSONObject(trimmed)
        }
        // Extract last JSON-RPC message from SSE stream
        var lastObj: JSONObject? = null
        trimmed.lines().forEach { line ->
            val l = line.trim()
            if (l.startsWith("data:")) {
                val payload = l.removePrefix("data:").trim()
                if (payload.startsWith("{")) {
                    runCatching { lastObj = JSONObject(payload) }
                }
            }
        }
        return lastObj ?: throw IllegalStateException("无法解析 MCP 响应: ${trimmed.take(160)}")
    }
}
