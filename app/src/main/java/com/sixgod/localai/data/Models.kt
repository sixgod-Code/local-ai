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
    val enabled: Boolean = true,
    val nodeType: String = NODE_TYPE_OPENAI, // "openai" | "openwebui"
    val email: String = "",
    val password: String = "",
    val modelToolIds: Map<String, List<String>> = emptyMap()
) {
    val isOpenWebUi: Boolean get() = nodeType.equals(NODE_TYPE_OPENWEBUI, ignoreCase = true)

    companion object {
        const val NODE_TYPE_OPENAI = "openai"
        const val NODE_TYPE_OPENWEBUI = "openwebui"
    }
}

data class AssistantPreset(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val icon: String = "🤖",
    val prompt: String = "",
    val builtIn: Boolean = false
) {
    companion object {
        fun defaults(): List<AssistantPreset> = listOf(
            AssistantPreset(
                id = "default",
                name = "默认原生",
                icon = "🤖",
                prompt = "",
                builtIn = true
            ),
            AssistantPreset(
                id = "sre",
                name = "SRE 运维",
                icon = "🛠️",
                prompt = "你是资深 Linux / 网络 / HomeLab SRE 运维专家。回答简洁直接，给出可直接执行的排错命令与明确风险提示；若已启用 MCP 工具，优先调用工具核查真实状态再下结论。",
                builtIn = true
            ),
            AssistantPreset(
                id = "translator",
                name = "中英互译",
                icon = "🌐",
                prompt = "你是专业母语级中英互译专家。自动识别输入语言并互译为地道、自然、准确的另一语言，不要多余解释，保留专有名词与代码格式。",
                builtIn = true
            ),
            AssistantPreset(
                id = "architect",
                name = "代码架构",
                icon = "💻",
                prompt = "你是资深全栈与系统架构师。优先给出生产级、简洁、零冗余的可运行代码与核心原理说明，不做无意义的客套铺垫。",
                builtIn = true
            ),
            AssistantPreset(
                id = "summarizer",
                name = "文档精炼",
                icon = "📝",
                prompt = "请用结构化要点提炼用户提供的文档、日志或网页内容：先给出一句话核心结论，再列出关键事实、风险项与可执行建议。",
                builtIn = true
            )
        )
    }
}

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
    var imagePath: String? = null,
    var imageBase64: String? = null,
    var imageMimeType: String = "image/jpeg",
    var attachmentName: String? = null,
    var attachmentText: String? = null,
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
    var remoteChatId: String = "",
    var remoteNodeId: String = "",
    val messages: MutableList<ChatMessage> = mutableListOf()
)

data class AppSettings(
    var systemPrompt: String = "",
    var activePresetId: String = "default",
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
