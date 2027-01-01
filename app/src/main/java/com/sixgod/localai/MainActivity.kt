package com.sixgod.localai

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sixgod.localai.core.RustCore
import com.sixgod.localai.data.AppSettings
import com.sixgod.localai.data.AssistantPreset
import com.sixgod.localai.data.ChatMessage
import com.sixgod.localai.data.ChatSession
import com.sixgod.localai.data.CompareEntry
import com.sixgod.localai.data.McpServerConfig
import com.sixgod.localai.data.MessageRole
import com.sixgod.localai.data.ModelRef
import com.sixgod.localai.data.ServerNode
import com.sixgod.localai.data.StorageRepository
import com.sixgod.localai.network.ApiMessage
import com.sixgod.localai.network.McpClient
import com.sixgod.localai.network.McpToolSpec
import com.sixgod.localai.network.OpenAiClient
import com.sixgod.localai.network.OpenWebUiClient
import com.sixgod.localai.service.GenerationManager
import com.sixgod.localai.service.GenerationService
import com.sixgod.localai.ui.ChatAdapter
import com.sixgod.localai.ui.GuideSheet
import com.sixgod.localai.ui.ModelPickerSheet
import com.sixgod.localai.ui.NodeSettingsDialog
import com.sixgod.localai.ui.SessionAdapter
import com.sixgod.localai.voice.VoiceCallActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var repo: StorageRepository
    private val client = OpenAiClient()
    private val openWebUiClient = OpenWebUiClient()
    private val mcpClient = McpClient()

    private val nodes = mutableListOf<ServerNode>()
    private val mcpServers = mutableListOf<McpServerConfig>()
    private val presets = mutableListOf<AssistantPreset>()
    private val sessions = mutableListOf<ChatSession>()
    private lateinit var settings: AppSettings
    private lateinit var currentSession: ChatSession

    private lateinit var drawerLayout: DrawerLayout
    private lateinit var rvMessages: RecyclerView
    private lateinit var rvSessions: RecyclerView
    private lateinit var emptyState: View
    private lateinit var tvCurrentModel: TextView
    private lateinit var tvCurrentNode: TextView
    private lateinit var tvDrawerStats: TextView
    private lateinit var tvWelcomeEngine: TextView
    private lateinit var tvWelcomeSummary: TextView
    private lateinit var btnCompareToggle: TextView
    private lateinit var btnThinkToggle: TextView
    private lateinit var btnMcpToggle: TextView
    private lateinit var btnAssistantPreset: TextView
    private lateinit var btnDrawerCloudSync: MaterialButton
    private lateinit var tvModeBanner: TextView
    private lateinit var etInput: EditText
    private lateinit var etSearchSessions: EditText
    private lateinit var btnSend: ImageButton

    private lateinit var chatAdapter: ChatAdapter
    private lateinit var sessionAdapter: SessionAdapter
    private lateinit var layoutManager: LinearLayoutManager

    private var searchQuery: String = ""

    private val isGenerating: Boolean
        get() = GenerationManager.isGenerating

    private val generationListener = object : GenerationManager.UiListener {
        override fun onMessageUpdated(sessionId: String, msgIndex: Int, payloadOnly: Boolean) {
            if (isFinishing || isDestroyed) return
            if (currentSession.id == sessionId && msgIndex in currentSession.messages.indices) {
                if (payloadOnly) {
                    chatAdapter.notifyItemChanged(msgIndex, ChatAdapter.PAYLOAD_STREAM)
                } else {
                    chatAdapter.notifyItemChanged(msgIndex)
                }
                scrollToBottom(force = false)
            }
        }

        override fun onGenerationStateChanged(generating: Boolean) {
            if (isFinishing || isDestroyed) return
            refreshHeaderAndBanner()
        }

        override fun onSessionsChanged() {
            if (isFinishing || isDestroyed) return
            attachChatAdapter()
            refreshAllUi()
            if (currentSession.messages.isNotEmpty()) {
                scrollToBottom(force = false)
            }
        }

        override fun onNodeTokenUpdated(nodeId: String, newToken: String) {
            val idx = nodes.indexOfFirst { it.id == nodeId }
            if (idx >= 0) nodes[idx] = nodes[idx].copy(apiKey = newToken)
        }

        override suspend fun onToolApprovalRequested(spec: McpToolSpec, argsJson: String): Boolean {
            return if (isFinishing || isDestroyed) true else askToolApproval(spec, argsJson)
        }
    }

    private val notificationCancelReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == GenerationService.ACTION_USER_CANCEL) {
                cancelActiveGeneration()
            }
        }
    }

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional: foreground service still runs cleanly */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        repo = StorageRepository(this)
        nodes.addAll(repo.loadNodes())
        mcpServers.addAll(repo.loadMcpServers())
        presets.addAll(repo.loadPresets())
        settings = repo.loadSettings()

        val liveSessions = GenerationManager.getLiveSessionsIfActive()
        if (liveSessions != null && liveSessions.isNotEmpty()) {
            sessions.addAll(liveSessions)
            val activeSid = GenerationManager.activeSessionId
            currentSession = sessions.firstOrNull { it.id == activeSid } ?: sessions.first()
        } else {
            sessions.addAll(repo.loadSessions())
            if (sessions.isEmpty()) {
                currentSession = createFreshSession()
                sessions.add(0, currentSession)
            } else {
                currentSession = sessions.first()
            }
        }
        ensureValidModelSelection()

        bindViews()
        applySafeSystemInsets()
        setupListeners()
        registerCancelReceiver()
        GenerationManager.attachListener(generationListener, sessions, nodes)
        refreshAllUi()

        if (nodes.any { it.enabled && it.models.isEmpty() }) {
            syncAllNodesSilently()
        }

        // If the OS killed the app while an Open WebUI server task was running, seamlessly resume polling it
        if (!isGenerating) {
            val resumed = GenerationManager.resumePendingOpenWebUiIfAny(this, sessions, nodes)
            if (resumed) {
                val activeSid = GenerationManager.activeSessionId
                sessions.firstOrNull { it.id == activeSid }?.let {
                    currentSession = it
                    attachChatAdapter()
                    refreshAllUi()
                    if (currentSession.messages.isNotEmpty()) {
                        rvMessages.scrollToPosition(currentSession.messages.lastIndex)
                    }
                }
                Toast.makeText(this, "已自动续接上次云端后台生成任务", Toast.LENGTH_SHORT).show()
            }
        }

        handleShareIntent(intent)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (drawerLayout.isDrawerOpen(GravityCompat.START)) {
                    drawerLayout.closeDrawer(GravityCompat.START)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        GenerationManager.attachListener(generationListener, sessions, nodes)
        val activeId = currentSession.id
        settings = repo.loadSettings()
        if (!isGenerating) {
            val freshSessions = repo.loadSessions()
            if (freshSessions.isNotEmpty()) {
                sessions.clear()
                sessions.addAll(freshSessions)
                currentSession = sessions.firstOrNull { it.id == activeId } ?: sessions.first()
                ensureValidModelSelection()
                attachChatAdapter()
                refreshAllUi()
                if (currentSession.messages.isNotEmpty()) {
                    rvMessages.scrollToPosition(currentSession.messages.lastIndex)
                }
            }
        } else {
            // Re-sync live streaming UI immediately on returning to foreground
            chatAdapter.notifyDataSetChanged()
            refreshHeaderAndBanner()
            if (currentSession.messages.isNotEmpty()) {
                scrollToBottom(force = false)
            }
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(notificationCancelReceiver) }
        // IMPORTANT: Only detach UI listener! Do NOT cancel active generation or stop GenerationService,
        // so closing/swiping the app lets the background service finish and save the reply seamlessly.
        GenerationManager.detachListener(generationListener)
        scope.cancel()
        super.onDestroy()
    }

    private fun registerCancelReceiver() {
        val filter = IntentFilter(GenerationService.ACTION_USER_CANCEL)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(notificationCancelReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(notificationCancelReceiver, filter)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null || intent.action != Intent.ACTION_SEND) return
        val mime = intent.type.orEmpty().lowercase()
        if (mime.startsWith("text/")) {
            startNewSession()
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty().trim()
            val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty().trim()
            val combined = listOf(subject, sharedText).filter { it.isNotBlank() }.joinToString("\n")
            if (combined.isNotBlank()) {
                etInput.setText("请帮我分析/总结以下内容：\n\n$combined")
                etInput.setSelection(etInput.text.length)
                Toast.makeText(this, "已接收系统分享文本，点击发送即可提问", Toast.LENGTH_SHORT).show()
            }
        }
        intent.action = Intent.ACTION_MAIN
    }

    private fun applySafeSystemInsets() {
        val mainRoot: View = findViewById(R.id.mainRoot)
        val drawerContent: View = findViewById(R.id.drawerContent)
        val drawerPadTop = drawerContent.paddingTop
        val drawerPadBottom = drawerContent.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(mainRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(drawerContent) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(v.paddingLeft, drawerPadTop + bars.top, v.paddingRight, drawerPadBottom + bars.bottom)
            insets
        }
    }

    private fun attachChatAdapter() {
        chatAdapter = ChatAdapter(
            messages = currentSession.messages,
            onCopyText = { text -> copyToClipboard(text) },
            onEditResend = { msg -> showEditAndResendDialog(msg) },
            onDeleteMessage = { msg -> deleteSingleMessage(msg) },
            onRegenerate = { msg -> regenerateFrom(msg) },
            onAdoptCompareEntry = { msg, entry -> adoptCompareEntry(msg, entry) }
        )
        rvMessages.adapter = chatAdapter
    }

    private fun bindViews() {
        drawerLayout = findViewById(R.id.drawerLayout)
        rvMessages = findViewById(R.id.rvMessages)
        rvSessions = findViewById(R.id.rvSessions)
        emptyState = findViewById(R.id.emptyState)
        tvCurrentModel = findViewById(R.id.tvCurrentModel)
        tvCurrentNode = findViewById(R.id.tvCurrentNode)
        tvDrawerStats = findViewById(R.id.tvDrawerStats)
        tvWelcomeEngine = findViewById(R.id.tvWelcomeEngine)
        tvWelcomeSummary = findViewById(R.id.tvWelcomeSummary)
        btnCompareToggle = findViewById(R.id.btnCompareToggle)
        btnThinkToggle = findViewById(R.id.btnThinkToggle)
        btnMcpToggle = findViewById(R.id.btnMcpToggle)
        btnAssistantPreset = findViewById(R.id.btnAssistantPreset)
        btnDrawerCloudSync = findViewById(R.id.btnDrawerCloudSync)
        tvModeBanner = findViewById(R.id.tvModeBanner)
        etInput = findViewById(R.id.etInput)
        etSearchSessions = findViewById(R.id.etSearchSessions)
        btnSend = findViewById(R.id.btnSend)

        tvWelcomeEngine.text = if (RustCore.isNativeLoaded) {
            "🦀 ${RustCore.engineVersion()} · 对话 / 语音 / Root MCP / PK"
        } else {
            "⚡ Local AI v3.0 · 对话 / 语音 / Root MCP / PK"
        }

        layoutManager = LinearLayoutManager(this).apply { stackFromEnd = false }
        rvMessages.layoutManager = layoutManager
        (rvMessages.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false

        attachChatAdapter()

        rvSessions.layoutManager = LinearLayoutManager(this)
        sessionAdapter = SessionAdapter(
            sessions = filteredSessions(),
            currentSessionId = currentSession.id,
            onSelect = { session ->
                switchSession(session)
                drawerLayout.closeDrawer(GravityCompat.START)
            },
            onRename = { session -> showRenameSessionDialog(session) },
            onDelete = { session -> confirmDeleteSession(session) }
        )
        rvSessions.adapter = sessionAdapter
    }

    private fun setupListeners() {
        findViewById<ImageButton>(R.id.btnMenu).setOnClickListener {
            drawerLayout.openDrawer(GravityCompat.START)
        }
        findViewById<View>(R.id.btnModelPicker).setOnClickListener { openModelPicker() }

        btnCompareToggle.setOnClickListener {
            if (isGenerating) {
                Toast.makeText(this, "请先停止当前生成", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            currentSession.compareMode = !currentSession.compareMode
            if (currentSession.compareMode && currentSession.compareTargets.size < 2) {
                prefillDefaultCompareTargets()
            }
            repo.saveSessions(sessions)
            refreshHeaderAndBanner()
            if (currentSession.compareMode) openModelPicker()
        }

        findViewById<ImageButton>(R.id.btnNewChat).setOnClickListener { startNewSession() }
        findViewById<MaterialButton>(R.id.btnDrawerNewChat).setOnClickListener {
            startNewSession()
            drawerLayout.closeDrawer(GravityCompat.START)
        }
        btnDrawerCloudSync.setOnClickListener { syncCloudSessions() }
        findViewById<ImageButton>(R.id.btnSettings).setOnClickListener { openSettings() }
        findViewById<MaterialButton>(R.id.btnDrawerGuide).setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            openGuide()
        }
        findViewById<MaterialButton>(R.id.btnDrawerExport).setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            exportCurrentSession()
        }
        findViewById<MaterialButton>(R.id.btnDrawerSettings).setOnClickListener {
            drawerLayout.closeDrawer(GravityCompat.START)
            openSettings()
        }
        findViewById<MaterialButton>(R.id.btnDrawerRefresh).setOnClickListener {
            Toast.makeText(this, "正在同步全部在线节点模型…", Toast.LENGTH_SHORT).show()
            syncAllNodesSilently(showToast = true)
        }

        etSearchSessions.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString().orEmpty()
                sessionAdapter.update(filteredSessions(), currentSession.id)
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnThinkToggle.setOnClickListener {
            settings.enableThinking = !settings.enableThinking
            repo.saveSettings(settings)
            refreshHeaderAndBanner()
        }

        btnMcpToggle.setOnClickListener {
            val activeNode = nodes.firstOrNull { it.id == currentSession.selectedNodeId }
            if (activeNode?.isOpenWebUi == true) {
                val tCount = activeNode.modelToolIds[currentSession.selectedModelId]?.size ?: 0
                Toast.makeText(
                    this,
                    if (tCount > 0) "当前 Open WebUI 节点已由服务端自动托管 $tCount 组内网 MCP 工具"
                    else "当前 Open WebUI 模型未绑定服务端 MCP 工具",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            if (mcpServers.none { it.enabled }) {
                Toast.makeText(this, "请先在设置里添加一个 MCP 服务器，或改用 Open WebUI 模式节点", Toast.LENGTH_SHORT).show()
                openSettings()
                return@setOnClickListener
            }
            settings.enableMcpTools = !settings.enableMcpTools
            repo.saveSettings(settings)
            refreshHeaderAndBanner()
        }

        btnAssistantPreset.setOnClickListener { openAssistantPresetPicker() }

        findViewById<ImageButton>(R.id.btnVoiceCall).setOnClickListener { openVoiceCall() }
        findViewById<TextView>(R.id.btnWelcomeVoice).setOnClickListener { openVoiceCall() }

        btnSend.setOnClickListener {
            if (isGenerating) cancelActiveGeneration() else sendCurrentInput()
        }

        etInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND && !isGenerating) {
                sendCurrentInput()
                true
            } else false
        }

        findViewById<TextView>(R.id.quickPrompt1).setOnClickListener {
            etInput.setText("用 3 句话介绍一下你自己和当前回复速度。")
            sendCurrentInput()
        }
        findViewById<TextView>(R.id.quickPrompt2).setOnClickListener {
            etInput.setText("给我一份排查 Linux 服务器丢包与高延迟的实战命令清单，简洁实用。")
            sendCurrentInput()
        }
        findViewById<TextView>(R.id.quickPrompt3).setOnClickListener {
            currentSession.compareMode = true
            prefillDefaultCompareTargets()
            refreshHeaderAndBanner()
            openModelPicker()
        }
        findViewById<TextView>(R.id.btnWelcomeGuide).setOnClickListener { openGuide() }
    }

    // ── Assistant Role Presets ──

    private fun activePreset(): AssistantPreset {
        return presets.firstOrNull { it.id == settings.activePresetId } ?: presets.first()
    }

    private fun openAssistantPresetPicker() {
        val labels = presets.map { "${it.icon} ${it.name}" } + "+ 新建自定义角色"
        MaterialAlertDialogBuilder(this)
            .setTitle("切换助手角色")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == presets.size) {
                    showCreatePresetDialog()
                } else {
                    val chosen = presets[which]
                    settings.activePresetId = chosen.id
                    settings.systemPrompt = chosen.prompt
                    repo.saveSettings(settings)
                    refreshHeaderAndBanner()
                    Toast.makeText(this, "已切换：${chosen.icon} ${chosen.name}", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun showCreatePresetDialog() {
        val dp = resources.displayMetrics.density
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (4 * dp).toInt())
        }
        val etName = EditText(this).apply {
            hint = "角色名称（如：英语口语私教）"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
        }
        val etPrompt = EditText(this).apply {
            hint = "系统提示词（定义语气、专业领域与输出格式）"
            minLines = 3
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
        }
        layout.addView(etName)
        layout.addView(etPrompt)

        MaterialAlertDialogBuilder(this)
            .setTitle("新建助手角色")
            .setView(layout)
            .setPositiveButton("保存并启用") { _, _ ->
                val name = etName.text.toString().trim()
                val prompt = etPrompt.text.toString().trim()
                if (name.isBlank() || prompt.isBlank()) {
                    Toast.makeText(this, "名称和提示词不能为空", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val created = AssistantPreset(name = name, icon = "✨", prompt = prompt, builtIn = false)
                presets.add(created)
                repo.saveCustomPresets(presets)
                settings.activePresetId = created.id
                settings.systemPrompt = created.prompt
                repo.saveSettings(settings)
                refreshHeaderAndBanner()
                Toast.makeText(this, "已启用自定义角色：${created.name}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ── Message Actions: Edit & Resend / Delete Single ──

    private fun showEditAndResendDialog(msg: ChatMessage) {
        if (isGenerating) {
            Toast.makeText(this, "请先停止当前生成", Toast.LENGTH_SHORT).show()
            return
        }
        val idx = currentSession.messages.indexOfFirst { it.id == msg.id }
        if (idx < 0) return
        val input = EditText(this).apply {
            setText(msg.content)
            setTextColor(Color.WHITE)
            minLines = 2
            setSelection(text.length)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("编辑并重新发送")
            .setView(input)
            .setPositiveButton("重发") { _, _ ->
                val newText = input.text.toString().trim()
                if (newText.isBlank()) return@setPositiveButton
                msg.content = newText
                // Truncate everything after this edited user message
                while (currentSession.messages.size > idx + 1) {
                    val removed = currentSession.messages.removeAt(currentSession.messages.lastIndex)
                    repo.deleteImageFile(removed.imagePath)
                }
                if (idx == 0) currentSession.title = newText.replace('\n', ' ').take(22)
                chatAdapter.notifyDataSetChanged()
                repo.saveSessions(sessions)
                triggerActiveModelGeneration()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun deleteSingleMessage(msg: ChatMessage) {
        if (isGenerating) {
            Toast.makeText(this, "请先停止当前生成", Toast.LENGTH_SHORT).show()
            return
        }
        val idx = currentSession.messages.indexOfFirst { it.id == msg.id }
        if (idx < 0) return
        val removed = currentSession.messages.removeAt(idx)
        repo.deleteImageFile(removed.imagePath)
        chatAdapter.notifyItemRemoved(idx)
        repo.saveSessions(sessions)
        refreshAllUi()
    }

    // ── Cloud Sync (Open WebUI) ──

    private fun syncCloudSessions() {
        val owuiNodes = nodes.filter { it.enabled && it.isOpenWebUi }
        if (owuiNodes.isEmpty()) {
            Toast.makeText(this, "未配置 Open WebUI 模式节点", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "正在拉取 Open WebUI 云端历史…", Toast.LENGTH_SHORT).show()
        scope.launch {
            var addedCount = 0
            var updatedCount = 0
            var prunedCount = 0
            var lastErr: String? = null
            for (node in owuiNodes) {
                val (remoteList, err) = openWebUiClient.pullRecentSessions(
                    node = node,
                    limit = 20,
                    onTokenRefreshed = { newToken ->
                        val idx = nodes.indexOfFirst { it.id == node.id }
                        if (idx >= 0) {
                            nodes[idx] = nodes[idx].copy(apiKey = newToken)
                            repo.saveNodes(nodes)
                        }
                    }
                )
                if (err != null) {
                    lastErr = err
                    continue
                }
                val liveRemoteIds = remoteList.map { it.remoteChatId }.toSet()
                val stale = sessions.filter {
                    it.remoteNodeId == node.id && it.remoteChatId.isNotBlank() && it.remoteChatId !in liveRemoteIds
                }
                stale.forEach { s ->
                    repo.cleanupSessionAttachments(s)
                    if (s.id == currentSession.id) {
                        currentSession.remoteChatId = ""
                        currentSession.remoteNodeId = ""
                    } else {
                        sessions.removeAll { it.id == s.id }
                        prunedCount++
                    }
                }
                for (remote in remoteList) {
                    val existingIdx = sessions.indexOfFirst {
                        it.remoteChatId.isNotBlank() && it.remoteChatId == remote.remoteChatId
                    }
                    if (existingIdx >= 0) {
                        if (remote.messages.size >= sessions[existingIdx].messages.size) {
                            sessions[existingIdx] = remote.copy(id = sessions[existingIdx].id)
                            updatedCount++
                        }
                    } else {
                        sessions.add(remote)
                        addedCount++
                    }
                }
            }
            sessions.sortByDescending { it.updatedAt }
            repo.saveSessions(sessions)
            refreshAllUi()
            val msg = when {
                addedCount + updatedCount + prunedCount > 0 -> "云端同步完成：新增 $addedCount、更新 $updatedCount、清理 $prunedCount"
                lastErr != null -> "云端同步失败: $lastErr"
                else -> "云端会话已是最新"
            }
            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun filteredSessions(): List<ChatSession> {
        if (searchQuery.isBlank()) return sessions.toList()
        return sessions.filter { s ->
            val blob = buildString {
                append(s.title).append('\n')
                s.messages.take(20).forEach { append(it.content).append('\n') }
            }
            RustCore.matchesSearch(blob, searchQuery)
        }
    }

    private fun exportCurrentSession() {
        if (currentSession.messages.isEmpty()) {
            Toast.makeText(this, "当前对话为空", Toast.LENGTH_SHORT).show()
            return
        }
        val md = repo.exportSessionMarkdown(currentSession)
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("local_ai_markdown", md))
        Toast.makeText(this, "已导出当前对话 Markdown 到剪贴板 (${md.length} 字)", Toast.LENGTH_SHORT).show()
    }

    private fun openVoiceCall() {
        if (isGenerating) {
            Toast.makeText(this, "请先停止当前文本生成", Toast.LENGTH_SHORT).show()
            return
        }
        if (nodes.none { it.enabled && it.models.isNotEmpty() }) {
            Toast.makeText(this, "请先配置并同步一个可用模型节点", Toast.LENGTH_SHORT).show()
            openSettings()
            return
        }
        repo.saveSessions(sessions)
        repo.saveSettings(settings)
        startActivity(
            Intent(this, VoiceCallActivity::class.java)
                .putExtra(VoiceCallActivity.EXTRA_SESSION_ID, currentSession.id)
        )
    }

    private fun openGuide() {
        GuideSheet.show(this) { openSettings() }
    }

    private fun openModelPicker() {
        val singleKey = "${currentSession.selectedNodeId}::${currentSession.selectedModelId}"
        ModelPickerSheet.show(
            context = this,
            nodes = nodes,
            compareMode = currentSession.compareMode,
            currentSingleKey = singleKey,
            currentCompareKeys = currentSession.compareTargets.toSet(),
            onRefreshAll = { onDone ->
                scope.launch { onDone(refreshAllNodesSuspend()) }
            },
            onSingleSelected = { ref ->
                currentSession.selectedNodeId = ref.nodeId
                currentSession.selectedModelId = ref.modelId
                settings.lastNodeId = ref.nodeId
                settings.lastModelId = ref.modelId
                repo.saveSettings(settings)
                repo.saveSessions(sessions)
                refreshHeaderAndBanner()
            },
            onCompareSelected = { chosen ->
                currentSession.compareTargets.clear()
                currentSession.compareTargets.addAll(chosen.map { it.compositeKey })
                repo.saveSessions(sessions)
                refreshHeaderAndBanner()
            }
        )
    }

    private fun openSettings() {
        NodeSettingsDialog.show(
            context = this,
            scope = scope,
            client = client,
            openWebUiClient = openWebUiClient,
            mcpClient = mcpClient,
            repo = repo,
            nodes = nodes,
            mcpServers = mcpServers,
            settings = settings,
            onChanged = {
                ensureValidModelSelection()
                refreshAllUi()
            }
        )
    }

    private fun createFreshSession(): ChatSession {
        val defaultNodeId = settings.lastNodeId.ifBlank { nodes.firstOrNull { it.models.isNotEmpty() }?.id.orEmpty() }
        val defaultModelId = settings.lastModelId.ifBlank {
            nodes.firstOrNull { it.id == defaultNodeId }?.models?.firstOrNull().orEmpty()
        }
        return ChatSession(
            title = "新对话",
            selectedNodeId = defaultNodeId,
            selectedModelId = defaultModelId
        )
    }

    private fun startNewSession() {
        if (isGenerating) cancelActiveGeneration()
        val s = createFreshSession()
        sessions.add(0, s)
        switchSession(s)
        repo.saveSessions(sessions)
    }

    private fun switchSession(session: ChatSession) {
        if (isGenerating) cancelActiveGeneration()
        currentSession = session
        ensureValidModelSelection()
        attachChatAdapter()
        refreshAllUi()
        if (currentSession.messages.isNotEmpty()) {
            rvMessages.scrollToPosition(currentSession.messages.lastIndex)
        }
    }

    private fun showRenameSessionDialog(session: ChatSession) {
        val input = EditText(this).apply {
            setText(session.title)
            setTextColor(Color.WHITE)
            setSelection(text.length)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("重命名对话")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val newTitle = input.text.toString().trim()
                if (newTitle.isNotEmpty()) {
                    session.title = newTitle
                    repo.saveSessions(sessions)
                    sessionAdapter.update(filteredSessions(), currentSession.id)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDeleteSession(session: ChatSession) {
        val isCloud = session.remoteChatId.isNotBlank()
        if (session.messages.isEmpty() && !isCloud) {
            deleteSessionNow(session)
            return
        }
        val extra = if (isCloud) "\n\n（此会话已同步至 Open WebUI 云端，将一并从云端彻底删除，下次同步不会再出现）" else ""
        MaterialAlertDialogBuilder(this)
            .setTitle("删除对话")
            .setMessage("确认删除「${session.title}」及其全部 ${session.messages.size} 条记录？$extra")
            .setPositiveButton("删除") { _, _ -> deleteSessionNow(session) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun deleteSessionNow(session: ChatSession) {
        val remoteId = session.remoteChatId
        val remoteNode = if (remoteId.isNotBlank()) {
            nodes.firstOrNull { it.id == session.remoteNodeId && it.isOpenWebUi }
                ?: nodes.firstOrNull { it.enabled && it.isOpenWebUi }
        } else null

        repo.cleanupSessionAttachments(session)
        if (sessions.size <= 1) {
            if (isGenerating) cancelActiveGeneration()
            currentSession.messages.clear()
            currentSession.title = "新对话"
            currentSession.remoteChatId = ""
            currentSession.remoteNodeId = ""
            currentSession.updatedAt = System.currentTimeMillis()
            repo.saveSessions(sessions)
            chatAdapter.notifyDataSetChanged()
            refreshAllUi()
        } else {
            val wasActive = session.id == currentSession.id
            sessions.removeAll { it.id == session.id }
            if (wasActive) switchSession(sessions.first())
            repo.saveSessions(sessions)
            sessionAdapter.update(filteredSessions(), currentSession.id)
        }

        if (remoteNode != null && remoteId.isNotBlank()) {
            scope.launch {
                val (ok, err) = openWebUiClient.deleteRemoteChat(
                    node = remoteNode,
                    remoteChatId = remoteId,
                    onTokenRefreshed = { newToken ->
                        val idx = nodes.indexOfFirst { it.id == remoteNode.id }
                        if (idx >= 0) {
                            nodes[idx] = nodes[idx].copy(apiKey = newToken)
                            repo.saveNodes(nodes)
                        }
                    }
                )
                if (ok) {
                    Toast.makeText(this@MainActivity, "已同步从 Open WebUI 云端删除", Toast.LENGTH_SHORT).show()
                } else if (err != null) {
                    Toast.makeText(this@MainActivity, "本地已删，云端删除失败: $err", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun ensureValidModelSelection() {
        val currentNode = nodes.firstOrNull { it.id == currentSession.selectedNodeId && it.enabled }
        if (currentNode != null && currentNode.models.contains(currentSession.selectedModelId)) return
        val fallbackNode = nodes.firstOrNull { it.enabled && it.models.isNotEmpty() }
        if (fallbackNode != null) {
            currentSession.selectedNodeId = fallbackNode.id
            currentSession.selectedModelId = fallbackNode.models.first()
        }
    }

    private fun prefillDefaultCompareTargets() {
        val allRefs = nodes.filter { it.enabled }.flatMap { n ->
            n.models.map { ModelRef(n.id, n.name, it) }
        }
        currentSession.compareTargets.clear()
        currentSession.compareTargets.addAll(allRefs.take(2).map { it.compositeKey })
    }

    private fun refreshAllUi() {
        refreshHeaderAndBanner()
        val totalModels = nodes.filter { it.enabled }.sumOf { it.models.size }
        val enabledMcp = mcpServers.count { it.enabled }
        val hasOwui = nodes.any { it.enabled && it.isOpenWebUi }
        btnDrawerCloudSync.visibility = if (hasOwui) View.VISIBLE else View.GONE
        tvDrawerStats.text = "${nodes.count { it.enabled }} 节点 · $totalModels 模型 · $enabledMcp MCP"
        tvWelcomeSummary.text = if (totalModels > 0) {
            "已接入 ${nodes.count { it.enabled }} 台节点 · 共 $totalModels 个模型 · 零第三方私密运行"
        } else {
            "请先点右上角 ⚙ 添加 OpenAI / Open WebUI 节点，或导入 JSON 配置"
        }
        emptyState.visibility = if (currentSession.messages.isEmpty()) View.VISIBLE else View.GONE
        sessionAdapter.update(filteredSessions(), currentSession.id)
    }

    private fun refreshHeaderAndBanner() {
        val activeNode = nodes.firstOrNull { it.id == currentSession.selectedNodeId }
        if (currentSession.compareMode) {
            btnCompareToggle.setBackgroundResource(R.drawable.bg_pill_active)
            btnCompareToggle.setTextColor(Color.parseColor("#FBBF24"))
            val count = currentSession.compareTargets.size
            tvCurrentModel.text = "PK 并发对比 ($count 模型)"
            tvCurrentNode.text = currentSession.compareTargets
                .map { it.substringAfter("::") }
                .joinToString(" vs ")
                .ifBlank { "点击选择 2–3 个 PK 模型" }
            tvModeBanner.text = "PK $count 路"
        } else {
            btnCompareToggle.setBackgroundResource(R.drawable.bg_pill)
            btnCompareToggle.setTextColor(Color.parseColor("#94A3B8"))
            tvCurrentModel.text = currentSession.selectedModelId.ifBlank { "点击选择模型" }
            val owuiTag = if (activeNode?.isOpenWebUi == true) " · OpenWebUI" else ""
            tvCurrentNode.text = if (activeNode != null) "${activeNode.name}$owuiTag" else "未配置节点 · 点右上角 ⚙"
            tvModeBanner.text = "T=${settings.temperature}"
        }

        if (settings.enableThinking) {
            btnThinkToggle.text = "思考: 开"
            btnThinkToggle.setBackgroundResource(R.drawable.bg_pill_active)
            btnThinkToggle.setTextColor(Color.parseColor("#38BDF8"))
        } else {
            btnThinkToggle.text = "思考: 关"
            btnThinkToggle.setBackgroundResource(R.drawable.bg_pill)
            btnThinkToggle.setTextColor(Color.parseColor("#94A3B8"))
        }

        if (activeNode?.isOpenWebUi == true) {
            val srvTools = activeNode.modelToolIds[currentSession.selectedModelId]?.size ?: 0
            if (srvTools > 0) {
                btnMcpToggle.text = "服务端MCP"
                btnMcpToggle.setBackgroundResource(R.drawable.bg_pill_active)
                btnMcpToggle.setTextColor(Color.parseColor("#34D399"))
            } else {
                btnMcpToggle.text = "OpenWebUI"
                btnMcpToggle.setBackgroundResource(R.drawable.bg_pill)
                btnMcpToggle.setTextColor(Color.parseColor("#38BDF8"))
            }
        } else {
            val activeMcpCount = mcpServers.count { it.enabled }
            if (settings.enableMcpTools && activeMcpCount > 0) {
                btnMcpToggle.text = "MCP: 开 ($activeMcpCount)"
                btnMcpToggle.setBackgroundResource(R.drawable.bg_pill_active)
                btnMcpToggle.setTextColor(Color.parseColor("#C084FC"))
            } else {
                btnMcpToggle.text = "MCP: 关"
                btnMcpToggle.setBackgroundResource(R.drawable.bg_pill)
                btnMcpToggle.setTextColor(Color.parseColor("#94A3B8"))
            }
        }

        val preset = activePreset()
        btnAssistantPreset.text = "${preset.icon} ${preset.name}"
        if (preset.id != "default") {
            btnAssistantPreset.setBackgroundResource(R.drawable.bg_pill_active)
            btnAssistantPreset.setTextColor(Color.parseColor("#FBBF24"))
        } else {
            btnAssistantPreset.setBackgroundResource(R.drawable.bg_pill)
            btnAssistantPreset.setTextColor(Color.parseColor("#94A3B8"))
        }

        btnSend.setBackgroundResource(if (isGenerating) R.drawable.bg_stop_btn else R.drawable.bg_send_btn)
        btnSend.setImageResource(if (isGenerating) R.drawable.ic_stop else R.drawable.ic_send)
    }

    private fun buildHistoryForApi(): List<ApiMessage> {
        val list = mutableListOf<ApiMessage>()
        currentSession.messages.forEach { m ->
            when (m.role) {
                MessageRole.USER -> {
                    list.add(ApiMessage(role = "user", content = m.content))
                }
                MessageRole.ASSISTANT -> {
                    if (m.content.isNotBlank()) list.add(ApiMessage("assistant", m.content))
                }
                MessageRole.COMPARE -> {
                    val chosen = m.compareEntries.firstOrNull { it.adopted && it.content.isNotBlank() }
                        ?: m.compareEntries.firstOrNull { it.content.isNotBlank() }
                    if (chosen != null) list.add(ApiMessage("assistant", chosen.content))
                }
            }
        }
        val maxMsgs = (settings.contextTurns * 2).coerceAtLeast(2)
        return if (list.size > maxMsgs) list.takeLast(maxMsgs) else list
    }

    private fun sendCurrentInput() {
        val text = etInput.text.toString().trim()
        if (text.isEmpty()) return

        if (currentSession.compareMode) {
            val targets = resolveCompareTargets()
            if (targets.size < 2) {
                Toast.makeText(this, "请先选择至少 2 个 PK 模型", Toast.LENGTH_SHORT).show()
                openModelPicker()
                return
            }
            etInput.setText("")
            appendUserMessage(text)
            launchCompareGeneration(targets)
        } else {
            val node = nodes.firstOrNull { it.id == currentSession.selectedNodeId && it.enabled }
            val modelId = currentSession.selectedModelId
            if (node == null || modelId.isBlank()) {
                Toast.makeText(this, "请先在设置中配置节点并选择模型", Toast.LENGTH_SHORT).show()
                openSettings()
                return
            }
            etInput.setText("")
            appendUserMessage(text)
            launchSingleGeneration(node, modelId)
        }
    }

    private fun triggerActiveModelGeneration() {
        if (currentSession.compareMode) {
            val targets = resolveCompareTargets()
            if (targets.size >= 2) launchCompareGeneration(targets)
        } else {
            val node = nodes.firstOrNull { it.id == currentSession.selectedNodeId && it.enabled }
            val modelId = currentSession.selectedModelId
            if (node != null && modelId.isNotBlank()) launchSingleGeneration(node, modelId)
        }
    }

    private fun appendUserMessage(text: String) {
        if (currentSession.messages.isEmpty()) {
            currentSession.title = text.replace('\n', ' ').take(22)
        }
        currentSession.messages.add(
            ChatMessage(
                role = MessageRole.USER,
                content = text
            )
        )
        currentSession.updatedAt = System.currentTimeMillis()
        sessions.removeAll { it.id == currentSession.id }
        sessions.add(0, currentSession)
        chatAdapter.notifyItemInserted(currentSession.messages.lastIndex)
        refreshAllUi()
        scrollToBottom(force = true)
    }

    private suspend fun askToolApproval(spec: McpToolSpec, argsJson: String): Boolean =
        suspendCancellableCoroutine { cont ->
            val dlg = MaterialAlertDialogBuilder(this)
                .setTitle("允许 MCP 工具执行？")
                .setMessage("服务器：${spec.server.name}\n工具：${spec.originalName}\n\n参数：\n${argsJson.take(500)}")
                .setCancelable(false)
                .setPositiveButton("允许执行") { _, _ ->
                    if (cont.isActive) cont.resume(true)
                }
                .setNegativeButton("拒绝") { _, _ ->
                    if (cont.isActive) cont.resume(false)
                }
                .show()
            cont.invokeOnCancellation { dlg.dismiss() }
        }

    private fun launchSingleGeneration(node: ServerNode, modelId: String) {
        requestNotificationPermissionIfNeeded()
        val history = buildHistoryForApi()
        GenerationManager.startSingle(
            context = this,
            sessionsRef = sessions,
            nodesRef = nodes,
            mcpServers = mcpServers.toList(),
            targetSession = currentSession,
            node = node,
            modelId = modelId,
            history = history,
            settings = settings.copy()
        )
        scrollToBottom(force = true)
    }

    private fun resolveCompareTargets(): List<Pair<ServerNode, String>> {
        val pairs = mutableListOf<Pair<ServerNode, String>>()
        currentSession.compareTargets.forEach { key ->
            val nodeId = key.substringBefore("::")
            val modelId = key.substringAfter("::")
            val node = nodes.firstOrNull { it.id == nodeId && it.enabled }
            if (node != null && modelId.isNotBlank()) pairs.add(node to modelId)
        }
        return pairs
    }

    private fun launchCompareGeneration(targets: List<Pair<ServerNode, String>>) {
        requestNotificationPermissionIfNeeded()
        val history = buildHistoryForApi()
        GenerationManager.startCompare(
            context = this,
            sessionsRef = sessions,
            nodesRef = nodes,
            targetSession = currentSession,
            targets = targets,
            history = history,
            settings = settings.copy()
        )
        scrollToBottom(force = true)
    }

    private fun cancelActiveGeneration() {
        GenerationManager.cancelActive(this)
    }

    private fun regenerateFrom(msg: ChatMessage) {
        if (isGenerating) {
            Toast.makeText(this, "请先停止当前生成", Toast.LENGTH_SHORT).show()
            return
        }
        val idx = currentSession.messages.indexOfFirst { it.id == msg.id }
        if (idx < 0) return
        val wasCompare = msg.role == MessageRole.COMPARE || currentSession.compareMode
        while (currentSession.messages.size > idx) {
            val removed = currentSession.messages.removeAt(currentSession.messages.lastIndex)
            repo.deleteImageFile(removed.imagePath)
        }
        chatAdapter.notifyDataSetChanged()
        repo.saveSessions(sessions)
        if (currentSession.messages.none { it.role == MessageRole.USER }) {
            refreshAllUi()
            return
        }
        if (wasCompare) {
            val targets = resolveCompareTargets()
            if (targets.size < 2) {
                Toast.makeText(this, "请先选择至少 2 个 PK 模型", Toast.LENGTH_SHORT).show()
                openModelPicker()
                return
            }
            launchCompareGeneration(targets)
        } else {
            val node = nodes.firstOrNull { it.id == currentSession.selectedNodeId && it.enabled }
            val modelId = currentSession.selectedModelId
            if (node == null || modelId.isBlank()) {
                Toast.makeText(this, "请先选择可用模型", Toast.LENGTH_SHORT).show()
                return
            }
            launchSingleGeneration(node, modelId)
        }
    }

    private fun adoptCompareEntry(msg: ChatMessage, entry: CompareEntry) {
        msg.compareEntries.forEach { it.adopted = (it.id == entry.id) }
        chatAdapter.notifyDataSetChanged()
        repo.saveSessions(sessions)
        Toast.makeText(this, "后续多轮对话将沿用 ${entry.modelId} 的回复", Toast.LENGTH_SHORT).show()
    }

    private fun syncAllNodesSilently(showToast: Boolean = false) {
        scope.launch {
            val updated = refreshAllNodesSuspend()
            val total = updated.filter { it.enabled }.sumOf { it.models.size }
            if (showToast) {
                Toast.makeText(this@MainActivity, "同步完成：共 $total 个在线模型", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private suspend fun refreshAllNodesSuspend(): List<ServerNode> {
        val tasks = nodes.mapIndexed { idx, node ->
            scope.async {
                if (!node.enabled) return@async idx to node
                if (node.isOpenWebUi) {
                    val res = openWebUiClient.fetchModels(node)
                    if (res.error == null && res.models.isNotEmpty()) {
                        idx to node.copy(
                            models = res.models,
                            modelToolIds = res.toolIdsByModel,
                            apiKey = res.refreshedToken ?: node.apiKey,
                            lastLatencyMs = res.latencyMs
                        )
                    } else idx to node
                } else {
                    val res = client.fetchModels(node)
                    if (res.error == null && res.models.isNotEmpty()) {
                        idx to node.copy(models = res.models, lastLatencyMs = res.latencyMs)
                    } else idx to node
                }
            }
        }
        tasks.awaitAll().forEach { (idx, updated) ->
            if (idx in nodes.indices) nodes[idx] = updated
        }
        repo.saveNodes(nodes)
        ensureValidModelSelection()
        refreshAllUi()
        return nodes.toList()
    }

    private fun scrollToBottom(force: Boolean) {
        val count = currentSession.messages.size
        if (count == 0) return
        if (force) {
            rvMessages.scrollToPosition(count - 1)
            return
        }
        if (layoutManager.findLastVisibleItemPosition() >= count - 2) {
            rvMessages.scrollToPosition(count - 1)
        }
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("local_ai", text))
        Toast.makeText(this, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
    }
}
