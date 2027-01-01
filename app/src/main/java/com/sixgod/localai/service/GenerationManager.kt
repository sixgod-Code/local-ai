package com.sixgod.localai.service

import android.content.Context
import com.sixgod.localai.data.AppSettings
import com.sixgod.localai.data.ChatMessage
import com.sixgod.localai.data.ChatSession
import com.sixgod.localai.data.CompareEntry
import com.sixgod.localai.data.McpServerConfig
import com.sixgod.localai.data.MessageRole
import com.sixgod.localai.data.ServerNode
import com.sixgod.localai.data.StorageRepository
import com.sixgod.localai.network.ApiMessage
import com.sixgod.localai.network.McpClient
import com.sixgod.localai.network.McpToolSpec
import com.sixgod.localai.network.OpenAiClient
import com.sixgod.localai.network.OpenWebUiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import okhttp3.Call
import java.util.Collections

/**
 * Process-scoped persistent generation coordinator.
 * Decouples LLM / Open WebUI / MCP streaming from Activity lifecycle so backgrounding
 * or swiping away MainActivity does NOT interrupt active generation, and automatically
 * resumes unfinished Open WebUI cloud generations after a cold restart.
 */
object GenerationManager {

    interface UiListener {
        fun onMessageUpdated(sessionId: String, msgIndex: Int, payloadOnly: Boolean)
        fun onGenerationStateChanged(generating: Boolean)
        fun onSessionsChanged()
        fun onNodeTokenUpdated(nodeId: String, newToken: String)
        suspend fun onToolApprovalRequested(spec: McpToolSpec, argsJson: String): Boolean
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val openAiClient = OpenAiClient()
    private val openWebUiClient = OpenWebUiClient()
    private val mcpClient = McpClient()

    private val activeCalls = Collections.synchronizedList(mutableListOf<Call>())
    private var activeJob: Job? = null
    private var currentGenId = 0L
    private var lastNotifUpdateMs = 0L
    private var lastDiskSaveMs = 0L

    @Volatile
    var isGenerating: Boolean = false
        private set

    @Volatile
    var activeSessionId: String? = null
        private set

    private var managedSessions: MutableList<ChatSession>? = null
    private var managedNodes: MutableList<ServerNode>? = null
    private var listener: UiListener? = null

    fun attachListener(
        l: UiListener,
        sessionsRef: MutableList<ChatSession>,
        nodesRef: MutableList<ServerNode>
    ) {
        listener = l
        if (!isGenerating || managedSessions == null) {
            managedSessions = sessionsRef
            managedNodes = nodesRef
        }
    }

    fun detachListener(l: UiListener) {
        if (listener === l) {
            listener = null
        }
    }

    /**
     * If a generation is currently running across Activity recreation, returns the live
     * in-memory sessions list so the newly created Activity immediately renders live streaming.
     */
    fun getLiveSessionsIfActive(): MutableList<ChatSession>? {
        return if (isGenerating) managedSessions else null
    }

    private fun maybeUpdateForegroundNotif(appCtx: Context, status: String) {
        val now = System.currentTimeMillis()
        if (now - lastNotifUpdateMs > 1500L) {
            lastNotifUpdateMs = now
            GenerationService.update(appCtx, status)
        }
    }

    private fun maybeCheckpointToDisk(repo: StorageRepository) {
        val now = System.currentTimeMillis()
        if (now - lastDiskSaveMs > 3000L) {
            lastDiskSaveMs = now
            managedSessions?.let { repo.saveSessions(it) }
        }
    }

