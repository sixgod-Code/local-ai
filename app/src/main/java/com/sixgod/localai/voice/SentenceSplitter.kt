package com.sixgod.localai.voice

import com.sixgod.localai.core.RustCore

/**
 * Rust-backed incremental streaming sentence splitter & speech sanitizer for low-latency TTS.
 */
class SentenceSplitter {

    private var consumedBytes = 0
    private var insideCodeFence = false
    private var emittedCodeNotice = false

    fun reset() {
        consumedBytes = 0
        insideCodeFence = false
        emittedCodeNotice = false
    }

    fun feed(fullContent: String): List<String> {
        val res = RustCore.feedSentences(
            fullText = fullContent,
            consumedBytes = consumedBytes,
            insideCodeFence = insideCodeFence,
            emittedCodeNotice = emittedCodeNotice,
            flushTail = false
        )
        consumedBytes = res.consumedBytes
        insideCodeFence = res.insideCodeFence
        emittedCodeNotice = res.emittedCodeNotice
        return res.sentences
    }

    fun flush(fullContent: String): List<String> {
        val res = RustCore.feedSentences(
            fullText = fullContent,
            consumedBytes = consumedBytes,
            insideCodeFence = insideCodeFence,
            emittedCodeNotice = emittedCodeNotice,
            flushTail = true
        )
        consumedBytes = res.consumedBytes
        insideCodeFence = res.insideCodeFence
        emittedCodeNotice = res.emittedCodeNotice
        return res.sentences
    }

    companion object {
        fun cleanForSpeech(raw: String): String = RustCore.cleanForSpeech(raw)
    }
}
