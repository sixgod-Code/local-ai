package com.sixgod.localai.data

import java.util.UUID

data class ServerNode(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val baseUrl: String,
    val apiKey: String = "",
    val note: String = "",
    val models: List<String> = emptyList(),
    val lastLatencyMs: Long = -1L,
    val enabled: Boolean = true
)

data class McpServerConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val url: String,
    val bearerToken: String = "",
    val enabled: Boolean = true,
    val requireApproval: Boolean = true,
    val cachedTools: List<String> = emptyList()
)

data class ToolCallTrace(
    val id: String = UUID.randomUUID().toString(),
    val serverName: String = "",
    val toolName: String,
    val argumentsJson: String = "{}",
    var resultText: String = "",
    var status: String = "running", // running | done | denied | error
    var durationMs: Long = 0L,
    var expanded: Boolean = false
)

data class ModelRef(
    val nodeId: String,
    val nodeName: String,
    val modelId: String
) {
    val compositeKey: String get() = "$nodeId::$modelId"

    val shortName: String
        get() = modelId.substringAfterLast('/')

    val schoolTag: String
        get() = when {
            modelId.startsWith("huihui/", ignoreCase = true) -> "huihui"
            modelId.startsWith("hauhau/", ignoreCase = true) -> "hauhau"
            modelId.startsWith("heretic/", ignoreCase = true) -> "heretic"
            modelId.contains("/") -> modelId.substringBefore("/")
            else -> ""
        }
}

enum class MessageRole {
    USER,
    ASSISTANT,
    COMPARE
}

data class CompareEntry(
    val id: String = UUID.randomUUID().toString(),
    val nodeId: String,
    val nodeName: String,
    val modelId: String,
    var content: String = "",
    var thinking: String = "",
    var isStreaming: Boolean = false,
    var statusText: String = "",
    var tokensPerSec: Double = 0.0,
    var tokenCount: Int = 0,
    var elapsedMs: Long = 0L,
    var error: String? = null,
    var thinkingExpanded: Boolean = false,
    var adopted: Boolean = false
)

data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val role: MessageRole,
    var content: String = "",
    var thinking: String = "",
    val modelId: String = "",
    val nodeName: String = "",
    val timestamp: Long = System.currentTimeMillis(),
    var isStreaming: Boolean = false,
    var statusText: String = "",
    var tokensPerSec: Double = 0.0,
    var tokenCount: Int = 0,
    var elapsedMs: Long = 0L,
    var error: String? = null,
    var thinkingExpanded: Boolean = false,
    var imageBase64: String? = null,
    var imageMimeType: String = "image/jpeg",
    val toolTraces: MutableList<ToolCallTrace> = mutableListOf(),
    val compareEntries: MutableList<CompareEntry> = mutableListOf()
)

data class ChatSession(
    val id: String = UUID.randomUUID().toString(),
    var title: String = "新对话",
    var updatedAt: Long = System.currentTimeMillis(),
    var selectedNodeId: String = "",
    var selectedModelId: String = "",
    var compareMode: Boolean = false,
    var compareTargets: MutableList<String> = mutableListOf(),
    val messages: MutableList<ChatMessage> = mutableListOf()
)

data class AppSettings(
    var systemPrompt: String = "",
    var temperature: Double = 0.7,
    var maxTokens: Int = 4096,
    var contextTurns: Int = 12,
    var enableThinking: Boolean = true,
    var enableMcpTools: Boolean = false,
    var lastNodeId: String = "",
    var lastModelId: String = "",
    var voiceSpeaker: String = "zf_001",
    var voiceSpeed: Double = 1.05,
    var voiceAutoMode: Boolean = true,
    var voiceSpokenPrompt: Boolean = true,
    var voiceThinkInCall: Boolean = false,
    var voiceVolumeBoost: Int = 175
)
