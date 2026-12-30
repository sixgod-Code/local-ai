package com.sixgod.localai

import com.sixgod.localai.core.RustCore
import com.sixgod.localai.network.OpenAiClient
import com.sixgod.localai.network.ThinkTagStreamParser
import com.sixgod.localai.voice.SentenceSplitter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAiUnitTest {

    @Test
    fun normalizeBaseUrlHandlesAllVariants() {
        assertEquals("http://192.168.1.10:11434/v1", OpenAiClient.normalizeBaseUrl("http://192.168.1.10:11434"))
        assertEquals("https://demo.example.com/v1", OpenAiClient.normalizeBaseUrl("https://demo.example.com/v1/chat/completions/"))
        assertEquals("https://demo.example.com/v1", OpenAiClient.normalizeBaseUrl("https://demo.example.com/v1/models"))
        assertEquals("https://demo.example.com/v1beta", OpenAiClient.normalizeBaseUrl("https://demo.example.com/v1beta/"))
    }

    @Test
    fun thinkTagStreamParserHandlesArbitraryChunkSplits() {
        val parser = ThinkTagStreamParser()
        parser.appendContent("前置<thi")
        parser.appendContent("nk>深度推理内容")
        parser.appendContent("</th")
        parser.appendContent("ink>最终正文")
        parser.flush()
        assertEquals("深度推理内容", parser.currentThinking())
        assertEquals("前置最终正文", parser.currentContent())
    }

    @Test
    fun rustCoreAudioDspAndWavPackaging() {
        val pcm = ByteArray(640)
        for (i in 0 until 320) {
            val v = 16384
            pcm[i * 2] = (v and 0xFF).toByte()
            pcm[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        val rms = RustCore.pcm16Rms(pcm)
        assertTrue(rms > 0.45f && rms < 0.55f)

        val boosted = RustCore.applySoftGain(pcm, 2.0f)
        val rmsBoosted = RustCore.pcm16Rms(boosted)
        assertTrue(rmsBoosted > rms && rmsBoosted <= 1.0f)

        val wav = RustCore.wrapPcm16ToWav(boosted, 16000, 1)
        assertEquals(44 + boosted.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
    }

    @Test
    fun sentenceSanitizerAndCodeExtractor() {
        val cleaned = SentenceSplitter.cleanForSpeech("**提示**：请访问 [项目主页](https://example.com) 并运行 `ls -la`")
        assertTrue(cleaned.contains("提示"))
        assertTrue(cleaned.contains("项目主页"))
        assertFalse(cleaned.contains("**"))
        assertFalse(cleaned.contains("https://"))

        val md = "示例：\n```bash\necho hello\n```\n结束"
        assertEquals("echo hello", RustCore.extractCodeBlocks(md))
        assertTrue(RustCore.matchesSearch("Local AI Rust 语音对话", "rust 语音"))
        assertFalse(RustCore.matchesSearch("Local AI", "ios"))
    }
}