    fun startSingle(
        context: Context,
        sessionsRef: MutableList<ChatSession>,
        nodesRef: MutableList<ServerNode>,
        mcpServers: List<McpServerConfig>,
        targetSession: ChatSession,
        node: ServerNode,
        modelId: String,
        history: List<ApiMessage>,
        settings: AppSettings
    ) {
        val appCtx = context.applicationContext
        val repo = StorageRepository(appCtx)
        managedSessions = sessionsRef
        managedNodes = nodesRef

        val genId = ++currentGenId
        val assistantMsg = ChatMessage(
            role = MessageRole.ASSISTANT,
            modelId = modelId,
            nodeName = node.name,
            isStreaming = true,
            statusText = "连接中…"
        )
        targetSession.messages.add(assistantMsg)
        val msgIndex = targetSession.messages.lastIndex
        repo.saveSessions(sessionsRef)

        isGenerating = true
        activeSessionId = targetSession.id
        listener?.onSessionsChanged()
        listener?.onGenerationStateChanged(true)
        GenerationService.start(appCtx, "$modelId · 连接中…")

        activeJob?.cancel()
        activeJob = scope.launch {
            if (node.isOpenWebUi) {
                openWebUiClient.streamChat(
                    node = node,
                    modelId = modelId,
                    session = targetSession,
                    history = history,
                    settings = settings,
                    onTokenRefreshed = { newToken ->
                        updateNodeToken(repo, node.id, newToken)
                    },
                    onRemoteChatLinked = { remoteId ->
                        targetSession.remoteChatId = remoteId
                        targetSession.remoteNodeId = node.id
                        repo.saveSessions(sessionsRef)
                    },
                    onRemoteMessageCreated = { remoteChatId, remoteMsgId ->
                        repo.savePendingRemoteJob(
                            StorageRepository.PendingRemoteJob(
                                localSessionId = targetSession.id,
                                localMessageId = assistantMsg.id,
                                nodeId = node.id,
                                modelId = modelId,
                                remoteChatId = remoteChatId,
                                remoteMessageId = remoteMsgId
                            )
                        )
                    },
                    onToolTraceUpdate = { trace ->
                        if (genId != currentGenId) return@streamChat
                        val existingIdx = assistantMsg.toolTraces.indexOfFirst { it.id == trace.id }
                        if (existingIdx >= 0) assistantMsg.toolTraces[existingIdx] = trace
                        else assistantMsg.toolTraces.add(trace)
                        listener?.onMessageUpdated(targetSession.id, msgIndex, false)
                    },
                    onCallCreated = { call -> activeCalls.add(call) },
                    onProgress = { progress ->
                        if (genId != currentGenId) return@streamChat
                        assistantMsg.content = progress.content
                        assistantMsg.thinking = progress.thinking
                        assistantMsg.statusText = progress.statusText
                        assistantMsg.tokensPerSec = progress.tokensPerSec
                        assistantMsg.tokenCount = progress.tokenCount
                        assistantMsg.elapsedMs = progress.elapsedMs
                        listener?.onMessageUpdated(targetSession.id, msgIndex, true)
                        maybeUpdateForegroundNotif(appCtx, "$modelId · ${progress.statusText}")
                        maybeCheckpointToDisk(repo)
                    },
                    onComplete = { progress ->
                        if (genId != currentGenId) return@streamChat
                        assistantMsg.content = progress.content
                        assistantMsg.thinking = progress.thinking
                        assistantMsg.statusText = progress.statusText
                        assistantMsg.tokensPerSec = progress.tokensPerSec
                        assistantMsg.tokenCount = progress.tokenCount
                        assistantMsg.elapsedMs = progress.elapsedMs
                        assistantMsg.isStreaming = false
                        repo.clearPendingRemoteJob()
                        finishGeneration(appCtx, repo, genId, targetSession, msgIndex, assistantMsg.content)
                    },
                    onError = { err ->
                        if (genId != currentGenId) return@streamChat
                        assistantMsg.error = err
                        assistantMsg.isStreaming = false
                        repo.clearPendingRemoteJob()
                        finishGeneration(appCtx, repo, genId, targetSession, msgIndex, "生成失败: $err")
                    }
                )
                return@launch
            }

            // Direct OpenAI /v1 + optional client-side MCP
            val activeTools = mutableListOf<McpToolSpec>()
            if (settings.enableMcpTools) {
                val enabledSrvs = mcpServers.filter { it.enabled }
                if (enabledSrvs.isNotEmpty()) {
                    assistantMsg.statusText = "加载 MCP 工具列表…"
                    listener?.onMessageUpdated(targetSession.id, msgIndex, true)
                    enabledSrvs.forEach { srv ->
                        val res = mcpClient.discoverTools(srv)
                        if (res.error == null) activeTools.addAll(res.tools)
                    }
                }
            }

            openAiClient.streamChat(
                node = node,
                modelId = modelId,
                history = history,
                settings = settings,
                mcpTools = activeTools,
                mcpClient = if (activeTools.isNotEmpty()) mcpClient else null,
                onToolApproval = { spec, args ->
                    listener?.onToolApprovalRequested(spec, args) ?: true
                },
                onToolTraceUpdate = { trace ->
                    if (genId != currentGenId) return@streamChat
                    val existingIdx = assistantMsg.toolTraces.indexOfFirst { it.id == trace.id }
                    if (existingIdx >= 0) assistantMsg.toolTraces[existingIdx] = trace
                    else assistantMsg.toolTraces.add(trace)
                    listener?.onMessageUpdated(targetSession.id, msgIndex, false)
                },
                onCallCreated = { call -> activeCalls.add(call) },
                onProgress = { progress ->
                    if (genId != currentGenId) return@streamChat
                    assistantMsg.content = progress.content
                    assistantMsg.thinking = progress.thinking
                    assistantMsg.statusText = progress.statusText
                    assistantMsg.tokensPerSec = progress.tokensPerSec
                    assistantMsg.tokenCount = progress.tokenCount
                    assistantMsg.elapsedMs = progress.elapsedMs
                    listener?.onMessageUpdated(targetSession.id, msgIndex, true)
                    maybeUpdateForegroundNotif(appCtx, "$modelId · ${progress.statusText}")
                    maybeCheckpointToDisk(repo)
                },
                onComplete = { progress ->
                    if (genId != currentGenId) return@streamChat
                    assistantMsg.content = progress.content
                    assistantMsg.thinking = progress.thinking
                    assistantMsg.statusText = progress.statusText
                    assistantMsg.tokensPerSec = progress.tokensPerSec
                    assistantMsg.tokenCount = progress.tokenCount
                    assistantMsg.elapsedMs = progress.elapsedMs
                    assistantMsg.isStreaming = false
                    finishGeneration(appCtx, repo, genId, targetSession, msgIndex, assistantMsg.content)
                },
                onError = { err ->
                    if (genId != currentGenId) return@streamChat
                    assistantMsg.error = err
                    assistantMsg.isStreaming = false
                    finishGeneration(appCtx, repo, genId, targetSession, msgIndex, "生成失败: $err")
                }
            )
        }
    }

