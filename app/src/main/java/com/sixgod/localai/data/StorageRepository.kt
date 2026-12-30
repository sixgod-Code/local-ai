package com.sixgod.localai.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

class StorageRepository(context: Context) {

    private val appDir: File = context.filesDir
    private val nodesFile: File = File(appDir, "nodes.json")
    private val mcpFile: File = File(appDir, "mcp_servers.json")
    private val sessionsFile: File = File(appDir, "sessions.json")
    private val settingsFile: File = File(appDir, "settings.json")

    fun loadNodes(): MutableList<ServerNode> {
        if (!nodesFile.exists()) return mutableListOf()
        return try {
            parseNodesJson(nodesFile.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun saveNodes(nodes: List<ServerNode>) {
        atomicWrite(nodesFile, serializeNodesJson(nodes))
    }

    fun exportNodesJson(nodes: List<ServerNode>): String = serializeNodesJson(nodes)

    fun importNodesJson(raw: String): MutableList<ServerNode> {
        val parsed = parseNodesJson(raw)
        if (parsed.isNotEmpty()) saveNodes(parsed)
        return parsed
    }

    private fun parseNodesJson(raw: String): MutableList<ServerNode> {
        val result = mutableListOf<ServerNode>()
        val trimmed = raw.trim()
        val arr = if (trimmed.startsWith("{")) {
            JSONObject(trimmed).optJSONArray("nodes") ?: JSONArray()
        } else {
            JSONArray(trimmed)
        }
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val modelsArr = obj.optJSONArray("models") ?: JSONArray()
            val models = mutableListOf<String>()
            for (j in 0 until modelsArr.length()) {
                val m = modelsArr.optString(j)
                if (m.isNotBlank()) models.add(m)
            }
            val url = obj.optString("baseUrl").trim()
            if (url.isBlank()) continue
            result.add(
                ServerNode(
                    id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                    name = obj.optString("name").ifBlank { url },
                    baseUrl = url,
                    apiKey = obj.optString("apiKey", ""),
                    note = obj.optString("note", ""),
                    models = models,
                    lastLatencyMs = obj.optLong("lastLatencyMs", -1L),
                    enabled = obj.optBoolean("enabled", true)
                )
            )
        }
        return result
    }

    private fun serializeNodesJson(nodes: List<ServerNode>): String {
        val arr = JSONArray()
        nodes.forEach { n ->
            val obj = JSONObject()
            obj.put("id", n.id)
            obj.put("name", n.name)
            obj.put("baseUrl", n.baseUrl)
            obj.put("apiKey", n.apiKey)
            obj.put("note", n.note)
            obj.put("lastLatencyMs", n.lastLatencyMs)
            obj.put("enabled", n.enabled)
            val modelsArr = JSONArray()
            n.models.forEach { modelsArr.put(it) }
            obj.put("models", modelsArr)
            arr.put(obj)
        }
        return arr.toString(2)
    }

    fun loadMcpServers(): MutableList<McpServerConfig> {
        if (!mcpFile.exists()) return mutableListOf()
        return try {
            val arr = JSONArray(mcpFile.readText(Charsets.UTF_8))
            val list = mutableListOf<McpServerConfig>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("url").trim()
                if (url.isBlank()) continue
                val toolsArr = obj.optJSONArray("cachedTools") ?: JSONArray()
                val tools = mutableListOf<String>()
                for (j in 0 until toolsArr.length()) {
                    val t = toolsArr.optString(j)
                    if (t.isNotBlank()) tools.add(t)
                }
                list.add(
                    McpServerConfig(
                        id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                        name = obj.optString("name").ifBlank { url },
                        url = url,
                        bearerToken = obj.optString("bearerToken", ""),
                        enabled = obj.optBoolean("enabled", true),
                        requireApproval = obj.optBoolean("requireApproval", true),
                        cachedTools = tools
                    )
                )
            }
            list
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun saveMcpServers(servers: List<McpServerConfig>) {
        val arr = JSONArray()
        servers.forEach { s ->
            val obj = JSONObject()
            obj.put("id", s.id)
            obj.put("name", s.name)
            obj.put("url", s.url)
            obj.put("bearerToken", s.bearerToken)
            obj.put("enabled", s.enabled)
            obj.put("requireApproval", s.requireApproval)
            val tArr = JSONArray()
            s.cachedTools.forEach { tArr.put(it) }
            obj.put("cachedTools", tArr)
            arr.put(obj)
        }
        atomicWrite(mcpFile, arr.toString(2))
    }

    fun loadSettings(): AppSettings {
        if (!settingsFile.exists()) return AppSettings()
        return try {
            val obj = JSONObject(settingsFile.readText(Charsets.UTF_8))
            AppSettings(
                systemPrompt = obj.optString("systemPrompt", ""),
                temperature = obj.optDouble("temperature", 0.7),
                maxTokens = obj.optInt("maxTokens", 4096),
                contextTurns = obj.optInt("contextTurns", 12),
                enableThinking = obj.optBoolean("enableThinking", true),
                enableMcpTools = obj.optBoolean("enableMcpTools", false),
                lastNodeId = obj.optString("lastNodeId", ""),
                lastModelId = obj.optString("lastModelId", ""),
                voiceSpeaker = obj.optString("voiceSpeaker", "zf_001"),
                voiceSpeed = obj.optDouble("voiceSpeed", 1.05),
                voiceAutoMode = obj.optBoolean("voiceAutoMode", true),
                voiceSpokenPrompt = obj.optBoolean("voiceSpokenPrompt", true),
                voiceThinkInCall = obj.optBoolean("voiceThinkInCall", false),
                voiceVolumeBoost = obj.optInt("voiceVolumeBoost", 175)
            )
        } catch (_: Exception) {
            AppSettings()
        }
    }

    fun saveSettings(settings: AppSettings) {
        val obj = JSONObject()
        obj.put("systemPrompt", settings.systemPrompt)
        obj.put("temperature", settings.temperature)
        obj.put("maxTokens", settings.maxTokens)
        obj.put("contextTurns", settings.contextTurns)
        obj.put("enableThinking", settings.enableThinking)
        obj.put("enableMcpTools", settings.enableMcpTools)
        obj.put("lastNodeId", settings.lastNodeId)
        obj.put("lastModelId", settings.lastModelId)
        obj.put("voiceSpeaker", settings.voiceSpeaker)
        obj.put("voiceSpeed", settings.voiceSpeed)
        obj.put("voiceAutoMode", settings.voiceAutoMode)
        obj.put("voiceSpokenPrompt", settings.voiceSpokenPrompt)
        obj.put("voiceThinkInCall", settings.voiceThinkInCall)
        obj.put("voiceVolumeBoost", settings.voiceVolumeBoost)
        atomicWrite(settingsFile, obj.toString(2))
    }

    fun loadSessions(): MutableList<ChatSession> {
        if (!sessionsFile.exists()) return mutableListOf()
        return try {
            val arr = JSONArray(sessionsFile.readText(Charsets.UTF_8))
            val sessions = mutableListOf<ChatSession>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val msgsArr = obj.optJSONArray("messages") ?: JSONArray()
                val msgs = mutableListOf<ChatMessage>()
                for (j in 0 until msgsArr.length()) {
                    val mObj = msgsArr.optJSONObject(j) ?: continue
                    val role = try {
                        MessageRole.valueOf(mObj.optString("role", "USER"))
                    } catch (_: Exception) {
                        MessageRole.USER
                    }
                    val compareArr = mObj.optJSONArray("compareEntries") ?: JSONArray()
                    val compareList = mutableListOf<CompareEntry>()
                    for (k in 0 until compareArr.length()) {
                        val cObj = compareArr.optJSONObject(k) ?: continue
                        compareList.add(
                            CompareEntry(
                                id = cObj.optString("id").ifBlank { UUID.randomUUID().toString() },
                                nodeId = cObj.optString("nodeId"),
                                nodeName = cObj.optString("nodeName"),
                                modelId = cObj.optString("modelId"),
                                content = cObj.optString("content"),
                                thinking = cObj.optString("thinking"),
                                isStreaming = false,
                                tokensPerSec = cObj.optDouble("tokensPerSec", 0.0),
                                tokenCount = cObj.optInt("tokenCount", 0),
                                elapsedMs = cObj.optLong("elapsedMs", 0L),
                                error = cObj.optString("error").ifBlank { null },
                                thinkingExpanded = false,
                                adopted = cObj.optBoolean("adopted", false)
                            )
                        )
                    }
                    val toolArr = mObj.optJSONArray("toolTraces") ?: JSONArray()
                    val toolList = mutableListOf<ToolCallTrace>()
                    for (t in 0 until toolArr.length()) {
                        val tObj = toolArr.optJSONObject(t) ?: continue
                        toolList.add(
                            ToolCallTrace(
                                id = tObj.optString("id").ifBlank { UUID.randomUUID().toString() },
                                serverName = tObj.optString("serverName"),
                                toolName = tObj.optString("toolName"),
                                argumentsJson = tObj.optString("argumentsJson", "{}"),
                                resultText = tObj.optString("resultText"),
                                status = tObj.optString("status", "done"),
                                durationMs = tObj.optLong("durationMs", 0L),
                                expanded = false
                            )
                        )
                    }
                    msgs.add(
                        ChatMessage(
                            id = mObj.optString("id").ifBlank { UUID.randomUUID().toString() },
                            role = role,
                            content = mObj.optString("content"),
                            thinking = mObj.optString("thinking"),
                            modelId = mObj.optString("modelId"),
                            nodeName = mObj.optString("nodeName"),
                            timestamp = mObj.optLong("timestamp", System.currentTimeMillis()),
                            isStreaming = false,
                            tokensPerSec = mObj.optDouble("tokensPerSec", 0.0),
                            tokenCount = mObj.optInt("tokenCount", 0),
                            elapsedMs = mObj.optLong("elapsedMs", 0L),
                            error = mObj.optString("error").ifBlank { null },
                            thinkingExpanded = false,
                            imageBase64 = mObj.optString("imageBase64").ifBlank { null },
                            imageMimeType = mObj.optString("imageMimeType", "image/jpeg"),
                            toolTraces = toolList,
                            compareEntries = compareList
                        )
                    )
                }
                val targetsArr = obj.optJSONArray("compareTargets") ?: JSONArray()
                val targets = mutableListOf<String>()
                for (t in 0 until targetsArr.length()) {
                    val v = targetsArr.optString(t)
                    if (v.isNotBlank()) targets.add(v)
                }
                sessions.add(
                    ChatSession(
                        id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                        title = obj.optString("title", "新对话"),
                        updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
                        selectedNodeId = obj.optString("selectedNodeId", ""),
                        selectedModelId = obj.optString("selectedModelId", ""),
                        compareMode = obj.optBoolean("compareMode", false),
                        compareTargets = targets,
                        messages = msgs
                    )
                )
            }
            sessions.sortedByDescending { it.updatedAt }.toMutableList()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun saveSessions(sessions: List<ChatSession>) {
        val arr = JSONArray()
        sessions.take(60).forEach { s ->
            val obj = JSONObject()
            obj.put("id", s.id)
            obj.put("title", s.title)
            obj.put("updatedAt", s.updatedAt)
            obj.put("selectedNodeId", s.selectedNodeId)
            obj.put("selectedModelId", s.selectedModelId)
            obj.put("compareMode", s.compareMode)
            val targetsArr = JSONArray()
            s.compareTargets.forEach { targetsArr.put(it) }
            obj.put("compareTargets", targetsArr)
            val msgsArr = JSONArray()
            s.messages.forEach { m ->
                val mObj = JSONObject()
                mObj.put("id", m.id)
                mObj.put("role", m.role.name)
                mObj.put("content", m.content)
                mObj.put("thinking", m.thinking)
                mObj.put("modelId", m.modelId)
                mObj.put("nodeName", m.nodeName)
                mObj.put("timestamp", m.timestamp)
                mObj.put("tokensPerSec", m.tokensPerSec)
                mObj.put("tokenCount", m.tokenCount)
                mObj.put("elapsedMs", m.elapsedMs)
                mObj.put("error", m.error ?: "")
                if (!m.imageBase64.isNullOrBlank()) {
                    mObj.put("imageBase64", m.imageBase64)
                    mObj.put("imageMimeType", m.imageMimeType)
                }
                val tArr = JSONArray()
                m.toolTraces.forEach { tr ->
                    val tObj = JSONObject()
                    tObj.put("id", tr.id)
                    tObj.put("serverName", tr.serverName)
                    tObj.put("toolName", tr.toolName)
                    tObj.put("argumentsJson", tr.argumentsJson)
                    tObj.put("resultText", tr.resultText.take(4000))
                    tObj.put("status", tr.status)
                    tObj.put("durationMs", tr.durationMs)
                    tArr.put(tObj)
                }
                mObj.put("toolTraces", tArr)
                val cArr = JSONArray()
                m.compareEntries.forEach { c ->
                    val cObj = JSONObject()
                    cObj.put("id", c.id)
                    cObj.put("nodeId", c.nodeId)
                    cObj.put("nodeName", c.nodeName)
                    cObj.put("modelId", c.modelId)
                    cObj.put("content", c.content)
                    cObj.put("thinking", c.thinking)
                    cObj.put("tokensPerSec", c.tokensPerSec)
                    cObj.put("tokenCount", c.tokenCount)
                    cObj.put("elapsedMs", c.elapsedMs)
                    cObj.put("error", c.error ?: "")
                    cObj.put("adopted", c.adopted)
                    cArr.put(cObj)
                }
                mObj.put("compareEntries", cArr)
                msgsArr.put(mObj)
            }
            obj.put("messages", msgsArr)
            arr.put(obj)
        }
        atomicWrite(sessionsFile, arr.toString())
    }

    fun exportSessionMarkdown(session: ChatSession): String {
        val sb = StringBuilder()
        sb.append("# ").append(session.title).append("\n\n")
        session.messages.forEach { m ->
            when (m.role) {
                MessageRole.USER -> {
                    sb.append("## 用户\n\n")
                    if (!m.imageBase64.isNullOrBlank()) sb.append("_[附带 1 张图片]_\n\n")
                    sb.append(m.content).append("\n\n")
                }
                MessageRole.ASSISTANT -> {
                    sb.append("## AI (`").append(m.modelId.ifBlank { "Local AI" }).append("`)\n\n")
                    if (m.toolTraces.isNotEmpty()) {
                        m.toolTraces.forEach { tr ->
                            sb.append("> **MCP 工具**: `").append(tr.toolName).append("` (").append(tr.status).append(")\n\n")
                        }
                    }
                    if (m.thinking.isNotBlank()) {
                        sb.append("<details><summary>深度思考</summary>\n\n")
                        sb.append(m.thinking).append("\n\n</details>\n\n")
                    }
                    sb.append(m.content).append("\n\n")
                }
                MessageRole.COMPARE -> {
                    sb.append("## 多模型并发 PK\n\n")
                    m.compareEntries.forEach { c ->
                        sb.append("### ").append(c.modelId).append("\n\n").append(c.content).append("\n\n")
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun atomicWrite(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }
}
