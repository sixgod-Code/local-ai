package com.sixgod.localai.voice

import android.os.SystemClock
import com.sixgod.localai.data.ServerNode
import com.sixgod.localai.network.OpenAiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class VoiceOption(
    val id: String,
    val label: String
)

data class TranscriptionResult(
    val text: String,
    val latencyMs: Long,
    val error: String? = null
)

data class SpeechResult(
    val wavBytes: ByteArray? = null,
    val latencyMs: Long = 0L,
    val error: String? = null
)

/**
 * 100% Zero-Third-Party private Voice Gateway client (OpenAI-compatible /v1/audio endpoints).
 */
class VoiceApiClient {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val wavType = "audio/wav".toMediaType()

    companion object {
        val DEFAULT_VOICES = listOf(
            VoiceOption("zf_001", "甜美自然女声 (zf_001)"),
            VoiceOption("zf_002", "温柔知性女声 (zf_002)"),
            VoiceOption("zf_018", "清晰播音女声 (zf_018)"),
            VoiceOption("zf_038", "活泼轻快女声 (zf_038)"),
            VoiceOption("zm_009", "沉稳温暖男声 (zm_009)"),
            VoiceOption("zm_010", "阳光清爽男声 (zm_010)"),
            VoiceOption("zm_045", "磁性低沉男声 (zm_045)"),
            VoiceOption("af_maple", "English Female (af_maple)")
        )
    }

    fun cancelAll() {
        client.dispatcher.cancelAll()
    }

    suspend fun fetchVoices(node: ServerNode): List<VoiceOption> = withContext(Dispatchers.IO) {
        val base = OpenAiClient.normalizeBaseUrl(node.baseUrl)
        val req = Request.Builder().url("$base/audio/voices").get().apply {
            if (node.apiKey.isNotBlank()) header("Authorization", "Bearer ${node.apiKey.trim()}")
        }.build()
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext DEFAULT_VOICES
                val raw = resp.body?.string().orEmpty()
                val arr = JSONObject(raw).optJSONArray("voices") ?: return@withContext DEFAULT_VOICES
                val out = mutableListOf<VoiceOption>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i)
                    if (obj != null) {
                        val id = obj.optString("id").trim()
                        val label = obj.optString("label", id).trim()
                        if (id.isNotBlank()) out.add(VoiceOption(id, label))
                    } else {
                        val id = arr.optString(i).trim()
                        if (id.isNotBlank()) out.add(VoiceOption(id, id))
                    }
                }
                if (out.isEmpty()) DEFAULT_VOICES else out
            }
        } catch (_: Exception) {
            DEFAULT_VOICES
        }
    }

    suspend fun checkHealth(node: ServerNode): Boolean = withContext(Dispatchers.IO) {
        val base = OpenAiClient.normalizeBaseUrl(node.baseUrl)
        val req = Request.Builder().url("$base/audio/health").get().apply {
            if (node.apiKey.isNotBlank()) header("Authorization", "Bearer ${node.apiKey.trim()}")
        }.build()
        try {
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun transcribe(node: ServerNode, wavBytes: ByteArray): TranscriptionResult = withContext(Dispatchers.IO) {
        val base = OpenAiClient.normalizeBaseUrl(node.baseUrl)
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", "sensevoice-small")
            .addFormDataPart("language", "auto")
            .addFormDataPart("file", "speech.wav", wavBytes.toRequestBody(wavType))
            .build()
        val req = Request.Builder()
            .url("$base/audio/transcriptions")
            .post(body)
            .apply {
                if (node.apiKey.isNotBlank()) header("Authorization", "Bearer ${node.apiKey.trim()}")
            }
            .build()
        val t0 = SystemClock.elapsedRealtime()
        try {
            client.newCall(req).execute().use { resp ->
                val elapsed = SystemClock.elapsedRealtime() - t0
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext TranscriptionResult(
                        text = "",
                        latencyMs = elapsed,
                        error = "STT HTTP ${resp.code}: ${raw.take(160)}"
                    )
                }
                val text = JSONObject(raw).optString("text", "").trim()
                TranscriptionResult(text = text, latencyMs = elapsed)
            }
        } catch (e: Exception) {
            TranscriptionResult(
                text = "",
                latencyMs = SystemClock.elapsedRealtime() - t0,
                error = e.message ?: e.javaClass.simpleName
            )
        }
    }

    suspend fun synthesize(
        node: ServerNode,
        text: String,
        voice: String,
        speed: Double
    ): SpeechResult = withContext(Dispatchers.IO) {
        val base = OpenAiClient.normalizeBaseUrl(node.baseUrl)
        val payload = JSONObject().apply {
            put("model", "kokoro-v1.1")
            put("input", text)
            put("voice", voice.ifBlank { "zf_001" })
            put("speed", speed.coerceIn(0.6, 1.8))
            put("response_format", "wav")
        }
        val req = Request.Builder()
            .url("$base/audio/speech")
            .post(payload.toString().toRequestBody(jsonType))
            .apply {
                if (node.apiKey.isNotBlank()) header("Authorization", "Bearer ${node.apiKey.trim()}")
            }
            .build()
        val t0 = SystemClock.elapsedRealtime()
        try {
            client.newCall(req).execute().use { resp ->
                val elapsed = SystemClock.elapsedRealtime() - t0
                if (!resp.isSuccessful) {
                    val err = resp.body?.string().orEmpty().take(160)
                    return@withContext SpeechResult(
                        wavBytes = null,
                        latencyMs = elapsed,
                        error = "TTS HTTP ${resp.code}: $err"
                    )
                }
                val bytes = resp.body?.bytes()
                SpeechResult(wavBytes = bytes, latencyMs = elapsed)
            }
        } catch (e: Exception) {
            SpeechResult(
                wavBytes = null,
                latencyMs = SystemClock.elapsedRealtime() - t0,
                error = e.message ?: e.javaClass.simpleName
            )
        }
    }
}
