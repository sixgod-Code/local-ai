package com.sixgod.localai

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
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
import com.sixgod.localai.data.AttachmentExtractor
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
import com.sixgod.localai.service.GenerationService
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
import java.io.File
import java.util.Collections
import kotlin.coroutines.resume
import kotlin.math.max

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
    private var lastNotifUpdateMs = 0L

    private var pendingImageBytes: ByteArray? = null
    private var pendingImageBitmap: Bitmap? = null
    private var pendingAttachmentName: String? = null
    private var pendingAttachmentText: String? = null
    private var cameraPhotoUri: Uri? = null
    private var searchQuery: String = ""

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

    private val imagePickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) scope.launch { attachImageFromUri(uri) }
    }

    private val cameraLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { ok: Boolean ->
        val uri = cameraPhotoUri
        if (ok && uri != null) {
            scope.launch { attachImageFromUri(uri) }
        }
    }

    private val documentPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) scope.launch { attachDocumentFromUri(uri) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        repo = StorageRepository(this)
        nodes.addAll(repo.loadNodes())
        mcpServers.addAll(repo.loadMcpServers())
        presets.addAll(repo.loadPresets())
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
        registerCancelReceiver()
        refreshAllUi()

        if (nodes.any { it.enabled && it.models.isEmpty() }) {
            syncAllNodesSilently()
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
        val activeId = currentSession.id
        settings = repo.loadSettings()
        val freshSessions = repo.loadSessions()
        if (freshSessions.isNotEmpty() && !isGenerating) {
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
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(notificationCancelReceiver) }
        cancelActiveGeneration()
        GenerationService.stop(this)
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
        startNewSession()
        when {
            mime.startsWith("text/") -> {
                val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty().trim()
                val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty().trim()
                val combined = listOf(subject, sharedText).filter { it.isNotBlank() }.joinToString("\n")
                if (combined.isNotBlank()) {
                    etInput.setText("请帮我分析/总结以下内容：\n\n$combined")
                    etInput.setSelection(etInput.text.length)
                    Toast.makeText(this, "已接收系统分享文本，点击发送即可提问", Toast.LENGTH_SHORT).show()
                }
            }
            mime.startsWith("image/") -> {
                val uri = getSharedStreamUri(intent)
                if (uri != null) {
                    scope.launch {
                        attachImageFromUri(uri)
                        Toast.makeText(this@MainActivity, "已接收分享图片，可输入问题后发送", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            else -> {
                val uri = getSharedStreamUri(intent)
                if (uri != null) {
                    scope.launch {
                        attachDocumentFromUri(uri)
                        Toast.makeText(this@MainActivity, "已接收分享文档，输入指令后即可分析", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        intent.action = Intent.ACTION_MAIN
    }

    @Suppress("DEPRECATION")
    private fun getSharedStreamUri(intent: Intent): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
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
        layoutImagePreview = findViewById(R.id.layoutImagePreview)
        ivAttachedPreview = findViewById(R.id.ivAttachedPreview)
        tvAttachedMeta = findViewById(R.id.tvAttachedMeta)

        tvWelcomeEngine.text = if (RustCore.isNativeLoaded) {
            "🦀 ${RustCore.engineVersion()} · 文本 / 视觉 / 语音 / MCP / PK"
        } else {
            "⚡ Local AI v2.1 · 文本 / 视觉 / 语音 / MCP / PK"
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

        findViewById<ImageButton>(R.id.btnAttachImage).setOnClickListener {
            showAttachmentMenu()
        }

        findViewById<TextView>(R.id.btnRemoveImage).setOnClickListener {
            clearPendingAttachments()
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

    // ── Attachments: Camera + Gallery + Document (TXT/Code/Log/PDF) ──

    private fun showAttachmentMenu() {
        val items = arrayOf("📷 拍照识图", "🖼️ 从相册选图", "📄 上传文档 (TXT / 日志 / 代码 / PDF)")
        MaterialAlertDialogBuilder(this)
            .setTitle("添加附件")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> launchCameraCapture()
                    1 -> imagePickerLauncher.launch("image/*")
                    2 -> documentPickerLauncher.launch(arrayOf("text/*", "application/pdf", "application/json", "*/*"))
                }
            }
            .show()
    }

    private fun launchCameraCapture() {
        val dir = File(cacheDir, "images").apply { mkdirs() }
        val file = File(dir, "cam_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
        cameraPhotoUri = uri
        runCatching { cameraLauncher.launch(uri) }.onFailure {
            Toast.makeText(this, "无法调用相机: ${it.message}", Toast.LENGTH_SHORT).show()
        }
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
                    resized to baos.toByteArray()
                }
            }.getOrNull()
        }
        if (result == null) {
            Toast.makeText(this, "图片读取失败", Toast.LENGTH_SHORT).show()
            return
        }
        pendingImageBitmap = result.first
        pendingImageBytes = result.second
        updateAttachmentPreview()
    }

    private suspend fun attachDocumentFromUri(uri: Uri) {
        Toast.makeText(this, "正在解析文档…", Toast.LENGTH_SHORT).show()
        val res = withContext(Dispatchers.IO) { AttachmentExtractor.extract(this@MainActivity, uri) }
        if (res.error != null) {
            Toast.makeText(this, res.error, Toast.LENGTH_LONG).show()
            return
        }
        if (res.renderedJpegBytes != null && res.renderedBitmap != null) {
            pendingImageBitmap = res.renderedBitmap
            pendingImageBytes = res.renderedJpegBytes
            pendingAttachmentName = res.displayName
            pendingAttachmentText = null
            Toast.makeText(this, "扫描版 PDF 已转为高清首页图供视觉模型识别", Toast.LENGTH_SHORT).show()
        } else {
            pendingAttachmentName = res.displayName
            pendingAttachmentText = res.extractedText
        }
        updateAttachmentPreview()
    }

    private fun updateAttachmentPreview() {
        val hasImg = pendingImageBytes != null
        val hasDoc = !pendingAttachmentName.isNullOrBlank()
        if (!hasImg && !hasDoc) {
            layoutImagePreview.visibility = View.GONE
            return
        }
        layoutImagePreview.visibility = View.VISIBLE
        if (hasImg && pendingImageBitmap != null) {
            ivAttachedPreview.visibility = View.VISIBLE
            ivAttachedPreview.setImageBitmap(pendingImageBitmap)
        } else {
            ivAttachedPreview.visibility = View.GONE
        }
        val parts = mutableListOf<String>()
        if (hasImg) parts.add("🖼️ 图片 (${(pendingImageBytes?.size ?: 0) / 1024} KB)")
        if (hasDoc) {
            val chars = pendingAttachmentText?.length ?: 0
            parts.add(if (chars > 0) "📄 $pendingAttachmentName ($chars 字)" else "📄 $pendingAttachmentName")
        }
        tvAttachedMeta.text = parts.joinToString(" · ")
    }

    private fun clearPendingAttachments() {
        pendingImageBytes = null
        pendingImageBitmap = null
        pendingAttachmentName = null
        pendingAttachmentText = null
        layoutImagePreview.visibility = View.GONE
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
        clearPendingAttachments()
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
                    val combinedText = if (!m.attachmentText.isNullOrBlank()) {
                        buildString {
                            if (m.content.isNotBlank()) append(m.content).append("\n\n")
                            append("【附带文档: ${m.attachmentName ?: "附件"}】\n```\n")
                            append(m.attachmentText)
                            append("\n```")
                        }
                    } else {
                        m.content
                    }
                    val imgB64 = repo.loadImageBase64(m.imagePath, m.imageBase64)
                    list.add(
                        ApiMessage(
                            role = "user",
                            content = combinedText,
                            imageBase64 = imgB64,
                            imageMimeType = m.imageMimeType
                        )
                    )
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
        val imgBytes = pendingImageBytes
        val docName = pendingAttachmentName
        val docText = pendingAttachmentText
        if (text.isEmpty() && imgBytes == null && docText.isNullOrBlank()) return

        if (currentSession.compareMode) {
            val targets = resolveCompareTargets()
            if (targets.size < 2) {
                Toast.makeText(this, "请先选择至少 2 个 PK 模型", Toast.LENGTH_SHORT).show()
                openModelPicker()
                return
            }
            etInput.setText("")
            clearPendingAttachments()
            val savedPath = imgBytes?.let { repo.saveImageBytes(it) }
            val fallbackLabel = when {
                !docName.isNullOrBlank() -> "请阅读并分析附带文档「$docName」"
                savedPath != null -> "请分析这张图片"
                else -> text
            }
            appendUserMessage(text.ifBlank { fallbackLabel }, savedPath, docName, docText)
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
            clearPendingAttachments()
            val savedPath = imgBytes?.let { repo.saveImageBytes(it) }
            val fallbackLabel = when {
                !docName.isNullOrBlank() -> "请阅读并分析附带文档「$docName」"
                savedPath != null -> "请分析这张图片"
                else -> text
            }
            appendUserMessage(text.ifBlank { fallbackLabel }, savedPath, docName, docText)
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

    private fun appendUserMessage(
        text: String,
        imagePath: String?,
        attachmentName: String?,
        attachmentText: String?
    ) {
        if (currentSession.messages.isEmpty()) {
            currentSession.title = text.replace('\n', ' ').take(22)
        }
        currentSession.messages.add(
            ChatMessage(
                role = MessageRole.USER,
                content = text,
                imagePath = imagePath,
                attachmentName = attachmentName,
                attachmentText = attachmentText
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

    private fun maybeUpdateForegroundNotif(status: String) {
        val now = System.currentTimeMillis()
        if (now - lastNotifUpdateMs > 1500L) {
            lastNotifUpdateMs = now
            GenerationService.update(this, status)
        }
    }

    private fun launchSingleGeneration(node: ServerNode, modelId: String) {
        requestNotificationPermissionIfNeeded()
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
        GenerationService.start(this, "$modelId · 连接中…")

        activeJob = scope.launch {
            if (node.isOpenWebUi) {
                openWebUiClient.streamChat(
                    node = node,
                    modelId = modelId,
                    session = targetSession,
                    history = history,
                    settings = settings,
                    onTokenRefreshed = { newToken ->
                        val idx = nodes.indexOfFirst { it.id == node.id }
                        if (idx >= 0) {
                            nodes[idx] = nodes[idx].copy(apiKey = newToken)
                            repo.saveNodes(nodes)
                        }
                    },
                    onRemoteChatLinked = { remoteId ->
                        targetSession.remoteChatId = remoteId
                        targetSession.remoteNodeId = node.id
                        repo.saveSessions(sessions)
                    },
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
                        maybeUpdateForegroundNotif("$modelId · ${progress.statusText}")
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
                return@launch
            }

            // Standard direct OpenAI /v1 + optional Client-Side Streamable HTTP MCP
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
                    maybeUpdateForegroundNotif("$modelId · ${progress.statusText}")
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
        requestNotificationPermissionIfNeeded()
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
        GenerationService.start(this, "PK 并发对比 (${targets.size} 路)…")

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
        GenerationService.stop(this)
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
        GenerationService.stop(this)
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
