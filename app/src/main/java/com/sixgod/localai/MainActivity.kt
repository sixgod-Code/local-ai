package com.sixgod.localai

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Base64
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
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
import com.sixgod.localai.ui.ChatAdapter
import com.sixgod.localai.ui.GuideSheet
import com.sixgod.localai.ui.ModelPickerSheet
import com.sixgod.localai.ui.NodeSettingsDialog
import com.sixgod.localai.ui.SessionAdapter
import com.sixgod.localai.voice.VoiceCallActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import java.io.ByteArrayOutputStream
import java.util.Collections
import kotlin.coroutines.resume
import kotlin.math.max

class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var repo: StorageRepository
    private val client = OpenAiClient()
    private val mcpClient = McpClient()

    private val nodes = mutableListOf<ServerNode>()
    private val mcpServers = mutableListOf<McpServerConfig>()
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
    private lateinit var tvModeBanner: TextView
    private lateinit var etInput: EditText
    private lateinit var etSearchSessions: EditText
    private lateinit var btnSend: ImageButton
    private lateinit var layoutImagePreview: View
    private lateinit var ivAttachedPreview: ImageView
    private lateinit var tvAttachedMeta: TextView

    private lateinit var chatAdapter: ChatAdapter
    private lateinit var sessionAdapter: SessionAdapter
    private lateinit var layoutManager: LinearLayoutManager

    private val activeCalls = Collections.synchronizedList(mutableListOf<Call>())
    private var activeJob: Job? = null
    private var isGenerating = false
    private var currentGenId = 0L

    private var pendingImageBase64: String? = null
    private var pendingImageBitmap: Bitmap? = null
    private var searchQuery: String = ""

    private val imagePickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch { attachImageFromUri(uri) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        repo = StorageRepository(this)
        nodes.addAll(repo.loadNodes())
        mcpServers.addAll(repo.loadMcpServers())
        settings = repo.loadSettings()
        sessions.addAll(repo.loadSessions())

        if (sessions.isEmpty()) {
            currentSession = createFreshSession()
            sessions.add(0, currentSession)
        } else {
            currentSession = sessions.first()
        }
        ensureValidModelSelection()

        bindViews()
        applySafeSystemInsets()
        setupListeners()
        refreshAllUi()

        if (nodes.any { it.enabled && it.models.isEmpty() }) {
            syncAllNodesSilently()
        }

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

    override fun onResume() {
        super.onResume()
        val activeId = currentSession.id
        settings = repo.loadSettings()
        val freshSessions = repo.loadSessions()
        if (freshSessions.isNotEmpty()) {
            sessions.clear()
            sessions.addAll(freshSessions)
            currentSession = sessions.firstOrNull { it.id == activeId } ?: sessions.first()
            ensureValidModelSelection()
            chatAdapter = ChatAdapter(
                messages = currentSession.messages,
                onCopyText = { text -> copyToClipboard(text) },
                onRegenerate = { msg -> regenerateFrom(msg) },
                onAdoptCompareEntry = { msg, entry -> adoptCompareEntry(msg, entry) }
            )
            rvMessages.adapter = chatAdapter
            refreshAllUi()
            if (currentSession.messages.isNotEmpty()) {
                rvMessages.scrollToPosition(currentSession.messages.lastIndex)
            }
        }
    }

    override fun onDestroy() {
        cancelActiveGeneration()
        scope.cancel()
        super.onDestroy()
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
        tvModeBanner = findViewById(R.id.tvModeBanner)
        etInput = findViewById(R.id.etInput)
        etSearchSessions = findViewById(R.id.etSearchSessions)
        btnSend = findViewById(R.id.btnSend)
        layoutImagePreview = findViewById(R.id.layoutImagePreview)
        ivAttachedPreview = findViewById(R.id.ivAttachedPreview)
        tvAttachedMeta = findViewById(R.id.tvAttachedMeta)

        tvWelcomeEngine.text = if (RustCore.isNativeLoaded) {
            "🦀 ${RustCore.engineVersion()} · 文本 / 视觉 / 语音 / MCP / PK"
        } else {
            "⚡ Local AI v2.0 · 文本 / 视觉 / 语音 / MCP / PK"
        }

        layoutManager = LinearLayoutManager(this).apply { stackFromEnd = false }
        rvMessages.layoutManager = layoutManager
        (rvMessages.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false

        chatAdapter = ChatAdapter(
            messages = currentSession.messages,
            onCopyText = { text -> copyToClipboard(text) },
            onRegenerate = { msg -> regenerateFrom(msg) },
            onAdoptCompareEntry = { msg, entry -> adoptCompareEntry(msg, entry) }
        )
        rvMessages.adapter = chatAdapter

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
            if (mcpServers.none { it.enabled }) {
                Toast.makeText(this, "请先在设置里添加一个 MCP 服务器", Toast.LENGTH_SHORT).show()
                openSettings()
                return@setOnClickListener
            }
            settings.enableMcpTools = !settings.enableMcpTools
            repo.saveSettings(settings)
            refreshHeaderAndBanner()
        }

        findViewById<ImageButton>(R.id.btnAttachImage).setOnClickListener {
            imagePickerLauncher.launch("image/*")
        }

        findViewById<TextView>(R.id.btnRemoveImage).setOnClickListener {
            clearPendingImage()
        }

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

    private suspend fun attachImageFromUri(uri: Uri) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                contentResolver.openInputStream(uri)?.use { stream ->
                    val orig = BitmapFactory.decodeStream(stream) ?: return@runCatching null
                    val maxDim = 1024
                    val scale = maxDim.toFloat() / max(orig.width, orig.height).toFloat()
                    val resized = if (scale < 1f) {
                        Bitmap.createScaledBitmap(
                            orig,
                            (orig.width * scale).toInt().coerceAtLeast(1),
                            (orig.height * scale).toInt().coerceAtLeast(1),
                            true
                        )
                    } else orig
                    val baos = ByteArrayOutputStream()
                    resized.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                    val bytes = baos.toByteArray()
                    val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                    Triple(resized, b64, bytes.size)
                }
            }.getOrNull()
        }
        if (result == null) {
            Toast.makeText(this, "图片读取失败", Toast.LENGTH_SHORT).show()
            return
        }
        pendingImageBitmap = result.first
        pendingImageBase64 = result.second
        ivAttachedPreview.setImageBitmap(result.first)
        tvAttachedMeta.text = "已附加图片 (${result.third / 1024} KB · 视觉模型直接识图)"
        layoutImagePreview.visibility = View.VISIBLE
    }

    private fun clearPendingImage() {
        pendingImageBase64 = null
        pendingImageBitmap = null
        layoutImagePreview.visibility = View.GONE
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
        clearPendingImage()
        val s = createFreshSession()
        sessions.add(0, s)
        switchSession(s)
        repo.saveSessions(sessions)
    }

    private fun switchSession(session: ChatSession) {
        if (isGenerating) cancelActiveGeneration()
        currentSession = session
        ensureValidModelSelection()
        chatAdapter = ChatAdapter(
            messages = currentSession.messages,
            onCopyText = { text -> copyToClipboard(text) },
            onRegenerate = { msg -> regenerateFrom(msg) },
            onAdoptCompareEntry = { msg, entry -> adoptCompareEntry(msg, entry) }
        )
        rvMessages.adapter = chatAdapter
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
        if (session.messages.isEmpty()) {
            deleteSessionNow(session)
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("删除对话")
            .setMessage("确认删除「${session.title}」及其全部 ${session.messages.size} 条记录？")
            .setPositiveButton("删除") { _, _ -> deleteSessionNow(session) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun deleteSessionNow(session: ChatSession) {
        if (sessions.size <= 1) {
            if (isGenerating) cancelActiveGeneration()
            currentSession.messages.clear()
            currentSession.title = "新对话"
            currentSession.updatedAt = System.currentTimeMillis()
            repo.saveSessions(sessions)
            chatAdapter.notifyDataSetChanged()
            refreshAllUi()
            return
        }
        val wasActive = session.id == currentSession.id
        sessions.removeAll { it.id == session.id }
        if (wasActive) switchSession(sessions.first())
        repo.saveSessions(sessions)
        sessionAdapter.update(filteredSessions(), currentSession.id)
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
        tvDrawerStats.text = "${nodes.count { it.enabled }} 节点 · $totalModels 模型 · $enabledMcp MCP"
        tvWelcomeSummary.text = if (totalModels > 0) {
            "已接入 ${nodes.count { it.enabled }} 台节点 · 共 $totalModels 个模型 · 零第三方私密运行"
        } else {
            "请先点右上角 ⚙ 添加 OpenAI 兼容节点，或导入 JSON 配置"
        }
        emptyState.visibility = if (currentSession.messages.isEmpty()) View.VISIBLE else View.GONE
        sessionAdapter.update(filteredSessions(), currentSession.id)
    }

    private fun refreshHeaderAndBanner() {
        if (currentSession.compareMode) {
            btnCompareToggle.setBackgroundResource(R.drawable.bg_pill_active)
            btnCompareToggle.setTextColor(Color.parseColor("#FBBF24"))
            val count = currentSession.compareTargets.size
            tvCurrentModel.text = "PK 并发对比 ($count 模型)"
            tvCurrentNode.text = currentSession.compareTargets
                .map { it.substringAfter("::") }
                .joinToString(" vs ")
                .ifBlank { "点击选择 2–3 个 PK 模型" }
            tvModeBanner.text = "PK 并发 $count 路"
        } else {
            btnCompareToggle.setBackgroundResource(R.drawable.bg_pill)
            btnCompareToggle.setTextColor(Color.parseColor("#94A3B8"))
            val node = nodes.firstOrNull { it.id == currentSession.selectedNodeId }
            tvCurrentModel.text = currentSession.selectedModelId.ifBlank { "点击选择模型" }
            tvCurrentNode.text = node?.name ?: "未配置节点 · 点右上角 ⚙"
            tvModeBanner.text = if (settings.systemPrompt.isNotBlank()) "自定义提示词" else "T=${settings.temperature} · ${settings.contextTurns}轮"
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

        btnSend.setBackgroundResource(if (isGenerating) R.drawable.bg_stop_btn else R.drawable.bg_send_btn)
        btnSend.setImageResource(if (isGenerating) R.drawable.ic_stop else R.drawable.ic_send)
    }

    private fun buildHistoryForApi(): List<ApiMessage> {
        val list = mutableListOf<ApiMessage>()
        currentSession.messages.forEach { m ->
            when (m.role) {
                MessageRole.USER -> list.add(
                    ApiMessage(
                        role = "user",
                        content = m.content,
                        imageBase64 = m.imageBase64,
                        imageMimeType = m.imageMimeType
                    )
                )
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
        val imgB64 = pendingImageBase64
        if (text.isEmpty() && imgB64.isNullOrBlank()) return

        if (currentSession.compareMode) {
            val targets = resolveCompareTargets()
            if (targets.size < 2) {
                Toast.makeText(this, "请先选择至少 2 个 PK 模型", Toast.LENGTH_SHORT).show()
                openModelPicker()
                return
            }
            etInput.setText("")
            clearPendingImage()
            appendUserMessage(text.ifBlank { "请分析这张图片" }, imgB64)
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
            clearPendingImage()
            appendUserMessage(text.ifBlank { "请分析这张图片" }, imgB64)
            launchSingleGeneration(node, modelId)
        }
    }

    private fun appendUserMessage(text: String, imageBase64: String?) {
        if (currentSession.messages.isEmpty()) {
            currentSession.title = text.replace('\n', ' ').take(22)
        }
        currentSession.messages.add(
            ChatMessage(
                role = MessageRole.USER,
                content = text,
                imageBase64 = imageBase64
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
        val genId = ++currentGenId
        val targetSession = currentSession
        val history = buildHistoryForApi()
        val assistantMsg = ChatMessage(
            role = MessageRole.ASSISTANT,
            modelId = modelId,
            nodeName = node.name,
            isStreaming = true,
            statusText = "连接中…"
        )
        targetSession.messages.add(assistantMsg)
        val msgIndex = targetSession.messages.lastIndex
        chatAdapter.notifyItemInserted(msgIndex)
        scrollToBottom(force = true)

        isGenerating = true
        refreshHeaderAndBanner()

        activeJob = scope.launch {
            val activeTools = mutableListOf<McpToolSpec>()
            if (settings.enableMcpTools) {
                val enabledSrvs = mcpServers.filter { it.enabled }
                if (enabledSrvs.isNotEmpty()) {
                    assistantMsg.statusText = "加载 MCP 工具列表…"
                    chatAdapter.notifyItemChanged(msgIndex, ChatAdapter.PAYLOAD_STREAM)
                    enabledSrvs.forEach { srv ->
                        val res = mcpClient.discoverTools(srv)
                        if (res.error == null) activeTools.addAll(res.tools)
                    }
                }
            }

            client.streamChat(
                node = node,
                modelId = modelId,
                history = history,
                settings = settings,
                mcpTools = activeTools,
                mcpClient = if (activeTools.isNotEmpty()) mcpClient else null,
                onToolApproval = { spec, args -> askToolApproval(spec, args) },
                onToolTraceUpdate = { trace ->
                    if (genId != currentGenId || currentSession.id != targetSession.id) return@streamChat
                    val existingIdx = assistantMsg.toolTraces.indexOfFirst { it.id == trace.id }
                    if (existingIdx >= 0) assistantMsg.toolTraces[existingIdx] = trace
                    else assistantMsg.toolTraces.add(trace)
                    chatAdapter.notifyItemChanged(msgIndex)
                    scrollToBottom(force = false)
                },
                onCallCreated = { call -> activeCalls.add(call) },
                onProgress = { progress ->
                    if (genId != currentGenId || currentSession.id != targetSession.id) return@streamChat
                    assistantMsg.content = progress.content
                    assistantMsg.thinking = progress.thinking
                    assistantMsg.statusText = progress.statusText
                    assistantMsg.tokensPerSec = progress.tokensPerSec
                    assistantMsg.tokenCount = progress.tokenCount
                    assistantMsg.elapsedMs = progress.elapsedMs
                    chatAdapter.notifyItemChanged(msgIndex, ChatAdapter.PAYLOAD_STREAM)
                    scrollToBottom(force = false)
                },
                onComplete = { progress ->
                    if (genId != currentGenId || currentSession.id != targetSession.id) return@streamChat
                    assistantMsg.content = progress.content
                    assistantMsg.thinking = progress.thinking
                    assistantMsg.statusText = progress.statusText
                    assistantMsg.tokensPerSec = progress.tokensPerSec
                    assistantMsg.tokenCount = progress.tokenCount
                    assistantMsg.elapsedMs = progress.elapsedMs
                    assistantMsg.isStreaming = false
                    finishGeneration(genId, msgIndex)
                },
                onError = { err ->
                    if (genId != currentGenId || currentSession.id != targetSession.id) return@streamChat
                    assistantMsg.error = err
                    assistantMsg.isStreaming = false
                    finishGeneration(genId, msgIndex)
                }
            )
        }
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
        val genId = ++currentGenId
        val targetSession = currentSession
        val history = buildHistoryForApi()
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
        chatAdapter.notifyItemInserted(msgIndex)
        scrollToBottom(force = true)

        isGenerating = true
        refreshHeaderAndBanner()

        activeJob = scope.launch {
            val jobs = targets.mapIndexed { idx, (node, modelId) ->
                val entry = entries[idx]
                async {
                    client.streamChat(
                        node = node,
                        modelId = modelId,
                        history = history,
                        settings = settings,
                        onCallCreated = { call -> activeCalls.add(call) },
                        onProgress = { p ->
                            if (genId != currentGenId || currentSession.id != targetSession.id) return@streamChat
                            entry.content = p.content
                            entry.thinking = p.thinking
                            entry.statusText = p.statusText
                            entry.tokensPerSec = p.tokensPerSec
                            entry.tokenCount = p.tokenCount
                            entry.elapsedMs = p.elapsedMs
                            chatAdapter.notifyItemChanged(msgIndex, ChatAdapter.PAYLOAD_STREAM)
                            scrollToBottom(force = false)
                        },
                        onComplete = { p ->
                            if (genId != currentGenId || currentSession.id != targetSession.id) return@streamChat
                            entry.content = p.content
                            entry.thinking = p.thinking
                            entry.statusText = p.statusText
                            entry.tokensPerSec = p.tokensPerSec
                            entry.tokenCount = p.tokenCount
                            entry.elapsedMs = p.elapsedMs
                            entry.isStreaming = false
                            chatAdapter.notifyItemChanged(msgIndex)
                        },
                        onError = { err ->
                            if (genId != currentGenId || currentSession.id != targetSession.id) return@streamChat
                            entry.error = err
                            entry.isStreaming = false
                            chatAdapter.notifyItemChanged(msgIndex)
                        }
                    )
                }
            }
            jobs.awaitAll()
            if (genId == currentGenId && currentSession.id == targetSession.id) {
                compareMsg.isStreaming = false
                finishGeneration(genId, msgIndex)
            }
        }
    }

    private fun finishGeneration(genId: Long, msgIndex: Int) {
        if (genId != currentGenId) return
        isGenerating = false
        activeCalls.clear()
        currentSession.updatedAt = System.currentTimeMillis()
        if (msgIndex in currentSession.messages.indices) chatAdapter.notifyItemChanged(msgIndex)
        repo.saveSessions(sessions)
        refreshHeaderAndBanner()
        sessionAdapter.update(filteredSessions(), currentSession.id)
    }

    private fun cancelActiveGeneration() {
        currentGenId++
        val snapshot = synchronized(activeCalls) { activeCalls.toList() }
        snapshot.forEach { runCatching { it.cancel() } }
        activeCalls.clear()
        activeJob?.cancel()
        activeJob = null
        isGenerating = false
        currentSession.messages.forEach { m ->
            m.isStreaming = false
            m.compareEntries.forEach { it.isStreaming = false }
        }
        chatAdapter.notifyDataSetChanged()
        repo.saveSessions(sessions)
        refreshHeaderAndBanner()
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
            currentSession.messages.removeAt(currentSession.messages.lastIndex)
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
                val res = client.fetchModels(node)
                if (res.error == null && res.models.isNotEmpty()) {
                    idx to node.copy(models = res.models, lastLatencyMs = res.latencyMs)
                } else idx to node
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