    fun startCompare(
        context: Context,
        sessionsRef: MutableList<ChatSession>,
        nodesRef: MutableList<ServerNode>,
        targetSession: ChatSession,
        targets: List<Pair<ServerNode, String>>,
        history: List<ApiMessage>,
        settings: AppSettings
    ) {
        val appCtx = context.applicationContext
        val repo = StorageRepository(appCtx)
        managedSessions = sessionsRef
        managedNodes = nodesRef

        val genId = ++currentGenId
        val entries = targets.map { (node, modelId) ->
            CompareEntry(
                nodeId = node.id,
                nodeName = node.name,
                modelId = modelId,
                isStreaming = true,
                statusText = "并发请求中…"
            )
        }.toMutableList()

        val compareMsg = ChatMessage(
            role = MessageRole.COMPARE,
            isStreaming = true,
            compareEntries = entries
        )
        targetSession.messages.add(compareMsg)
        val msgIndex = targetSession.messages.lastIndex
        repo.saveSessions(sessionsRef)

        isGenerating = true
        activeSessionId = targetSession.id
        listener?.onSessionsChanged()
        listener?.onGenerationStateChanged(true)
        GenerationService.start(appCtx, "PK 并发对比 (${targets.size} 路)…")

        activeJob?.cancel()
        activeJob = scope.launch {
            val jobs = targets.mapIndexed { idx, (node, modelId) ->
                val entry = entries[idx]
                async {
                    openAiClient.streamChat(
                        node = node,
                        modelId = modelId,
                        history = history,
                        settings = settings,
                        onCallCreated = { call -> activeCalls.add(call) },
                        onProgress = { p ->
                            if (genId != currentGenId) return@streamChat
                            entry.content = p.content
                            entry.thinking = p.thinking
                            entry.statusText = p.statusText
                            entry.tokensPerSec = p.tokensPerSec
                            entry.tokenCount = p.tokenCount
                            entry.elapsedMs = p.elapsedMs
                            listener?.onMessageUpdated(targetSession.id, msgIndex, true)
                            maybeCheckpointToDisk(repo)
                        },
                        onComplete = { p ->
                            if (genId != currentGenId) return@streamChat
                            entry.content = p.content
                            entry.thinking = p.thinking
                            entry.statusText = p.statusText
                            entry.tokensPerSec = p.tokensPerSec
                            entry.tokenCount = p.tokenCount
                            entry.elapsedMs = p.elapsedMs
                            entry.isStreaming = false
                            listener?.onMessageUpdated(targetSession.id, msgIndex, false)
                        },
                        onError = { err ->
                            if (genId != currentGenId) return@streamChat
                            entry.error = err
                            entry.isStreaming = false
                            listener?.onMessageUpdated(targetSession.id, msgIndex, false)
                        }
                    )
                }
            }
            jobs.awaitAll()
            if (genId == currentGenId) {
                compareMsg.isStreaming = false
                finishGeneration(appCtx, repo, genId, targetSession, msgIndex, "PK 并发对比已完成")
            }
        }
    }

