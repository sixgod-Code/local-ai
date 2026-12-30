package com.sixgod.localai.voice

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.NoiseSuppressor
import android.os.SystemClock
import com.sixgod.localai.core.RustCore
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * Rust-DSP powered local Audio Capture (adaptive VAD + 360ms pre-roll + PTT)
 * and queued WAV AudioTrack playback (with Rust soft-clipping dynamic gain + LoudnessEnhancer).
 */
class VoiceAudioEngine(
    @Volatile var outputGain: Float = 1.75f
) {
    companion object {
        const val CAPTURE_RATE = 16000
        private const val BYTES_PER_SAMPLE = 2
        private const val CHUNK_SAMPLES = 320 // 20ms @ 16kHz
        private const val CHUNK_BYTES = CHUNK_SAMPLES * BYTES_PER_SAMPLE
        private const val PRE_ROLL_CHUNKS = 18 // 360ms pre-roll
        private const val SILENCE_END_MS = 1300L
        private const val MIN_SPEECH_MS = 320L
        private const val MAX_UTTERANCE_MS = 25000L
    }

    private val captureRunning = AtomicBoolean(false)
    private var captureThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null

    private val manualRecording = AtomicBoolean(false)
    private val manualBufferLock = Any()
    private var manualPcmOut: ByteArrayOutputStream? = null

    private val playbackAlive = AtomicBoolean(false)
    private val playbackPlaying = AtomicBoolean(false)
    private val playbackGeneration = AtomicInteger(0)
    private val wavQueue = LinkedBlockingQueue<Pair<Int, ByteArray>>()
    private var playbackThread: Thread? = null
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var loudnessEnhancer: LoudnessEnhancer? = null
    @Volatile private var onPlaybackRms: ((Float) -> Unit)? = null
    @Volatile private var onPlaybackQueueEmpty: (() -> Unit)? = null
    @Volatile private var expectedMoreChunks = false

    fun updateOutputGain(gain: Float) {
        outputGain = gain.coerceIn(1.0f, 3.0f)
        runCatching {
            val extraDb = ((outputGain - 1.0f) * 600f).toInt().coerceIn(0, 1100)
            loudnessEnhancer?.setTargetGain(extraDb)
        }
    }

    @SuppressLint("MissingPermission")
    fun startAutoListening(
        onMicRms: (Float) -> Unit,
        onSpeechStarted: () -> Unit,
        onSpeechCaptured: (ByteArray) -> Unit,
        onError: (String) -> Unit
    ) {
        stopCapture()
        val minBuf = AudioRecord.getMinBufferSize(
            CAPTURE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_BYTES * 8)

        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                CAPTURE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )
        } catch (e: Exception) {
            onError("麦克风初始化失败: ${e.message}")
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            onError("无法打开麦克风")
            return
        }

        audioRecord = rec
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
            }
        }

        captureRunning.set(true)
        rec.startRecording()

        captureThread = Thread({
            val buf = ByteArray(CHUNK_BYTES)
            val preRoll = ArrayDeque<ByteArray>(PRE_ROLL_CHUNKS + 2)
            val speechOut = ByteArrayOutputStream(65536)

            var noiseFloor = 0.015f
            var calibFrames = 0
            var speaking = false
            var consecutiveVoiceFrames = 0
            var speechStartMs = 0L
            var lastVoiceMs = 0L

            while (captureRunning.get()) {
                val read = rec.read(buf, 0, buf.size)
                if (read <= 0) continue

                val chunk = buf.copyOf(read)
                val rms = RustCore.pcm16Rms(chunk, read)
                onMicRms(rms)

                val now = SystemClock.elapsedRealtime()
                if (!speaking) {
                    if (calibFrames < 14) {
                        noiseFloor = if (calibFrames == 0) rms else (noiseFloor * 0.8f + rms * 0.2f)
                        calibFrames++
                    } else if (rms < noiseFloor * 1.8f) {
                        noiseFloor = noiseFloor * 0.96f + rms * 0.04f
                    }

                    preRoll.addLast(chunk)
                    while (preRoll.size > PRE_ROLL_CHUNKS) preRoll.removeFirst()

                    val startThresh = max(noiseFloor * 2.7f, 0.040f).coerceAtMost(0.16f)
                    if (rms >= startThresh) {
                        consecutiveVoiceFrames++
                        if (consecutiveVoiceFrames >= 4) {
                            speaking = true
                            speechStartMs = now
                            lastVoiceMs = now
                            speechOut.reset()
                            preRoll.forEach { speechOut.write(it) }
                            preRoll.clear()
                            onSpeechStarted()
                        }
                    } else {
                        consecutiveVoiceFrames = 0
                    }
                } else {
                    speechOut.write(chunk)
                    val keepThresh = max(noiseFloor * 1.9f, 0.026f).coerceAtMost(0.11f)
                    if (rms >= keepThresh) lastVoiceMs = now
                    val silenceDur = now - lastVoiceMs
                    val totalDur = now - speechStartMs
                    if (silenceDur >= SILENCE_END_MS || totalDur >= MAX_UTTERANCE_MS) {
                        speaking = false
                        consecutiveVoiceFrames = 0
                        if (totalDur >= MIN_SPEECH_MS && speechOut.size() >= CAPTURE_RATE) {
                            val wav = RustCore.wrapPcm16ToWav(speechOut.toByteArray(), CAPTURE_RATE, 1)
                            captureRunning.set(false)
                            onMicRms(0f)
                            onSpeechCaptured(wav)
                            break
                        } else {
                            speechOut.reset()
                        }
                    }
                }
            }
            onMicRms(0f)
        }, "LocalAI-RustVAD").apply { start() }
    }

    @SuppressLint("MissingPermission")
    fun startManualRecording(
        onMicRms: (Float) -> Unit,
        onError: (String) -> Unit
    ) {
        stopCapture()
        val minBuf = AudioRecord.getMinBufferSize(
            CAPTURE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_BYTES * 8)

        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                CAPTURE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )
        } catch (e: Exception) {
            onError("麦克风初始化失败: ${e.message}")
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            onError("无法打开麦克风")
            return
        }

        audioRecord = rec
        synchronized(manualBufferLock) { manualPcmOut = ByteArrayOutputStream(65536) }
        manualRecording.set(true)
        captureRunning.set(true)
        rec.startRecording()

        captureThread = Thread({
            val buf = ByteArray(CHUNK_BYTES)
            while (captureRunning.get() && manualRecording.get()) {
                val read = rec.read(buf, 0, buf.size)
                if (read <= 0) continue
                synchronized(manualBufferLock) { manualPcmOut?.write(buf, 0, read) }
                onMicRms(RustCore.pcm16Rms(buf, read))
            }
            onMicRms(0f)
        }, "LocalAI-RustPTT").apply { start() }
    }

    fun stopManualRecordingAndBuildWav(): ByteArray? {
        manualRecording.set(false)
        stopCapture()
        val pcm = synchronized(manualBufferLock) {
            val out = manualPcmOut?.toByteArray()
            manualPcmOut = null
            out
        }
        if (pcm == null || pcm.size < CAPTURE_RATE / 2) return null
        return RustCore.wrapPcm16ToWav(pcm, CAPTURE_RATE, 1)
    }

    fun stopCapture() {
        captureRunning.set(false)
        manualRecording.set(false)
        runCatching { audioRecord?.stop() }
        captureThread?.let { runCatching { it.join(350) } }
        captureThread = null
        runCatching { aec?.release() }
        runCatching { ns?.release() }
        runCatching { audioRecord?.release() }
        aec = null
        ns = null
        audioRecord = null
    }

    fun startPlaybackLoop(onRms: (Float) -> Unit, onDrained: () -> Unit) {
        onPlaybackRms = onRms
        onPlaybackQueueEmpty = onDrained
        if (playbackAlive.compareAndSet(false, true)) {
            playbackThread = Thread({
                while (playbackAlive.get()) {
                    val item = try {
                        wavQueue.poll(120, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        break
                    }
                    if (item == null) {
                        if (playbackPlaying.getAndSet(false)) onPlaybackRms?.invoke(0f)
                        if (!expectedMoreChunks && wavQueue.isEmpty()) {
                            val cb = onPlaybackQueueEmpty
                            if (cb != null) {
                                expectedMoreChunks = true
                                cb.invoke()
                            }
                        }
                        continue
                    }
                    val (gen, wavBytes) = item
                    if (gen != playbackGeneration.get()) continue
                    playbackPlaying.set(true)
                    playWavBlocking(gen, wavBytes)
                }
            }, "LocalAI-RustPlayback").apply { start() }
        }
    }

    fun isPlaying(): Boolean = playbackPlaying.get()

    fun armNewPlaybackTurn(): Int {
        expectedMoreChunks = true
        return playbackGeneration.incrementAndGet()
    }

    fun enqueueWav(generation: Int, wavBytes: ByteArray) {
        if (generation != playbackGeneration.get()) return
        wavQueue.offer(generation to wavBytes)
    }

    fun markNoMorePlaybackChunks(generation: Int) {
        if (generation != playbackGeneration.get()) return
        expectedMoreChunks = false
    }

    fun stopPlaybackImmediately() {
        playbackGeneration.incrementAndGet()
        expectedMoreChunks = true
        wavQueue.clear()
        playbackPlaying.set(false)
        runCatching { activeTrack?.pause(); activeTrack?.flush(); activeTrack?.stop() }
        onPlaybackRms?.invoke(0f)
    }

    fun releaseAll() {
        stopCapture()
        playbackAlive.set(false)
        stopPlaybackImmediately()
        playbackThread?.interrupt()
        runCatching { playbackThread?.join(350) }
        playbackThread = null
        runCatching { loudnessEnhancer?.release() }
        runCatching { activeTrack?.release() }
        loudnessEnhancer = null
        activeTrack = null
    }

    private fun playWavBlocking(generation: Int, wav: ByteArray) {
        val parsed = parseWav(wav) ?: return
        val (sampleRate, channels, dataOffset, dataLen) = parsed
        val channelMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(4096)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minBuf * 2)
            .build()

        activeTrack = track
        runCatching {
            val extraDb = ((outputGain - 1.0f) * 600f).toInt().coerceIn(0, 1100)
            loudnessEnhancer = LoudnessEnhancer(track.audioSessionId).apply {
                setTargetGain(extraDb)
                enabled = extraDb > 0
            }
        }
        try {
            track.play()
            val frameChunk = 1920
            var offset = dataOffset
            val end = (dataOffset + dataLen).coerceAtMost(wav.size)
            while (offset < end && generation == playbackGeneration.get() && playbackAlive.get()) {
                val len = (end - offset).coerceAtMost(frameChunk)
                val slice = wav.copyOfRange(offset, offset + len)
                val boosted = if (outputGain > 1.01f) {
                    RustCore.applySoftGain(slice, outputGain)
                } else {
                    slice
                }
                onPlaybackRms?.invoke(RustCore.pcm16Rms(boosted, boosted.size))
                track.write(boosted, 0, boosted.size)
                offset += len
            }
            if (generation == playbackGeneration.get()) {
                runCatching { track.stop() }
            }
        } finally {
            runCatching { loudnessEnhancer?.release() }
            loudnessEnhancer = null
            runCatching { track.release() }
            if (activeTrack === track) activeTrack = null
            onPlaybackRms?.invoke(0f)
        }
    }

    private data class WavMeta(val rate: Int, val channels: Int, val dataOffset: Int, val dataLen: Int)

    private fun parseWav(wav: ByteArray): WavMeta? {
        if (wav.size < 44) return null
        val header = String(wav, 0, 4, Charsets.US_ASCII)
        val wave = String(wav, 8, 4, Charsets.US_ASCII)
        if (header != "RIFF" || wave != "WAVE") return null
        var pos = 12
        var rate = 24000
        var channels = 1
        while (pos + 8 <= wav.size) {
            val id = String(wav, pos, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(wav, pos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            pos += 8
            if (id == "fmt " && pos + 16 <= wav.size) {
                val bb = ByteBuffer.wrap(wav, pos, 16).order(ByteOrder.LITTLE_ENDIAN)
                bb.short // format
                channels = bb.short.toInt().coerceIn(1, 2)
                rate = bb.int.coerceIn(8000, 48000)
            } else if (id == "data") {
                return WavMeta(rate, channels, pos, size.coerceAtMost(wav.size - pos))
            }
            pos += size + (size % 2)
        }
        return null
    }
}
