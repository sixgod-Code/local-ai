package com.sixgod.localai.core

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

data class RustFeedResult(
    val sentences: List<String>,
    val consumedBytes: Int,
    val insideCodeFence: Boolean,
    val emittedCodeNotice: Boolean
)

/**
 * JNI bridge to the native Rust core library (`liblocalai_core.so`).
 *
 * Automatically falls back to pure-JVM equivalents when running host JVM unit tests
 * where Android native `.so` libraries are not loaded.
 */
object RustCore {

    @Volatile
    var isNativeLoaded: Boolean = false
        private set

    init {
        isNativeLoaded = try {
            System.loadLibrary("localai_core")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private external fun nativeVersion(): String
    private external fun nativeNormalizeBaseUrl(raw: String): String
    private external fun nativeExtractCodeBlocks(raw: String): String
    private external fun nativeSplitThinkJson(raw: String): String
    private external fun nativeCleanForSpeech(raw: String): String
    private external fun nativeFeedSentencesJson(
        fullText: String,
        consumedBytes: Int,
        insideCodeFence: Boolean,
        emittedCodeNotice: Boolean,
        flushTail: Boolean
    ): String
    private external fun nativePcm16Rms(pcm: ByteArray, length: Int): Float
    private external fun nativeApplySoftGain(pcm: ByteArray, gain: Float): ByteArray
    private external fun nativeWrapPcm16ToWav(pcm: ByteArray, sampleRate: Int, channels: Int): ByteArray
    private external fun nativeMatchesSearch(haystack: String, query: String): Boolean

    fun engineVersion(): String = if (isNativeLoaded) {
        runCatching { nativeVersion() }.getOrDefault("localai-rust-core 2.0.0")
    } else {
        "jvm-fallback 2.0.0"
    }

    fun normalizeBaseUrl(raw: String): String {
        if (isNativeLoaded) {
            return nativeNormalizeBaseUrl(raw)
        }
        var u = raw.trim().trimEnd('/')
        if (u.isEmpty()) return ""
        val suffixes = listOf(
            "/chat/completions",
            "/completions",
            "/models",
            "/audio/transcriptions",
            "/audio/speech"
        )
        for (suffix in suffixes) {
            if (u.endsWith(suffix, ignoreCase = true)) {
                u = u.substring(0, u.length - suffix.length).trimEnd('/')
                break
            }
        }
        return if (u.endsWith("/v1", ignoreCase = true) || u.endsWith("/v1beta", ignoreCase = true)) {
            u
        } else {
            "$u/v1"
        }
    }

    fun extractCodeBlocks(raw: String): String {
        if (isNativeLoaded) {
            return nativeExtractCodeBlocks(raw)
        }
        val regex = Regex("""```[^\n]*\n([\s\S]*?)```""")
        return regex.findAll(raw).map { it.groupValues[1].trimEnd() }.filter { it.isNotEmpty() }.joinToString("\n\n")
    }

    fun hasCodeBlock(raw: String): Boolean = extractCodeBlocks(raw).isNotEmpty()

    fun splitThink(raw: String): Pair<String, String> {
        if (isNativeLoaded) {
            val obj = JSONObject(nativeSplitThinkJson(raw))
            return obj.optString("content") to obj.optString("thinking")
        }
        val openIdx = raw.indexOf("<think>")
        if (openIdx < 0) return raw to ""
        val closeIdx = raw.indexOf("</think>", openIdx + 7)
        return if (closeIdx >= 0) {
            (raw.substring(0, openIdx) + raw.substring(closeIdx + 8)) to raw.substring(openIdx + 7, closeIdx)
        } else {
            raw.substring(0, openIdx) to raw.substring(openIdx + 7)
        }
    }

    fun cleanForSpeech(raw: String): String {
        if (isNativeLoaded) {
            return nativeCleanForSpeech(raw)
        }
        var t = raw
            .replace(Regex("```[\\s\\S]*?```"), " ")
            .replace(Regex("\\[([^\\]]+)\\]\\(([^)]+)\\)"), "$1")
            .replace(Regex("https?://\\S+"), "链接")
            .replace("`", "")
            .replace(Regex("(?m)^\\s*([-•]|\\d+\\.)\\s+"), "")
            .replace(Regex("[*_#~>|]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (!Regex("[\\p{L}\\p{N}\\u4E00-\\u9FFF]").containsMatchIn(t)) t = ""
        return t
    }

    fun feedSentences(
        fullText: String,
        consumedBytes: Int,
        insideCodeFence: Boolean,
        emittedCodeNotice: Boolean,
        flushTail: Boolean
    ): RustFeedResult {
        if (isNativeLoaded) {
            val rawJson = nativeFeedSentencesJson(
                fullText,
                consumedBytes,
                insideCodeFence,
                emittedCodeNotice,
                flushTail
            )
            val obj = JSONObject(rawJson)
            val arr = obj.optJSONArray("sentences")
            val list = mutableListOf<String>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i)
                    if (s.isNotEmpty()) list.add(s)
                }
            }
            return RustFeedResult(
                sentences = list,
                consumedBytes = obj.optInt("consumed", consumedBytes),
                insideCodeFence = obj.optBoolean("inside_code_fence", insideCodeFence),
                emittedCodeNotice = obj.optBoolean("emitted_code_notice", emittedCodeNotice)
            )
        }
        // Pure-JVM fallback for unit tests
        val utf8 = fullText.toByteArray(Charsets.UTF_8)
        val safeOff = consumedBytes.coerceIn(0, utf8.size)
        val remaining = String(utf8, safeOff, utf8.size - safeOff, Charsets.UTF_8)
        if (!flushTail) {
            val idx = remaining.indexOfAny(charArrayOf('。', '！', '？', '\n'))
            if (idx >= 0) {
                val piece = remaining.substring(0, idx + 1)
                val nextOff = safeOff + piece.toByteArray(Charsets.UTF_8).size
                val cleaned = cleanForSpeech(piece)
                return RustFeedResult(
                    sentences = if (cleaned.isNotEmpty()) listOf(cleaned) else emptyList(),
                    consumedBytes = nextOff,
                    insideCodeFence = insideCodeFence,
                    emittedCodeNotice = emittedCodeNotice
                )
            }
            return RustFeedResult(emptyList(), safeOff, insideCodeFence, emittedCodeNotice)
        }
        val cleaned = cleanForSpeech(remaining)
        return RustFeedResult(
            sentences = if (cleaned.isNotEmpty()) listOf(cleaned) else emptyList(),
            consumedBytes = utf8.size,
            insideCodeFence = insideCodeFence,
            emittedCodeNotice = emittedCodeNotice
        )
    }

    fun pcm16Rms(pcm: ByteArray, length: Int = pcm.size): Float {
        if (isNativeLoaded) {
            return nativePcm16Rms(pcm, length)
        }
        val samples = length / 2
        if (samples <= 0) return 0f
        var sumSq = 0.0
        var i = 0
        while (i + 1 < length) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val s = ((hi shl 8) or lo).toShort().toDouble()
            sumSq += s * s
            i += 2
        }
        return (sqrt(sumSq / samples) / 32768.0).toFloat().coerceIn(0f, 1f)
    }