    /**
     * Cold-start recovery: if Android/ColorOS hard-killed the process while an Open WebUI
     * server-side generation was running, seamlessly resume polling the remote chat and
     * hydrate the finished (or still-streaming) reply into the exact local message bubble.
     */
    fun resumePendingOpenWebUiIfAny(
        context: Context,
        sessionsRef: MutableList<ChatSession>,
        nodesRef: MutableList<ServerNode>
    ): Boolean {
        if (isGenerating) return false
        val appCtx = context.applicationContext
        val repo = StorageRepository(appCtx)
        val pending = repo.loadPendingRemoteJob() ?: return false

        val node = nodesRef.firstOrNull { it.id == pending.nodeId && it.isOpenWebUi }
            ?: run {
                repo.clearPendingRemoteJob()
                return false
            }
        val targetSession = sessionsRef.firstOrNull { it.id == pending.localSessionId }
            ?: sessionsRef.firstOrNull { it.remoteChatId == pending.remoteChatId }
            ?: run {
                repo.clearPendingRemoteJob()
                return false
            }

        var msgIndex = targetSession.messages.indexOfFirst { it.id == pending.localMessageId }
        val assistantMsg = if (msgIndex >= 0) {
            targetSession.messages[msgIndex].apply {
                isStreaming = true
                error = null
                statusText = "正在续接云端后台任务…"
            }
        } else {
            ChatMessage(
                role = MessageRole.ASSISTANT,
                modelId = pending.modelId,
                nodeName = node.name,
                isStreaming = true,
                statusText = "正在续接云端后台任务…"
            ).also {
                targetSession.messages.add(it)
                msgIndex = targetSession.messages.lastIndex
            }
        }

        managedSessions = sessionsRef
        managedNodes = nodesRef
        val genId = ++currentGenId
        isGenerating = true
        activeSessionId = targetSession.id
        listener?.onSessionsChanged()
        listener?.onGenerationStateChanged(true)
        GenerationService.start(appCtx, "${pending.modelId} · 续接云端回复…")

        activeJob?.cancel()
        activeJob = scope.launch {
            openWebUiClient.pollExistingRemoteMessage(
                node = node,
                remoteChatId = pending.remoteChatId,
                assistantMsgId = pending.remoteMessageId,
                onTokenRefreshed = { newToken -> updateNodeToken(repo, node.id, newToken) },
                onToolTraceUpdate = { trace ->
                    if (genId != currentGenId) return@pollExistingRemoteMessage
                    val existingIdx = assistantMsg.toolTraces.indexOfFirst { it.id == trace.id }
                    if (existingIdx >= 0) assistantMsg.toolTraces[existingIdx] = trace
                    else assistantMsg.toolTraces.add(trace)
                    listener?.onMessageUpdated(targetSession.id, msgIndex, false)
                },
                onCallCreated = { call -> activeCalls.add(call) },
                onProgress = { progress ->
                    if (genId != currentGenId) return@pollExistingRemoteMessage
                    assistantMsg.content = progress.content
                    assistantMsg.thinking = progress.thinking
                    assistantMsg.statusText = progress.statusText
                    assistantMsg.tokensPerSec = progress.tokensPerSec
                    assistantMsg.tokenCount = progress.tokenCount
                    assistantMsg.elapsedMs = progress.elapsedMs
                    listener?.onMessageUpdated(targetSession.id, msgIndex, true)
                    maybeUpdateForegroundNotif(appCtx, "${pending.modelId} · ${progress.statusText}")
                    maybeCheckpointToDisk(repo)
                },
                onComplete = { progress ->
                    if (genId != currentGenId) return@pollExistingRemoteMessage
                    assistantMsg.content = progress.content
                    assistantMsg.thinking = progress.thinking
                    assistantMsg.statusText = progress.statusText
                    assistantMsg.tokensPerSec = progress.tokensPerSec
                    assistantMsg.tokenCount = progress.tokenCount
                    assistantMsg.elapsedMs = progress.elapsedMs
                    assistantMsg.isStreaming = false
                    repo.clearPendingRemoteJob()
                    finishGeneration(appCtx, repo, genId, targetSession, msgIndex, assistantMsg.content)
                },
                onError = { err ->
                    if (genId != currentGenId) return@pollExistingRemoteMessage
                    assistantMsg.error = err
                    assistantMsg.isStreaming = false
                    repo.clearPendingRemoteJob()
                    finishGeneration(appCtx, repo, genId, targetSession, msgIndex, "续接失败: $err")
                }
            )
        }
        return true
    }

