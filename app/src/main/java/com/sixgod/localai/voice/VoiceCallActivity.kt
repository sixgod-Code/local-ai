package com.sixgod.localai.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sixgod.localai.R
import com.sixgod.localai.data.AppSettings
import com.sixgod.localai.data.ChatMessage
import com.sixgod.localai.data.ChatSession
import com.sixgod.localai.data.MessageRole
import com.sixgod.localai.data.ServerNode
import com.sixgod.localai.data.StorageRepository
import com.sixgod.localai.network.ApiMessage
import com.sixgod.localai.network.OpenAiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Call
import kotlin.math.abs

class VoiceCallActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SESSION_ID = "extra_session_id"
        private const val SPOKEN_STYLE_SUFFIX =
            "\n\n【当前为实时语音通话模式】请用自然流畅、口语化的中文直接回答，不要输出表格、星号、井号或冗长 Markdown 排版，让每一句话读出来都像真人面对面交谈。"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var repo: StorageRepository
    private val llmClient = OpenAiClient()
    private val voiceClient = VoiceApiClient()
    private lateinit var audioEngine: VoiceAudioEngine

    private val nodes = mutableListOf<ServerNode>()
    private val sessions = mutableListOf<ChatSession>()
    private lateinit var settings: AppSettings
    private lateinit var currentSession: ChatSession
    private var voices: List<VoiceOption> = VoiceApiClient.DEFAULT_VOICES

    private lateinit var voiceOrb: VoiceOrbView
    private lateinit var tvVoiceModel: TextView
    private lateinit var tvVoiceStatus: TextView
    private lateinit var tvVoiceMetrics: TextView
    private lateinit var tvSubtitleUser: TextView
    private lateinit var tvSubtitleAi: TextView
    private lateinit var svSubtitles: ScrollView
    private lateinit var btnSpeakerPicker: TextView
    private lateinit var btnSpeedCycle: TextView
    private lateinit var btnVoiceThink: TextView
    private lateinit var btnVolumeCycle: TextView
    private lateinit var btnModeToggle: MaterialButton
    private lateinit var btnMainAction: MaterialButton

    private var activeLlmCall: Call? = null
    private var turnJob: Job? = null
    private var isPaused = false
    private var isBusy = false
    private var isPttHolding = false

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            enterReadyState()
        } else {
            voiceOrb.setOrbState(OrbState.ERROR)
            tvVoiceStatus.text = "需要麦克风权限才能私密语音对话"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        volumeControlStream = AudioManager.STREAM_MUSIC
        setContentView(R.layout.activity_voice_call)

        repo = StorageRepository(this)
        nodes.addAll(repo.loadNodes())
        settings = repo.loadSettings()
        sessions.addAll(repo.loadSessions())

        val targetId = intent.getStringExtra(EXTRA_SESSION_ID).orEmpty()
        currentSession = sessions.firstOrNull { it.id == targetId }
            ?: sessions.firstOrNull()
            ?: ChatSession().also { sessions.add(0, it) }

        ensureValidTarget()
        audioEngine = VoiceAudioEngine(outputGain = settings.voiceVolumeBoost / 100f)

        bindViews()
        applySafeInsets()
        setupListeners()
        refreshTopControls()

        audioEngine.startPlaybackLoop(
            onRms = { rms -> voiceOrb.setAudioLevel(rms) },
            onDrained = {
                scope.launch {
                    if (!isDestroyed && !isFinishing && !isBusy) {
                        onTurnFullyFinished()
                    }
                }
            }
        )

        resolveCurrentNode()?.let { node ->
            scope.launch {
                voices = voiceClient.fetchVoices(node)
                refreshTopControls()
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            enterReadyState()
        } else {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun onDestroy() {
        cancelCurrentTurn()
        audioEngine.releaseAll()
        scope.cancel()
        super.onDestroy()
    }

    private fun applySafeInsets() {
        val root: View = findViewById(R.id.voiceRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun bindViews() {
        voiceOrb = findViewById(R.id.voiceOrb)
        tvVoiceModel = findViewById(R.id.tvVoiceModel)
        tvVoiceStatus = findViewById(R.id.tvVoiceStatus)
        tvVoiceMetrics = findViewById(R.id.tvVoiceMetrics)
        tvSubtitleUser = findViewById(R.id.tvSubtitleUser)
        tvSubtitleAi = findViewById(R.id.tvSubtitleAi)
        svSubtitles = findViewById(R.id.svSubtitles)
        btnSpeakerPicker = findViewById(R.id.btnSpeakerPicker)
        btnSpeedCycle = findViewById(R.id.btnSpeedCycle)
        btnVoiceThink = findViewById(R.id.btnVoiceThink)
        btnVolumeCycle = findViewById(R.id.btnVolumeCycle)
        btnModeToggle = findViewById(R.id.btnModeToggle)
        btnMainAction = findViewById(R.id.btnMainAction)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupListeners() {
        findViewById<View>(R.id.btnBackText).setOnClickListener { finish() }
        findViewById<View>(R.id.btnHangup).setOnClickListener { finish() }
        findViewById<View>(R.id.btnVoiceModel).setOnClickListener { showModelSelector() }
        btnSpeakerPicker.setOnClickListener { showSpeakerSelector() }

        btnSpeedCycle.setOnClickListener {
            val speeds = listOf(0.90, 1.00, 1.05, 1.15, 1.25)
            val idx = speeds.indexOfFirst { abs(it - settings.voiceSpeed) < 0.03 }
            settings.voiceSpeed = speeds[(idx + 1) % speeds.size]
            repo.saveSettings(settings)
            refreshTopControls()
        }

        btnVoiceThink.setOnClickListener {
            settings.voiceThinkInCall = !settings.voiceThinkInCall
            repo.saveSettings(settings)
            refreshTopControls()
            Toast.makeText(
                this,
                if (settings.voiceThinkInCall) "语音已开启深度思考（首句略慢，推理更深）"
                else "语音已切极速直答（关闭思考链，首句秒出）",
                Toast.LENGTH_SHORT
            ).show()
        }

        btnVolumeCycle.setOnClickListener {
            val gains = listOf(120, 150, 175, 210, 250)
            val idx = gains.indexOf(settings.voiceVolumeBoost)
            settings.voiceVolumeBoost = gains[(idx + 1) % gains.size]
            audioEngine.updateOutputGain(settings.voiceVolumeBoost / 100f)
            repo.saveSettings(settings)
            refreshTopControls()
        }

        btnModeToggle.setOnClickListener {
            cancelCurrentTurn()
            settings.voiceAutoMode = !settings.voiceAutoMode
            isPaused = false
            repo.saveSettings(settings)
            refreshTopControls()
            enterReadyState()
        }

        voiceOrb.setOnClickListener {
            if (isBusy || audioEngine.isPlaying()) {
                cancelCurrentTurn()
                isPaused = false
                refreshTopControls()
                tvVoiceStatus.text = "已打断，请说…"
                enterReadyState()
            } else if (settings.voiceAutoMode) {
                isPaused = !isPaused
                refreshTopControls()
                if (isPaused) {
                    audioEngine.stopCapture()
                    voiceOrb.setOrbState(OrbState.IDLE)
                    tvVoiceStatus.text = "已暂停聆听 · 点击继续"
                } else {
                    enterReadyState()
                }
            }
        }

        btnMainAction.setOnClickListener {
            if (!settings.voiceAutoMode) return@setOnClickListener
            if (isBusy || audioEngine.isPlaying()) {
                cancelCurrentTurn()
                isPaused = false
                refreshTopControls()
                enterReadyState()
            } else {
                isPaused = !isPaused
                refreshTopControls()
                if (isPaused) {
                    audioEngine.stopCapture()
                    voiceOrb.setOrbState(OrbState.IDLE)
                    tvVoiceStatus.text = "已暂停聆听"
                } else {
                    enterReadyState()
                }
            }
        }

        btnMainAction.setOnTouchListener { _, event ->
            if (settings.voiceAutoMode) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (isBusy || audioEngine.isPlaying()) cancelCurrentTurn()
                    isPttHolding = true
                    voiceOrb.setOrbState(OrbState.LISTENING)
                    tvVoiceStatus.text = "正在录音 · 松开发送…"
                    btnMainAction.text = "松开发送"
                    audioEngine.startManualRecording(
                        onMicRms = { rms -> voiceOrb.setAudioLevel(rms) },
                        onError = { err ->
                            scope.launch {
                                voiceOrb.setOrbState(OrbState.ERROR)
                                tvVoiceStatus.text = err
                            }
                        }
                    )
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (isPttHolding) {
                        isPttHolding = false
                        btnMainAction.text = "按住说话"
                        val wav = audioEngine.stopManualRecordingAndBuildWav()
                        if (wav != null) {
                            processCapturedSpeech(wav)
                        } else {
                            voiceOrb.setOrbState(OrbState.IDLE)
                            tvVoiceStatus.text = "说话时间太短，请按住重试"
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun ensureValidTarget() {
        val node = resolveCurrentNode()
        if (node == null || currentSession.selectedModelId !in node.models) {
            val first = nodes.firstOrNull { it.enabled && it.models.isNotEmpty() }
            if (first != null) {
                currentSession.selectedNodeId = first.id
                currentSession.selectedModelId = first.models.first()
            }
        }
    }

    private fun extractHost(url: String): String = runCatching {
        val normalized = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
        java.net.URI(normalized.trim()).host.orEmpty().lowercase()
    }.getOrDefault("")

    /**
     * Voice calls use /v1/audio endpoints (STT/TTS) + direct low-latency SSE /v1/chat/completions.
     * When the active chat node is an Open WebUI node (whose apiKey is a WebUI JWT rather than the /v1 gateway key),
     * automatically route voice traffic to the same-host direct OpenAI /v1 node (or any enabled direct /v1 node).
     */
    private fun resolveCurrentNode(): ServerNode? {
        val current = nodes.firstOrNull { it.id == currentSession.selectedNodeId && it.enabled }
            ?: nodes.firstOrNull { it.enabled && it.models.isNotEmpty() }
            ?: return null
        if (!current.isOpenWebUi) return current
        val host = extractHost(current.baseUrl)
        if (host.isNotBlank()) {
            val sameHostDirect = nodes.firstOrNull {
                it.enabled && !it.isOpenWebUi && extractHost(it.baseUrl) == host
            }
            if (sameHostDirect != null) return sameHostDirect
        }
        return nodes.firstOrNull { it.enabled && !it.isOpenWebUi && it.models.isNotEmpty() } ?: current
    }

    private fun refreshTopControls() {
        val modelShort = currentSession.selectedModelId.ifBlank { "未选模型" }
        tvVoiceModel.text = "$modelShort ▾"

        val voiceLabel = voices.firstOrNull { it.id == settings.voiceSpeaker }?.label
            ?.substringBefore(" (") ?: settings.voiceSpeaker
        btnSpeakerPicker.text = "音色: $voiceLabel"
        btnSpeedCycle.text = String.format("语速: %.2fx", settings.voiceSpeed)
        btnVoiceThink.text = if (settings.voiceThinkInCall) "思考: 深度开" else "思考: 极速关"
        btnVolumeCycle.text = "增益: ${settings.voiceVolumeBoost}%"

        if (settings.voiceAutoMode) {
            btnModeToggle.text = "自动连续"
            btnMainAction.text = when {
                isBusy || audioEngine.isPlaying() -> "点击打断"
                isPaused -> "继续聆听"
                else -> "暂停聆听"
            }
        } else {
            btnModeToggle.text = "按住说话"
            btnMainAction.text = if (isPttHolding) "松开发送" else "按住说话"
        }
    }

    private fun showModelSelector() {
        val allRefs = mutableListOf<Pair<ServerNode, String>>()
        nodes.filter { it.enabled }.forEach { n -> n.models.forEach { m -> allRefs.add(n to m) } }
        if (allRefs.isEmpty()) {
            Toast.makeText(this, "请先在主界面配置模型节点", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = allRefs.map { (n, m) -> "$m  (${n.name})" }.toTypedArray()
        val currentIdx = allRefs.indexOfFirst { (n, m) ->
            n.id == currentSession.selectedNodeId && m == currentSession.selectedModelId
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("切换语音大脑模型")
            .setSingleChoiceItems(labels, currentIdx) { dlg, which ->
                val (n, m) = allRefs[which]
                currentSession.selectedNodeId = n.id
                currentSession.selectedModelId = m
                settings.lastNodeId = n.id
                settings.lastModelId = m
                repo.saveSettings(settings)
                repo.saveSessions(sessions)
                refreshTopControls()
                dlg.dismiss()
            }
            .show()
    }

    private fun showSpeakerSelector() {
        val labels = voices.map { it.label }.toTypedArray()
        val currentIdx = voices.indexOfFirst { it.id == settings.voiceSpeaker }
        MaterialAlertDialogBuilder(this)
            .setTitle("选择私有离线音色")
            .setSingleChoiceItems(labels, currentIdx) { dlg, which ->
                settings.voiceSpeaker = voices[which].id
                repo.saveSettings(settings)
                refreshTopControls()
                dlg.dismiss()
            }
            .show()
    }

    private fun enterReadyState() {
        if (isDestroyed || isFinishing) return
        val node = resolveCurrentNode()
        if (node == null) {
            voiceOrb.setOrbState(OrbState.ERROR)
            tvVoiceStatus.text = "未找到可用节点，请返回配置"
            return
        }
        if (!settings.voiceAutoMode) {
            audioEngine.stopCapture()
            voiceOrb.setOrbState(OrbState.IDLE)
            tvVoiceStatus.text = "按住下方「按住说话」开始私密对话"
            refreshTopControls()
            return
        }
        if (isPaused) {
            audioEngine.stopCapture()
            voiceOrb.setOrbState(OrbState.IDLE)
            tvVoiceStatus.text = "已暂停聆听"
            refreshTopControls()
            return
        }

        voiceOrb.setOrbState(OrbState.LISTENING)
        tvVoiceStatus.text = "正在聆听 · 直接开口，停顿自动发送"
        refreshTopControls()
        audioEngine.startAutoListening(
            onMicRms = { rms -> voiceOrb.setAudioLevel(rms) },
            onSpeechStarted = {
                scope.launch { tvVoiceStatus.text = "正在收音… 说完停顿 1.3 秒自动发送" }
            },
            onSpeechCaptured = { wav ->
                scope.launch { processCapturedSpeech(wav) }
            },
            onError = { err ->
                scope.launch {
                    voiceOrb.setOrbState(OrbState.ERROR)
                    tvVoiceStatus.text = err
                }
            }
        )
    }

    private fun cancelCurrentTurn() {
        isBusy = false
        turnJob?.cancel()
        turnJob = null
        runCatching { activeLlmCall?.cancel() }
        activeLlmCall = null
        voiceClient.cancelAll()
        audioEngine.stopCapture()
        audioEngine.stopPlaybackImmediately()
        voiceOrb.setAudioLevel(0f)
    }

    private fun processCapturedSpeech(wavBytes: ByteArray) {
        val node = resolveCurrentNode() ?: return
        val modelId = currentSession.selectedModelId
        if (modelId.isBlank()) return

        cancelCurrentTurn()
        isBusy = true
        refreshTopControls()

        turnJob = scope.launch {
            val tStart = SystemClock.elapsedRealtime()
            voiceOrb.setOrbState(OrbState.TRANSCRIBING)
            tvVoiceStatus.text = "私有语音网关识别中…"

            val sttRes = voiceClient.transcribe(node, wavBytes)
            val sttMs = sttRes.latencyMs
            val userText = sttRes.text.trim()

            if (sttRes.error != null) {
                isBusy = false
                voiceOrb.setOrbState(OrbState.ERROR)
                tvVoiceStatus.text = "识别失败: ${sttRes.error.take(60)}"
                refreshTopControls()
                delay(2000)
                if (!isPaused && settings.voiceAutoMode) enterReadyState()
                return@launch
            }
            if (userText.isBlank()) {
                isBusy = false
                tvVoiceStatus.text = "未听清语音，请再说一次"
                refreshTopControls()
                delay(600)
                enterReadyState()
                return@launch
            }

            tvSubtitleUser.text = "你：$userText"
            tvSubtitleAi.text = "Local AI：思考中…"
            tvVoiceMetrics.text = "STT ${sttMs}ms · 正在流式请求 $modelId"
            voiceOrb.setOrbState(OrbState.THINKING)
            tvVoiceStatus.text = "AI 思考并流式合成语音中…"

            currentSession.messages.add(ChatMessage(role = MessageRole.USER, content = userText))
            if (currentSession.title == "新对话") {
                currentSession.title = userText.take(18)
            }
            val assistantMsg = ChatMessage(
                role = MessageRole.ASSISTANT,
                modelId = modelId,
                nodeName = node.name,
                isStreaming = true
            )
            currentSession.messages.add(assistantMsg)
            currentSession.updatedAt = System.currentTimeMillis()
            repo.saveSessions(sessions)

            val history = buildApiHistory()
            val callSettings = settings.copy(
                enableThinking = settings.voiceThinkInCall,
                systemPrompt = if (settings.voiceSpokenPrompt) {
                    (settings.systemPrompt.trim() + SPOKEN_STYLE_SUFFIX).trim()
                } else {
                    settings.systemPrompt
                }
            )

            val playGen = audioEngine.armNewPlaybackTurn()
            val sentenceChannel = Channel<String>(capacity = Channel.UNLIMITED)
            val splitter = SentenceSplitter()
            var firstAudioAt = 0L

            val ttsWorker = launch(Dispatchers.IO) {
                for (sentence in sentenceChannel) {
                    val ttsRes = voiceClient.synthesize(
                        node = node,
                        text = sentence,
                        voice = settings.voiceSpeaker,
                        speed = settings.voiceSpeed
                    )
                    val wav = ttsRes.wavBytes
                    if (wav != null && wav.size > 44) {
                        if (firstAudioAt == 0L) {
                            firstAudioAt = SystemClock.elapsedRealtime()
                            val totalFirstMs = firstAudioAt - tStart
                            launch(Dispatchers.Main.immediate) {
                                voiceOrb.setOrbState(OrbState.SPEAKING)
                                tvVoiceStatus.text = "Local AI 回复中 · 点小机器人随时打断"
                                tvVoiceMetrics.text = "STT ${sttMs}ms · 首音 ${totalFirstMs}ms"
                            }
                        }
                        audioEngine.enqueueWav(playGen, wav)
                    }
                }
                audioEngine.markNoMorePlaybackChunks(playGen)
            }

            llmClient.streamChat(
                node = node,
                modelId = modelId,
                history = history,
                settings = callSettings,
                onCallCreated = { call -> activeLlmCall = call },
                onProgress = { snap ->
                    assistantMsg.content = snap.content
                    assistantMsg.thinking = snap.thinking
                    assistantMsg.tokensPerSec = snap.tokensPerSec
                    assistantMsg.tokenCount = snap.tokenCount
                    assistantMsg.elapsedMs = snap.elapsedMs

                    if (snap.content.isNotBlank()) {
                        tvSubtitleAi.text = "Local AI：${snap.content}"
                        svSubtitles.post { svSubtitles.fullScroll(View.FOCUS_DOWN) }
                        splitter.feed(snap.content).forEach { sentenceChannel.trySend(it) }
                    } else if (snap.thinking.isNotBlank()) {
                        tvSubtitleAi.text = "Local AI：（深度思考中…）"
                    }
                    if (snap.tokensPerSec > 0.0) {
                        tvVoiceMetrics.text = String.format(
                            "STT %dms · %.1f tok/s · %s",
                            sttMs, snap.tokensPerSec, modelId
                        )
                    }
                },
                onComplete = { finalSnap ->
                    assistantMsg.content = finalSnap.content
                    assistantMsg.thinking = finalSnap.thinking
                    assistantMsg.isStreaming = false
                    assistantMsg.tokensPerSec = finalSnap.tokensPerSec
                    assistantMsg.tokenCount = finalSnap.tokenCount
                    assistantMsg.elapsedMs = finalSnap.elapsedMs
                    currentSession.updatedAt = System.currentTimeMillis()
                    repo.saveSessions(sessions)

                    if (finalSnap.content.isNotBlank()) {
                        tvSubtitleAi.text = "Local AI：${finalSnap.content}"
                        svSubtitles.post { svSubtitles.fullScroll(View.FOCUS_DOWN) }
                        splitter.feed(finalSnap.content).forEach { sentenceChannel.trySend(it) }
                        splitter.flush(finalSnap.content).forEach { sentenceChannel.trySend(it) }
                    }
                    sentenceChannel.close()
                },
                onError = { err ->
                    assistantMsg.isStreaming = false
                    assistantMsg.error = err
                    repo.saveSessions(sessions)
                    sentenceChannel.close()
                    voiceOrb.setOrbState(OrbState.ERROR)
                    tvVoiceStatus.text = "模型请求失败: ${err.take(60)}"
                }
            )

            ttsWorker.join()
            isBusy = false
            if (!audioEngine.isPlaying()) {
                onTurnFullyFinished()
            }
        }
    }

    private fun onTurnFullyFinished() {
        refreshTopControls()
        if (settings.voiceAutoMode && !isPaused) {
            scope.launch {
                delay(350)
                if (!isBusy && !isPaused && settings.voiceAutoMode) enterReadyState()
            }
        } else {
            voiceOrb.setOrbState(OrbState.IDLE)
            tvVoiceStatus.text = if (settings.voiceAutoMode) "已暂停聆听" else "按住下方「按住说话」继续"
        }
    }

    private fun buildApiHistory(): List<ApiMessage> {
        val out = mutableListOf<ApiMessage>()
        val recent = currentSession.messages.dropLast(1).takeLast(settings.contextTurns * 2)
        recent.forEach { msg ->
            when (msg.role) {
                MessageRole.USER -> if (msg.content.isNotBlank()) out.add(ApiMessage("user", msg.content))
                MessageRole.ASSISTANT -> if (msg.content.isNotBlank()) out.add(ApiMessage("assistant", msg.content))
                MessageRole.COMPARE -> {
                    val chosen = msg.compareEntries.firstOrNull { it.adopted }
                        ?: msg.compareEntries.firstOrNull { it.content.isNotBlank() }
                    if (chosen != null && chosen.content.isNotBlank()) {
                        out.add(ApiMessage("assistant", chosen.content))
                    }
                }
            }
        }
        return out
    }
}