    fun applySoftGain(pcm: ByteArray, gain: Float): ByteArray {
        if (isNativeLoaded) {
            return nativeApplySoftGain(pcm, gain)
        }
        val g = gain.coerceIn(0.25f, 3.5f)
        val out = pcm.copyOf()
        var i = 0
        while (i + 1 < out.size) {
            val lo = out[i].toInt() and 0xFF
            val hi = out[i + 1].toInt()
            val raw = ((hi shl 8) or lo).toShort().toFloat() / 32768f
            val boosted = raw * g
            val shaped = if (abs(boosted) <= 0.72f) {
                boosted
            } else {
                val sign = if (boosted >= 0f) 1f else -1f
                val excess = abs(boosted) - 0.72f
                sign * (0.72f + 0.27f * tanh((excess / 0.27f).toDouble()).toFloat())
            }
            val s = (shaped * 32767f).roundToInt().coerceIn(-32768, 32767)
            out[i] = (s and 0xFF).toByte()
            out[i + 1] = ((s shr 8) and 0xFF).toByte()
            i += 2
        }
        return out
    }

    fun wrapPcm16ToWav(pcm: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        if (isNativeLoaded) {
            return nativeWrapPcm16ToWav(pcm, sampleRate, channels)
        }
        val byteRate = sampleRate * channels * 2
        val blockAlign = channels * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + pcm.size)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort(blockAlign.toShort())
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcm.size)
        val out = ByteArrayOutputStream(44 + pcm.size)
        out.write(header.array())
        out.write(pcm)
        return out.toByteArray()
    }

    fun matchesSearch(haystack: String, query: String): Boolean {
        if (isNativeLoaded) {
            return nativeMatchesSearch(haystack, query)
        }
        val q = query.trim().lowercase()
        if (q.isEmpty()) return true
        val h = haystack.lowercase()
        return q.split(Regex("\\s+")).all { h.contains(it) }
    }
}