    fun cancelActive(context: Context) {
        val appCtx = context.applicationContext
        val repo = StorageRepository(appCtx)
        currentGenId++
        val snapshot = synchronized(activeCalls) { activeCalls.toList() }
        snapshot.forEach { runCatching { it.cancel() } }
        activeCalls.clear()
        activeJob?.cancel()
        activeJob = null
        isGenerating = false
        activeSessionId = null
        repo.clearPendingRemoteJob()
        GenerationService.stop(appCtx)
        managedSessions?.forEach { s ->
            s.messages.forEach { m ->
                m.isStreaming = false
                m.compareEntries.forEach { it.isStreaming = false }
            }
        }
        managedSessions?.let { repo.saveSessions(it) }
        listener?.onSessionsChanged()
        listener?.onGenerationStateChanged(false)
    }

    private fun updateNodeToken(repo: StorageRepository, nodeId: String, newToken: String) {
        val list = managedNodes ?: return
        val idx = list.indexOfFirst { it.id == nodeId }
        if (idx >= 0) {
            list[idx] = list[idx].copy(apiKey = newToken)
            repo.saveNodes(list)
            listener?.onNodeTokenUpdated(nodeId, newToken)
        }
    }

    private fun finishGeneration(
        appCtx: Context,
        repo: StorageRepository,
        genId: Long,
        targetSession: ChatSession,
        msgIndex: Int,
        previewText: String
    ) {
        if (genId != currentGenId) return
        isGenerating = false
        activeSessionId = null
        activeCalls.clear()
        GenerationService.stop(appCtx)
        targetSession.updatedAt = System.currentTimeMillis()
        managedSessions?.let { repo.saveSessions(it) }
        if (listener != null) {
            listener?.onMessageUpdated(targetSession.id, msgIndex, false)
            listener?.onSessionsChanged()
            listener?.onGenerationStateChanged(false)
        } else {
            // Activity is closed/backgrounded — notify user that the reply is ready
            GenerationService.notifyCompleted(
                appCtx,
                "Local AI 回复已完成 · ${targetSession.title}",
                previewText.ifBlank { "点击查看完整回复" }
            )
        }
    }
}
